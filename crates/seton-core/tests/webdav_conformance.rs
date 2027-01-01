#![cfg(feature = "sync-net")]

use std::collections::{BTreeMap, BTreeSet};
use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64_STD;
use bytes::Bytes;
use http::{Request, Response, StatusCode, header};
use http_body_util::{BodyExt, Full};
use hyper::body::Incoming;
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use percent_encoding::{AsciiSet, CONTROLS, percent_decode_str, utf8_percent_encode};
use rcgen::{BasicConstraints, CertificateParams, DnType, IsCa, KeyPair, SanType};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use tokio::net::TcpListener;
use tokio::sync::RwLock;
use tokio_rustls::TlsAcceptor;

use seton_core::sync_transport::conformance::run_transport_conformance_suite;
use seton_core::sync_transport::{
    TlsTrustConfig, Transport, TransportError, WebDavConfig, WebDavCredentials, WebDavTransport,
    format_spki_pin_b64u, spki_sha256_from_der,
};

const PATH_ENCODE_SET: &AsciiSet = &CONTROLS.add(b' ').add(b'"').add(b'#').add(b'<').add(b'>');

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DavDialect {
    /// Nextcloud / SabreDAV: `xmlns:d="DAV:"`, relative hrefs, ETag returned on PUT,
    /// `405` on existing MKCOL, `409` on missing parent.
    NextcloudSabreDav,
    /// Apache / dufs style: default `xmlns="DAV:"`, full absolute URL hrefs,
    /// omits ETag on PUT (only returned on GET/HEAD), `204 No Content` on overwrite PUT.
    ApacheDufsDefaultNs,
}

#[derive(Debug, Clone)]
enum ExpectedAuth {
    None,
    Basic { username: String, password: String },
    Bearer { token: String },
}

#[derive(Debug, Clone)]
struct StoredFile {
    bytes: Vec<u8>,
    etag: String,
}

#[derive(Default)]
struct DavStore {
    collections: BTreeSet<String>,
    files: BTreeMap<String, StoredFile>,
    etag_counter: u64,
}

impl DavStore {
    fn new(root_prefix: &str) -> Self {
        let mut store = Self::default();
        let mut acc = String::new();
        store.collections.insert("/".to_string());
        for seg in root_prefix.trim_matches('/').split('/').filter(|s| !s.is_empty()) {
            acc.push('/');
            acc.push_str(seg);
            store.collections.insert(acc.clone());
        }
        store
    }

    fn next_etag(&mut self, dialect: DavDialect) -> String {
        self.etag_counter += 1;
        match dialect {
            DavDialect::NextcloudSabreDav => format!("\"sabre-{:08x}\"", self.etag_counter),
            DavDialect::ApacheDufsDefaultNs => format!("\"dufs-{}\"", self.etag_counter),
        }
    }
}

struct TestDavServer {
    addr: SocketAddr,
    scheme: &'static str,
    base_path: String,
    store: Arc<RwLock<DavStore>>,
    handle: tokio::task::JoinHandle<()>,
}

impl TestDavServer {
    async fn start_http(dialect: DavDialect, base_path: &str, auth: ExpectedAuth) -> Self {
        Self::start(dialect, base_path, auth, None).await
    }

    async fn start_https(
        dialect: DavDialect,
        base_path: &str,
        auth: ExpectedAuth,
        cert_chain: Vec<CertificateDer<'static>>,
        private_key: PrivateKeyDer<'static>,
    ) -> Self {
        #[allow(deprecated)]
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let tls_cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(cert_chain, private_key)
            .unwrap();
        let acceptor = TlsAcceptor::from(Arc::new(tls_cfg));
        Self::start(dialect, base_path, auth, Some(acceptor)).await
    }

