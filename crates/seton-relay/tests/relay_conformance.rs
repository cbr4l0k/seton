use std::net::SocketAddr;
use std::num::NonZeroU32;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use rcgen::{BasicConstraints, CertificateParams, DnType, IsCa, KeyPair, SanType};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use sha2::{Digest, Sha256};
use tempfile::TempDir;
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use tokio_rustls::TlsAcceptor;
use tower::ServiceExt;

use seton_core::sync_crypto::RootSecret;
use seton_core::sync_transport::conformance::run_transport_conformance_suite;
use seton_core::sync_transport::{
    RelayConfig, RelayTransport, TlsTrustConfig, Transport, TransportError, format_spki_pin_b64u,
    spki_sha256_from_der,
};
use seton_relay::rate_limit::RateLimitConfig;
use seton_relay::{RelayServerConfig, RelayState, build_router, serve};

const DEVICE_A: &str = "550e8400-e29b-41d4-a716-446655440000";

struct RunningRelay {
    addr: SocketAddr,
    state: Arc<RelayState>,
    _dir: TempDir,
    shutdown: Option<oneshot::Sender<()>>,
    handle: tokio::task::JoinHandle<()>,
}

impl RunningRelay {
    async fn start(mut config: RelayServerConfig, dir: TempDir) -> Self {
        config.data_dir = dir.path().to_path_buf();
        let state = RelayState::new(config).expect("init relay state");
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind tcp");
        let addr = listener.local_addr().unwrap();
        let (tx, rx) = oneshot::channel::<()>();
        let server_state = Arc::clone(&state);
        let handle = tokio::spawn(async move {
            let _ = serve(listener, server_state, async move {
                let _ = rx.await;
            })
            .await;
        });
        Self {
            addr,
            state,
            _dir: dir,
            shutdown: Some(tx),
            handle,
        }
    }

    fn base_url(&self) -> String {
        format!("http://{}", self.addr)
    }

    async fn stop(mut self) {
        if let Some(tx) = self.shutdown.take() {
            let _ = tx.send(());
        }
        let _ = self.handle.await;
    }
}

fn derive_access_key(mailbox_bytes: [u8; 16], seed: u8) -> [u8; 32] {
    let secret = RootSecret::from_bytes([seed; 32]);
    let keys = secret.derive(mailbox_bytes, NonZeroU32::new(1).unwrap());
    *keys.access_key()
}

fn sha256_bytes(input: &[u8; 32]) -> [u8; 32] {
    Sha256::digest(input).into()
}

#[tokio::test]
async fn relay_passes_full_transport_conformance_suite() {
    let dir = TempDir::new().unwrap();
    let mut cfg = RelayServerConfig::new(dir.path());
    // Disable rate limiting for high-concurrency conformance stress tests.
    cfg.per_ip_rate_limit = RateLimitConfig {
        requests_per_sec: 0.0,
        burst: 1,
    };
    cfg.per_mailbox_rate_limit = RateLimitConfig {
        requests_per_sec: 0.0,
        burst: 1,
    };
    cfg.allow_registration = false;

    let relay = RunningRelay::start(cfg, dir).await;
    let base_url = relay.base_url();
    let state = Arc::clone(&relay.state);
    let counter = Arc::new(AtomicU64::new(1));

    run_transport_conformance_suite(move || {
        let base_url = base_url.clone();
        let state = Arc::clone(&state);
        let counter = Arc::clone(&counter);
        async move {
            let id = counter.fetch_add(1, Ordering::Relaxed);
            let mut mailbox_bytes = [0u8; 16];
            mailbox_bytes[8..].copy_from_slice(&id.to_be_bytes());
            let mailbox_id = hex::encode(mailbox_bytes);
            let access_key = derive_access_key(mailbox_bytes, (id % 250 + 1) as u8);
            state
                .store
                .register_mailbox(&mailbox_id, sha256_bytes(&access_key))
                .await
                .unwrap();

            let mut client_cfg = RelayConfig::new(base_url, mailbox_id, access_key);
            client_cfg.allow_insecure_loopback_http = true;
            RelayTransport::new(client_cfg).unwrap()
        }
    })
    .await;

    relay.stop().await;
}