    async fn start(
        dialect: DavDialect,
        base_path: &str,
        auth: ExpectedAuth,
        tls: Option<TlsAcceptor>,
    ) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let scheme = if tls.is_some() { "https" } else { "http" };
        let normalized_base = normalize_path(base_path);
        let store = Arc::new(RwLock::new(DavStore::new(&normalized_base)));
        let store_clone = Arc::clone(&store);
        let origin = format!("{scheme}://127.0.0.1:{}", addr.port());

        let handle = tokio::spawn(async move {
            loop {
                let Ok((stream, _)) = listener.accept().await else {
                    break;
                };
                let store = Arc::clone(&store_clone);
                let auth = auth.clone();
                let origin = origin.clone();
                let tls = tls.clone();

                tokio::spawn(async move {
                    let svc = service_fn(move |req: Request<Incoming>| {
                        let store = Arc::clone(&store);
                        let auth = auth.clone();
                        let origin = origin.clone();
                        async move {
                            Ok::<_, hyper::Error>(
                                handle_dav_request(req, dialect, &auth, &origin, &store).await,
                            )
                        }
                    });

                    if let Some(acceptor) = tls {
                        if let Ok(tls_stream) = acceptor.accept(stream).await {
                            let _ = hyper::server::conn::http1::Builder::new()
                                .serve_connection(TokioIo::new(tls_stream), svc)
                                .await;
                        }
                    } else {
                        let _ = hyper::server::conn::http1::Builder::new()
                            .serve_connection(TokioIo::new(stream), svc)
                            .await;
                    }
                });
            }
        });

        Self {
            addr,
            scheme,
            base_path: normalized_base,
            store,
            handle,
        }
    }

    fn base_url(&self) -> String {
        let encoded_path = encode_href_path(&self.base_path);
        format!("{}://127.0.0.1:{}{encoded_path}", self.scheme, self.addr.port())
    }

    fn base_url_localhost(&self) -> String {
        let encoded_path = encode_href_path(&self.base_path);
        format!("{}://localhost:{}{encoded_path}", self.scheme, self.addr.port())
    }

    async fn reset(&self) {
        let mut guard = self.store.write().await;
        *guard = DavStore::new(&self.base_path);
    }
}

impl Drop for TestDavServer {
    fn drop(&mut self) {
        self.handle.abort();
    }
}

fn normalize_path(raw: &str) -> String {
    let decoded = percent_decode_str(raw).decode_utf8_lossy();
    let trimmed = decoded.trim_end_matches('/');
    if trimmed.is_empty() {
        "/".to_string()
    } else if trimmed.starts_with('/') {
        trimmed.to_string()
    } else {
        format!("/{trimmed}")
    }
}

fn parent_path(path: &str) -> Option<String> {
    if path == "/" {
        return None;
    }
    match path.rfind('/') {
        Some(0) => Some("/".to_string()),
        Some(idx) => Some(path[..idx].to_string()),
        None => None,
    }
}

fn encode_href_path(path: &str) -> String {
    utf8_percent_encode(path, PATH_ENCODE_SET).to_string()
}

fn check_auth(req: &Request<Incoming>, expected: &ExpectedAuth) -> bool {
    let auth_header = req
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok());
    match expected {
        ExpectedAuth::None => true,
        ExpectedAuth::Basic { username, password } => {
            let expected_val = format!(
                "Basic {}",
                BASE64_STD.encode(format!("{username}:{password}"))
            );
            auth_header == Some(expected_val.as_str())
        }
        ExpectedAuth::Bearer { token } => {
            let expected_val = format!("Bearer {token}");
            auth_header == Some(expected_val.as_str())
        }
    }
}

fn empty_response(status: StatusCode) -> Response<Full<Bytes>> {
    Response::builder()
        .status(status)
        .body(Full::new(Bytes::new()))
        .unwrap()
}

async fn handle_dav_request(
    req: Request<Incoming>,
    dialect: DavDialect,
    expected_auth: &ExpectedAuth,
    origin: &str,
    store: &RwLock<DavStore>,
) -> Response<Full<Bytes>> {
    if !check_auth(&req, expected_auth) {
        return Response::builder()
            .status(StatusCode::UNAUTHORIZED)
            .header(header::WWW_AUTHENTICATE, "Basic realm=\"SetonTest\"")
            .body(Full::new(Bytes::new()))
            .unwrap();
    }

    let method = req.method().as_str().to_string();
    let path = normalize_path(req.uri().path());
    let if_none_match = req
        .headers()
        .get(header::IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    let if_match = req
        .headers()
        .get(header::IF_MATCH)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);

    match method.as_str() {
        "MKCOL" => {
            let mut guard = store.write().await;
            if guard.collections.contains(&path) || guard.files.contains_key(&path) {
                return empty_response(StatusCode::METHOD_NOT_ALLOWED);
            }
            if let Some(parent) = parent_path(&path) {
                if !guard.collections.contains(&parent) {
                    return empty_response(StatusCode::CONFLICT);
                }
            }
            guard.collections.insert(path);
            empty_response(StatusCode::CREATED)
        }
        "PUT" => {
            let body = req.into_body().collect().await.unwrap().to_bytes().to_vec();
            let mut guard = store.write().await;
            if let Some(parent) = parent_path(&path) {
                if !guard.collections.contains(&parent) {
                    return empty_response(StatusCode::CONFLICT);
                }
            }

            let existing = guard.files.get(&path);
            if if_none_match.as_deref() == Some("*") && existing.is_some() {
                return empty_response(StatusCode::PRECONDITION_FAILED);
            }
            if let Some(expected_etag) = if_match.as_deref() {
                match existing {
                    Some(file) if file.etag == expected_etag => {}
                    _ => return empty_response(StatusCode::PRECONDITION_FAILED),
                }
            }

            let existed = existing.is_some();
            let etag = guard.next_etag(dialect);
            guard.files.insert(
                path,
                StoredFile {
                    bytes: body,
                    etag: etag.clone(),
                },
            );

            let status = if existed {
                match dialect {
                    DavDialect::NextcloudSabreDav => StatusCode::NO_CONTENT,
                    DavDialect::ApacheDufsDefaultNs => StatusCode::NO_CONTENT,
                }
            } else {
                StatusCode::CREATED
            };

            let mut builder = Response::builder().status(status);
            // Nextcloud/SabreDAV returns ETag on PUT; Apache/dufs dialect intentionally omits it
            // to exercise WebDavTransport's HEAD fallback.
            if dialect == DavDialect::NextcloudSabreDav {
                builder = builder.header(header::ETAG, etag);
            }
            builder.body(Full::new(Bytes::new())).unwrap()
        }
        "GET" => {
            let guard = store.read().await;
            match guard.files.get(&path) {
                Some(file) => Response::builder()
                    .status(StatusCode::OK)
                    .header(header::ETAG, &file.etag)
                    .header(header::CONTENT_TYPE, "application/octet-stream")
                    .body(Full::new(Bytes::from(file.bytes.clone())))
                    .unwrap(),
                None => empty_response(StatusCode::NOT_FOUND),
            }
        }
        "HEAD" => {
            let guard = store.read().await;
            match guard.files.get(&path) {
                Some(file) => Response::builder()
                    .status(StatusCode::OK)
                    .header(header::ETAG, &file.etag)
                    .header(header::CONTENT_LENGTH, file.bytes.len().to_string())
                    .body(Full::new(Bytes::new()))
                    .unwrap(),
                None => empty_response(StatusCode::NOT_FOUND),
            }
        }
        "DELETE" => {
            let mut guard = store.write().await;
            if guard.files.remove(&path).is_some() || guard.collections.remove(&path) {
                empty_response(StatusCode::NO_CONTENT)
            } else {
                empty_response(StatusCode::NOT_FOUND)
            }
        }
        "PROPFIND" => {
            let guard = store.read().await;
            if !guard.collections.contains(&path) {
                return empty_response(StatusCode::NOT_FOUND);
            }

            let prefix = if path == "/" {
                "/".to_string()
            } else {
                format!("{path}/")
            };

            let mut children: Vec<(String, bool, Option<String>)> = Vec::new();
            children.push((path.clone(), true, None));

            for col in &guard.collections {
                if let Some(rest) = col.strip_prefix(&prefix) {
                    if !rest.is_empty() && !rest.contains('/') {
                        children.push((col.clone(), true, None));
                    }
                }
            }
            for (file_path, file) in &guard.files {
                if let Some(rest) = file_path.strip_prefix(&prefix) {
                    if !rest.is_empty() && !rest.contains('/') {
                        children.push((file_path.clone(), false, Some(file.etag.clone())));
                    }
                }
            }

            let xml = render_propfind_xml(dialect, origin, &children);
            Response::builder()
                .status(StatusCode::MULTI_STATUS)
                .header(header::CONTENT_TYPE, "application/xml; charset=utf-8")
                .body(Full::new(Bytes::from(xml)))
                .unwrap()
        }
        _ => empty_response(StatusCode::METHOD_NOT_ALLOWED),
    }
}