#[tokio::test]
async fn relay_enforces_auth_tofu_and_key_rotation() {
    let dir = TempDir::new().unwrap();
    let mut cfg = RelayServerConfig::new(dir.path());
    cfg.allow_registration = true;
    let relay = RunningRelay::start(cfg, dir).await;

    let mailbox_bytes = [0x11u8; 16];
    let mailbox_id = hex::encode(mailbox_bytes);
    let key_v1 = derive_access_key(mailbox_bytes, 1);
    let wrong_key = derive_access_key(mailbox_bytes, 2);
    let key_v2 = derive_access_key(mailbox_bytes, 3);

    let mut cfg_v1 = RelayConfig::new(relay.base_url(), &mailbox_id, key_v1);
    cfg_v1.allow_insecure_loopback_http = true;
    let client_v1 = RelayTransport::new(cfg_v1).unwrap();

    let mut cfg_wrong = RelayConfig::new(relay.base_url(), &mailbox_id, wrong_key);
    cfg_wrong.allow_insecure_loopback_http = true;
    let client_wrong = RelayTransport::new(cfg_wrong).unwrap();

    // Missing auth header returns 401.
    let raw_resp = reqwest::get(format!("{}/v1/mailboxes/{mailbox_id}/format.json", relay.base_url()))
        .await
        .unwrap();
    assert_eq!(raw_resp.status(), reqwest::StatusCode::UNAUTHORIZED);

    // Healthz is unauthenticated and returns 200 OK.
    let health = reqwest::get(format!("{}/healthz", relay.base_url()))
        .await
        .unwrap();
    assert_eq!(health.status(), reqwest::StatusCode::OK);
    assert_eq!(health.text().await.unwrap(), r#"{"status":"ok"}"#);

    // GET on an unregistered mailbox returns 401 (does not leak existence or register).
    assert!(matches!(
        client_v1.get_format().await,
        Err(TransportError::Unauthorized(_))
    ));

    // First PUT registers the mailbox via TOFU, storing only SHA-256(access_key).
    client_v1.put_format(br#"{"layout_version":1}"#).await.unwrap();
    assert_eq!(
        client_v1.get_format().await.unwrap(),
        br#"{"layout_version":1}"#
    );

    // Verify raw access_key is never stored on disk; only SHA-256(access_key) is stored.
    let auth_file = relay._dir.path().join("mailboxes").join(&mailbox_id).join(".auth");
    let stored_auth = std::fs::read_to_string(auth_file).unwrap();
    assert_eq!(stored_auth, hex::encode(sha256_bytes(&key_v1)));
    assert_ne!(stored_auth, hex::encode(key_v1));

    // Wrong key is rejected in constant time.
    assert!(matches!(
        client_wrong.get_format().await,
        Err(TransportError::Unauthorized(_))
    ));
    assert!(matches!(
        client_wrong.put_log_item(DEVICE_A, 1, b"nope").await,
        Err(TransportError::Unauthorized(_))
    ));

    // Rotate access key atomically (spec §8.3).
    client_v1.rotate_access_key(&key_v2).await.unwrap();

    // Old key is immediately locked out.
    assert!(matches!(
        client_v1.get_format().await,
        Err(TransportError::Unauthorized(_))
    ));

    // New key works immediately.
    let mut cfg_v2 = RelayConfig::new(relay.base_url(), &mailbox_id, key_v2);
    cfg_v2.allow_insecure_loopback_http = true;
    let client_v2 = RelayTransport::new(cfg_v2).unwrap();
    assert_eq!(
        client_v2.get_format().await.unwrap(),
        br#"{"layout_version":1}"#
    );

    relay.stop().await;
}

#[tokio::test]
async fn relay_enforces_item_size_and_mailbox_quota_limits() {
    let dir = TempDir::new().unwrap();
    let mut cfg = RelayServerConfig::new(dir.path());
    cfg.max_item_bytes = 64;
    cfg.max_mailbox_bytes = 100;
    cfg.allow_registration = true;
    let relay = RunningRelay::start(cfg, dir).await;

    let mailbox_bytes = [0x22u8; 16];
    let mailbox_id = hex::encode(mailbox_bytes);
    let access_key = derive_access_key(mailbox_bytes, 7);

    let mut client_cfg = RelayConfig::new(relay.base_url(), &mailbox_id, access_key);
    client_cfg.allow_insecure_loopback_http = true;
    let client = RelayTransport::new(client_cfg).unwrap();

    // Item exceeding max_item_bytes (65 > 64) returns 413 Payload Too Large.
    let oversized = vec![b'x'; 65];
    assert!(matches!(
        client.put_log_item(DEVICE_A, 1, &oversized).await,
        Err(TransportError::PayloadTooLarge(_))
    ));

    // 60 bytes succeeds (used = 60 / 100).
    let chunk_a = vec![b'a'; 60];
    client.put_log_item(DEVICE_A, 1, &chunk_a).await.unwrap();

    // Idempotent retry of the same 60-byte item does NOT double-count quota.
    client.put_log_item(DEVICE_A, 1, &chunk_a).await.unwrap();

    // Next 50-byte item would exceed 100-byte mailbox quota -> 413 Payload Too Large.
    let chunk_b = vec![b'b'; 50];
    assert!(matches!(
        client.put_log_item(DEVICE_A, 2, &chunk_b).await,
        Err(TransportError::PayloadTooLarge(_))
    ));

    // Deleting seq 1 frees 60 bytes, allowing chunk_b to succeed.
    client.delete_log_items(DEVICE_A, &[1]).await.unwrap();
    client.put_log_item(DEVICE_A, 2, &chunk_b).await.unwrap();
    assert_eq!(client.get_log_item(DEVICE_A, 2).await.unwrap(), chunk_b);

    relay.stop().await;
}

#[tokio::test]
async fn relay_enforces_rate_limits_with_retry_after() {
    let dir = TempDir::new().unwrap();
    let mut cfg = RelayServerConfig::new(dir.path());
    cfg.per_ip_rate_limit = RateLimitConfig {
        requests_per_sec: 0.1,
        burst: 3,
    };
    cfg.per_mailbox_rate_limit = RateLimitConfig {
        requests_per_sec: 0.0,
        burst: 1,
    };
    let relay = RunningRelay::start(cfg, dir).await;

    let mailbox_bytes = [0x33u8; 16];
    let mailbox_id = hex::encode(mailbox_bytes);
    let access_key = derive_access_key(mailbox_bytes, 9);
    relay
        .state
        .store
        .register_mailbox(&mailbox_id, sha256_bytes(&access_key))
        .await
        .unwrap();

    let mut client_cfg = RelayConfig::new(relay.base_url(), &mailbox_id, access_key);
    client_cfg.allow_insecure_loopback_http = true;
    let client = RelayTransport::new(client_cfg).unwrap();

    // First 3 requests consume the burst cleanly.
    for _ in 0..3 {
        assert!(client.list_devices().await.unwrap().is_empty());
    }

    // 4th immediate request is rate-limited with Retry-After.
    let err = client.list_devices().await.unwrap_err();
    assert!(
        matches!(err, TransportError::RateLimited { retry_after_ms: Some(ms) } if ms >= 1000),
        "expected RateLimited with retry_after_ms, got {err:?}"
    );

    relay.stop().await;
}

#[tokio::test]
async fn relay_transport_supports_https_custom_ca_and_spki_pin() {
    // Generate a private CA and leaf certificate for 127.0.0.1.
    let ca_key = KeyPair::generate().unwrap();
    let mut ca_params = CertificateParams::default();
    ca_params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    ca_params
        .distinguished_name
        .push(DnType::CommonName, "Seton Test Private CA");
    let ca_cert = ca_params.self_signed(&ca_key).unwrap();

    let leaf_key = KeyPair::generate().unwrap();
    let mut leaf_params = CertificateParams::new(vec!["localhost".to_string()]).unwrap();
    leaf_params
        .subject_alt_names
        .push(SanType::IpAddress("127.0.0.1".parse().unwrap()));
    let leaf_cert = leaf_params.signed_by(&leaf_key, &ca_cert, &ca_key).unwrap();

    let leaf_der = CertificateDer::from(leaf_cert.der().to_vec());
    let ca_der = CertificateDer::from(ca_cert.der().to_vec());
    let spki_pin = format_spki_pin_b64u(&spki_sha256_from_der(leaf_der.as_ref()).unwrap());
    let ca_pem = ca_cert.pem().into_bytes();

    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let tls_cfg = rustls::ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![leaf_der, ca_der],
            PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(leaf_key.serialize_der())),
        )
        .unwrap();
    let acceptor = TlsAcceptor::from(Arc::new(tls_cfg));

    let dir = TempDir::new().unwrap();
    let state = RelayState::new(RelayServerConfig::new(dir.path())).unwrap();
    let router = build_router(Arc::clone(&state));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();

    let server_task = tokio::spawn(async move {
        loop {
            let Ok((stream, _peer)) = listener.accept().await else {
                break;
            };
            let acceptor = acceptor.clone();
            let router = router.clone();
            tokio::spawn(async move {
                let Ok(tls_stream) = acceptor.accept(stream).await else {
                    return;
                };
                let io = TokioIo::new(tls_stream);
                let svc = service_fn(move |req| {
                    let router = router.clone();
                    async move { router.oneshot(req).await }
                });
                let _ = hyper::server::conn::http1::Builder::new()
                    .serve_connection(io, svc)
                    .await;
            });
        }
    });

    let mailbox_bytes = [0x44u8; 16];
    let mailbox_id = hex::encode(mailbox_bytes);
    let access_key = derive_access_key(mailbox_bytes, 11);
    let https_url = format!("https://127.0.0.1:{}", addr.port());

    // 1. Default WebPKI trust rejects the private CA certificate.
    let untrusted =
        RelayTransport::new(RelayConfig::new(&https_url, &mailbox_id, access_key)).unwrap();
    assert!(untrusted.put_format(br#"{"layout_version":1}"#).await.is_err());

    // 2. Custom Root CA PEM succeeds over HTTPS.
    let mut ca_cfg = RelayConfig::new(&https_url, &mailbox_id, access_key);
    ca_cfg.tls = TlsTrustConfig {
        custom_root_ca_pem: Some(ca_pem),
        spki_sha256_pin_b64u: None,
    };
    let ca_client = RelayTransport::new(ca_cfg).unwrap();
    ca_client.put_format(br#"{"layout_version":1}"#).await.unwrap();

    // 3. SPKI SHA-256 pin succeeds over HTTPS.
    let mut pin_cfg = RelayConfig::new(&https_url, &mailbox_id, access_key);
    pin_cfg.tls = TlsTrustConfig {
        custom_root_ca_pem: None,
        spki_sha256_pin_b64u: Some(spki_pin),
    };
    let pin_client = RelayTransport::new(pin_cfg).unwrap();
    assert_eq!(
        pin_client.get_format().await.unwrap(),
        br#"{"layout_version":1}"#
    );

    server_task.abort();
}