fn render_propfind_xml(
    dialect: DavDialect,
    origin: &str,
    entries: &[(String, bool, Option<String>)],
) -> String {
    let mut xml = String::new();
    match dialect {
        DavDialect::NextcloudSabreDav => {
            xml.push_str("<?xml version=\"1.0\"?>");
            xml.push_str(
                "<d:multistatus xmlns:d=\"DAV:\" xmlns:s=\"http://sabredav.org/ns\" xmlns:oc=\"http://owncloud.org/ns\">",
            );
            for (path, is_col, etag) in entries {
                let mut href = encode_href_path(path);
                if *is_col && !href.ends_with('/') {
                    href.push('/');
                }
                xml.push_str("<d:response>");
                xml.push_str(&format!("<d:href>{href}</d:href>"));
                xml.push_str("<d:propstat><d:prop>");
                if *is_col {
                    xml.push_str("<d:resourcetype><d:collection/></d:resourcetype>");
                } else {
                    xml.push_str("<d:resourcetype/>");
                }
                if let Some(tag) = etag {
                    xml.push_str(&format!("<d:getetag>{tag}</d:getetag>"));
                }
                xml.push_str("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>");
                xml.push_str("</d:response>");
            }
            xml.push_str("</d:multistatus>");
        }
        DavDialect::ApacheDufsDefaultNs => {
            xml.push_str("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
            xml.push_str("<multistatus xmlns=\"DAV:\">");
            for (path, is_col, etag) in entries {
                let mut href = format!("{origin}{}", encode_href_path(path));
                if *is_col && !href.ends_with('/') {
                    href.push('/');
                }
                xml.push_str("<response>");
                xml.push_str(&format!("<href>{href}</href>"));
                xml.push_str("<propstat><prop>");
                if *is_col {
                    xml.push_str("<resourcetype><collection/></resourcetype>");
                }
                if let Some(tag) = etag {
                    xml.push_str(&format!("<getetag>{tag}</getetag>"));
                }
                xml.push_str("</prop><status>HTTP/1.1 200 OK</status></propstat>");
                xml.push_str("</response>");
            }
            xml.push_str("</multistatus>");
        }
    }
    xml
}

fn next_mailbox_id(counter: &AtomicU64) -> String {
    let n = counter.fetch_add(1, Ordering::SeqCst) + 1;
    format!("{n:032x}")
}

fn generate_private_ca_and_leaf() -> (
    Vec<u8>,
    Vec<CertificateDer<'static>>,
    PrivateKeyDer<'static>,
    String,
) {
    let mut ca_params = CertificateParams::default();
    ca_params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    ca_params
        .distinguished_name
        .push(DnType::CommonName, "Seton Test Home CA");
    let ca_key = KeyPair::generate().unwrap();
    let ca_cert = ca_params.self_signed(&ca_key).unwrap();
    let ca_pem = ca_cert.pem().into_bytes();

    let mut leaf_params = CertificateParams::new(vec!["localhost".to_string()]).unwrap();
    leaf_params
        .subject_alt_names
        .push(SanType::IpAddress(std::net::IpAddr::V4(
            std::net::Ipv4Addr::LOCALHOST,
        )));
    leaf_params
        .distinguished_name
        .push(DnType::CommonName, "localhost");
    let leaf_key = KeyPair::generate().unwrap();
    let leaf_cert = leaf_params.signed_by(&leaf_key, &ca_cert, &ca_key).unwrap();
    let leaf_der = leaf_cert.der().clone();
    let spki_pin = format_spki_pin_b64u(&spki_sha256_from_der(leaf_der.as_ref()).unwrap());

    let chain = vec![leaf_der, ca_cert.der().clone()];
    let priv_key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(leaf_key.serialize_der()));

    (ca_pem, chain, priv_key, spki_pin)
}

fn generate_self_signed_leaf() -> (
    Vec<CertificateDer<'static>>,
    PrivateKeyDer<'static>,
    String,
) {
    let mut params = CertificateParams::new(vec!["localhost".to_string()]).unwrap();
    params
        .subject_alt_names
        .push(SanType::IpAddress(std::net::IpAddr::V4(
            std::net::Ipv4Addr::LOCALHOST,
        )));
    let key = KeyPair::generate().unwrap();
    let cert = params.self_signed(&key).unwrap();
    let der = cert.der().clone();
    let spki_pin = format_spki_pin_b64u(&spki_sha256_from_der(der.as_ref()).unwrap());
    let priv_key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der()));
    (vec![der], priv_key, spki_pin)
}

#[tokio::test]
async fn webdav_passes_conformance_against_nextcloud_sabredav_dialect() {
    let server = TestDavServer::start_http(
        DavDialect::NextcloudSabreDav,
        "/remote.php/dav/files/alice/Seton Sync",
        ExpectedAuth::Basic {
            username: "alice".to_string(),
            password: "nc-app-password-123".to_string(),
        },
    )
    .await;

    let counter = AtomicU64::new(0);
    run_transport_conformance_suite(|| async {
        server.reset().await;
        let mut cfg = WebDavConfig::new(
            server.base_url(),
            next_mailbox_id(&counter),
            WebDavCredentials::Basic {
                username: "alice".to_string(),
                password: "nc-app-password-123".to_string(),
            },
        );
        cfg.allow_insecure_loopback_http = true;
        WebDavTransport::new(cfg).unwrap()
    })
    .await;
}

#[tokio::test]
async fn webdav_passes_conformance_against_second_apache_dufs_dialect() {
    let server = TestDavServer::start_http(
        DavDialect::ApacheDufsDefaultNs,
        "/dav",
        ExpectedAuth::Bearer {
            token: "dufs-bearer-token-xyz".to_string(),
        },
    )
    .await;

    let counter = AtomicU64::new(100);
    run_transport_conformance_suite(|| async {
        server.reset().await;
        let mut cfg = WebDavConfig::new(
            server.base_url(),
            next_mailbox_id(&counter),
            WebDavCredentials::Bearer {
                token: "dufs-bearer-token-xyz".to_string(),
            },
        );
        cfg.allow_insecure_loopback_http = true;
        WebDavTransport::new(cfg).unwrap()
    })
    .await;
}

#[tokio::test]
async fn webdav_https_private_ca_and_conformance_verification() {
    let (ca_pem, chain, key, leaf_pin) = generate_private_ca_and_leaf();
    let (wrong_ca_pem, _, _, _) = generate_private_ca_and_leaf();

    let server = TestDavServer::start_https(
        DavDialect::NextcloudSabreDav,
        "/remote.php/dav/files/homeuser",
        ExpectedAuth::Basic {
            username: "homeuser".to_string(),
            password: "home-app-password".to_string(),
        },
        chain,
        key,
    )
    .await;

    let mailbox_id = "0123456789abcdef0123456789abcdef";

    // 1. Default system/WebPKI roots MUST reject the private-CA server.
    let untrusted = WebDavTransport::new(WebDavConfig::new(
        server.base_url_localhost(),
        mailbox_id,
        WebDavCredentials::Basic {
            username: "homeuser".to_string(),
            password: "home-app-password".to_string(),
        },
    ))
    .unwrap();
    assert!(
        untrusted.get_format().await.is_err(),
        "default trust store must reject private CA certificate"
    );

    // 2. Wrong custom CA PEM MUST reject the server.
    let mut wrong_ca_cfg = WebDavConfig::new(
        server.base_url_localhost(),
        mailbox_id,
        WebDavCredentials::Basic {
            username: "homeuser".to_string(),
            password: "home-app-password".to_string(),
        },
    );
    wrong_ca_cfg.tls.custom_root_ca_pem = Some(wrong_ca_pem);
    let wrong_ca = WebDavTransport::new(wrong_ca_cfg).unwrap();
    assert!(
        wrong_ca.get_format().await.is_err(),
        "mismatched custom root CA must fail TLS handshake"
    );

    // 3. Matching custom CA PEM + wrong SPKI pin MUST fail.
    let mut wrong_pin_cfg = WebDavConfig::new(
        server.base_url_localhost(),
        mailbox_id,
        WebDavCredentials::Basic {
            username: "homeuser".to_string(),
            password: "home-app-password".to_string(),
        },
    );
    wrong_pin_cfg.tls = TlsTrustConfig {
        custom_root_ca_pem: Some(ca_pem.clone()),
        spki_sha256_pin_b64u: Some(format_spki_pin_b64u(&[0xFFu8; 32])),
    };
    let wrong_pin = WebDavTransport::new(wrong_pin_cfg).unwrap();
    assert!(
        wrong_pin.get_format().await.is_err(),
        "mismatched SPKI pin must fail TLS handshake even with trusted CA"
    );

    // 4. Matching custom CA PEM + matching SPKI pin succeeds and passes full conformance suite!
    let counter = AtomicU64::new(200);
    run_transport_conformance_suite(|| async {
        server.reset().await;
        let mut cfg = WebDavConfig::new(
            server.base_url_localhost(),
            next_mailbox_id(&counter),
            WebDavCredentials::Basic {
                username: "homeuser".to_string(),
                password: "home-app-password".to_string(),
            },
        );
        cfg.tls = TlsTrustConfig {
            custom_root_ca_pem: Some(ca_pem.clone()),
            spki_sha256_pin_b64u: Some(leaf_pin.clone()),
        };
        WebDavTransport::new(cfg).unwrap()
    })
    .await;
}

#[tokio::test]
async fn webdav_https_self_signed_spki_pin_verification() {
    let (chain, key, correct_pin) = generate_self_signed_leaf();
    let server = TestDavServer::start_https(
        DavDialect::ApacheDufsDefaultNs,
        "/dav",
        ExpectedAuth::None,
        chain,
        key,
    )
    .await;

    let mailbox_id = "fedcba9876543210fedcba9876543210";

    // Wrong pin fails.
    let mut bad_cfg = WebDavConfig::new(server.base_url(), mailbox_id, WebDavCredentials::None);
    bad_cfg.tls.spki_sha256_pin_b64u = Some(format_spki_pin_b64u(&[0x11u8; 32]));
    let bad_transport = WebDavTransport::new(bad_cfg).unwrap();
    assert!(bad_transport.get_format().await.is_err());

    // Correct pin succeeds over real TLS 1.2/1.3.
    let mut good_cfg = WebDavConfig::new(server.base_url(), mailbox_id, WebDavCredentials::None);
    good_cfg.tls.spki_sha256_pin_b64u = Some(correct_pin);
    let good_transport = WebDavTransport::new(good_cfg).unwrap();

    let fmt_bytes = br#"{"layout_version":1,"min_reader_version":1,"mailbox_id":"fedcba9876543210fedcba9876543210"}"#;
    good_transport.put_format(fmt_bytes).await.unwrap();
    assert_eq!(good_transport.get_format().await.unwrap(), fmt_bytes);

    let device = "550e8400-e29b-41d4-a716-446655440000";
    good_transport
        .put_log_item(device, 1, b"encrypted-tls-item")
        .await
        .unwrap();
    assert_eq!(
        good_transport.list_log_items(device, 0, None).await.unwrap(),
        vec![1]
    );
    assert_eq!(
        good_transport.get_log_item(device, 1).await.unwrap(),
        b"encrypted-tls-item"
    );
}

#[tokio::test]
async fn webdav_rejects_bad_credentials_with_unauthorized() {
    let server = TestDavServer::start_http(
        DavDialect::NextcloudSabreDav,
        "/remote.php/dav/files/alice",
        ExpectedAuth::Basic {
            username: "alice".to_string(),
            password: "correct-password".to_string(),
        },
    )
    .await;

    let mut cfg = WebDavConfig::new(
        server.base_url(),
        "0123456789abcdef0123456789abcdef",
        WebDavCredentials::Basic {
            username: "alice".to_string(),
            password: "wrong-password".to_string(),
        },
    );
    cfg.allow_insecure_loopback_http = true;
    let transport = WebDavTransport::new(cfg).unwrap();

    assert!(matches!(
        transport.get_format().await,
        Err(TransportError::Unauthorized(_))
    ));
    assert!(matches!(
        transport.put_format(b"{}").await,
        Err(TransportError::Unauthorized(_))
    ));
}

/// Optional live-server conformance test driven by environment variables:
/// - `SETON_TEST_WEBDAV_URL`: HTTPS base URL (e.g. `https://cloud.example.com/remote.php/dav/files/alice/SetonTest`)
/// - `SETON_TEST_WEBDAV_USER`: WebDAV username
/// - `SETON_TEST_WEBDAV_PASS`: WebDAV password / app password
/// - `SETON_TEST_WEBDAV_CA_PEM_PATH` (optional): path to custom PEM root CA
#[tokio::test]
#[ignore = "requires live external WebDAV server configured via SETON_TEST_WEBDAV_* env vars"]
async fn webdav_live_external_server_conformance() {
    let url = std::env::var("SETON_TEST_WEBDAV_URL").expect("SETON_TEST_WEBDAV_URL must be set");
    let username =
        std::env::var("SETON_TEST_WEBDAV_USER").expect("SETON_TEST_WEBDAV_USER must be set");
    let password =
        std::env::var("SETON_TEST_WEBDAV_PASS").expect("SETON_TEST_WEBDAV_PASS must be set");
    let ca_pem = std::env::var("SETON_TEST_WEBDAV_CA_PEM_PATH")
        .ok()
        .map(|p| std::fs::read(p).expect("failed to read SETON_TEST_WEBDAV_CA_PEM_PATH"));

    let base_seed = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let counter = AtomicU64::new(base_seed.saturating_mul(1000));

    run_transport_conformance_suite(|| async {
        let mut cfg = WebDavConfig::new(
            url.clone(),
            next_mailbox_id(&counter),
            WebDavCredentials::Basic {
                username: username.clone(),
                password: password.clone(),
            },
        );
        cfg.tls.custom_root_ca_pem = ca_pem.clone();
        WebDavTransport::new(cfg).unwrap()
    })
    .await;
}
