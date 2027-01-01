//! WebDAV storage backend implementing [`Transport`] over RFC 4918.
//!
//! Conforms to `docs/sync-mailbox-spec.md` §3, §5.2, §6.1, §6.2, §6.3, and §7:
//! - Uses `reqwest` with `rustls` (never OpenSSL) and TLS 1.2+ (TLS 1.3 preferred).
//! - Enforces `https://` by default; `http://` is permitted only for loopback addresses
//!   when explicitly opted in for local testing.
//! - Supports private home-server TLS trust via custom PEM root CA import and/or
//!   constant-time SPKI SHA-256 fingerprint pinning, without any blanket TLS-disable escape hatch.
//! - Keeps WebDAV transport credentials strictly separate from the mailbox encryption secret.

use std::collections::HashSet;
use std::fmt;
use std::sync::Arc;
use std::time::Duration;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use percent_encoding::percent_decode_str;
use reqwest::header::{CONTENT_TYPE, ETAG, IF_MATCH, IF_NONE_MATCH, RETRY_AFTER};
use reqwest::{Client, Method, RequestBuilder, StatusCode};
use rustls::client::WebPkiServerVerifier;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::WebPkiSupportedAlgorithms;
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, RootCertStore, SignatureScheme};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::sync::RwLock;
use url::{Host, Url};
use zeroize::Zeroize;

use super::{
    BoxFuture, FORMAT_PATH, MANIFEST_PATH, ManifestObject, Transport, TransportError,
    TransportResult, ack_path, blob_path, log_item_path, parse_log_item_filename, snapshot_path,
    validate_blob_id, validate_device_id, validate_seq, validate_snapshot_id,
};

const DEFAULT_TIMEOUT: Duration = Duration::from_secs(30);
const PROPFIND_BODY: &str = concat!(
    "<?xml version=\"1.0\" encoding=\"utf-8\"?>",
    "<d:propfind xmlns:d=\"DAV:\">",
    "<d:prop><d:resourcetype/></d:prop>",
    "</d:propfind>"
);

/// Transport-layer WebDAV authentication credentials.
///
/// Strictly separate from the mailbox encryption secret (`root_secret` / `enc_key`).
/// Sensitive fields are zeroized on drop and redacted from `Debug` output.
#[derive(Clone, PartialEq, Eq)]
pub enum WebDavCredentials {
    /// No `Authorization` header (for unauthenticated local/test endpoints).
    None,
    /// HTTP Basic authentication (recommended: per-device Nextcloud app password).
    Basic { username: String, password: String },
    /// HTTP Bearer token authentication.
    Bearer { token: String },
}

impl Drop for WebDavCredentials {
    fn drop(&mut self) {
        match self {
            Self::None => {}
            Self::Basic { username, password } => {
                username.zeroize();
                password.zeroize();
            }
            Self::Bearer { token } => {
                token.zeroize();
            }
        }
    }
}

impl fmt::Debug for WebDavCredentials {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::None => f.write_str("WebDavCredentials::None"),
            Self::Basic { username, .. } => f
                .debug_struct("WebDavCredentials::Basic")
                .field("username", username)
                .field("password", &"[REDACTED]")
                .finish(),
            Self::Bearer { .. } => f
                .debug_struct("WebDavCredentials::Bearer")
                .field("token", &"[REDACTED]")
                .finish(),
        }
    }
}

/// Private home-server TLS trust configuration (spec §6.2).
///
/// Intentionally omits any "disable certificate verification" option.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TlsTrustConfig {
    /// Optional PEM-encoded private root CA certificate(s) trusted for this endpoint.
    /// Full X.509 chain validation, expiration, and hostname/SAN verification remain enforced.
    pub custom_root_ca_pem: Option<Vec<u8>>,
    /// Optional 43-character Base64url (no padding) SHA-256 fingerprint of the server's
    /// Subject Public Key Info (SPKI), matching the `fp` parameter in pairing URIs.
    pub spki_sha256_pin_b64u: Option<String>,
}

/// Configuration for constructing a [`WebDavTransport`].
#[derive(Debug, Clone)]
pub struct WebDavConfig {
    /// User-configured WebDAV base collection URL (must be `https://` unless loopback testing).
    pub base_url: String,
    /// 32 lowercase hex character mailbox identifier.
    /// Mailbox objects live under `<base_url>/seton-<mailbox_id>/`.
    pub mailbox_id: String,
    /// Separate WebDAV transport credentials (never the mailbox encryption secret).
    pub credentials: WebDavCredentials,
    /// Private home-server TLS certificate trust settings.
    pub tls: TlsTrustConfig,
    /// Per-request HTTP timeout (defaults to 30 seconds).
    pub timeout: Duration,
    /// Permit plain `http://` ONLY when the host is a loopback address
    /// (`localhost`, `127.0.0.1`, `[::1]`). Non-loopback `http://` is ALWAYS rejected.
    pub allow_insecure_loopback_http: bool,
}

impl WebDavConfig {
    /// Create a new HTTPS-enforced WebDAV configuration with default timeout and system/WebPKI TLS trust.
    pub fn new(
        base_url: impl Into<String>,
        mailbox_id: impl Into<String>,
        credentials: WebDavCredentials,
    ) -> Self {
        Self {
            base_url: base_url.into(),
            mailbox_id: mailbox_id.into(),
            credentials,
            tls: TlsTrustConfig::default(),
            timeout: DEFAULT_TIMEOUT,
            allow_insecure_loopback_http: false,
        }
    }
}

/// RFC 4918 WebDAV backend for Seton encrypted mailboxes.
pub struct WebDavTransport {
    client: Client,
    /// Base mailbox root URL without a trailing slash: `<base_url>/seton-<mailbox_id>`.
    mailbox_root: Url,
    credentials: WebDavCredentials,
    known_collections: RwLock<HashSet<String>>,
}

impl fmt::Debug for WebDavTransport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("WebDavTransport")
            .field("mailbox_root", &self.mailbox_root.as_str())
            .field("credentials", &self.credentials)
            .finish()
    }
}

impl WebDavTransport {
    /// Construct a validated [`WebDavTransport`] enforcing HTTPS and TLS trust rules.
    pub fn new(config: WebDavConfig) -> TransportResult<Self> {
        validate_mailbox_id(&config.mailbox_id)?;

        let mut base = Url::parse(config.base_url.trim()).map_err(|err| {
            TransportError::InvalidArgument(format!("invalid WebDAV base_url: {err}"))
        })?;

        if !base.username().is_empty() || base.password().is_some() {
            return Err(TransportError::InvalidArgument(
                "WebDAV credentials must be provided via WebDavCredentials, not embedded in base_url"
                    .to_string(),
            ));
        }

        match base.scheme() {
            "https" => {}
            "http" => {
                if !config.allow_insecure_loopback_http || !is_loopback_host(&base) {
                    return Err(TransportError::InvalidArgument(
                        "WebDAV transport requires https:// (plain http:// is only allowed for loopback testing)"
                            .to_string(),
                    ));
                }
            }
            other => {
                return Err(TransportError::InvalidArgument(format!(
                    "unsupported WebDAV URL scheme: {other}"
                )));
            }
        }

        if base.host().is_none() {
            return Err(TransportError::InvalidArgument(
                "WebDAV base_url must include a host".to_string(),
            ));
        }

        // Normalize base path (strip trailing slashes) and append `/seton-<mailbox_id>`.
        let trimmed_path = base.path().trim_end_matches('/');
        let root_path = format!("{trimmed_path}/seton-{}", config.mailbox_id);
        base.set_path(&root_path);
        base.set_query(None);
        base.set_fragment(None);

        let tls_config = build_tls_client_config(&config.tls)?;
        let client = Client::builder()
            .use_preconfigured_tls(tls_config)
            .redirect(reqwest::redirect::Policy::none())
            .timeout(config.timeout)
            .build()
            .map_err(|err| {
                TransportError::Backend(format!("failed to build WebDAV HTTP client: {err}"))
            })?;

        Ok(Self {
            client,
            mailbox_root: base,
            credentials: config.credentials,
            known_collections: RwLock::new(HashSet::new()),
        })
    }

    /// Returns the resolved mailbox root URL (`<base_url>/seton-<mailbox_id>`).
    pub fn mailbox_root_url(&self) -> &Url {
        &self.mailbox_root
    }

    fn object_url(&self, rel_path: &str) -> Url {
        let mut url = self.mailbox_root.clone();
        let root_path = url.path().trim_end_matches('/');
        let rel = rel_path.trim_start_matches('/');
        let full_path = if rel.is_empty() {
            root_path.to_string()
        } else {
            format!("{root_path}/{rel}")
        };
        url.set_path(&full_path);
        url
    }

    fn collection_url(&self, rel_dir: &str) -> Url {
        let mut url = self.object_url(rel_dir);
        let path = url.path().trim_end_matches('/');
        url.set_path(&format!("{path}/"));
        url
    }

    fn request(&self, method: Method, url: Url) -> RequestBuilder {
        let req = self.client.request(method, url);
        match &self.credentials {
            WebDavCredentials::None => req,
            WebDavCredentials::Basic { username, password } => {
                req.basic_auth(username, Some(password))
            }
            WebDavCredentials::Bearer { token } => req.bearer_auth(token),
        }
    }

    async fn ensure_collection(&self, rel_dir: &str) -> TransportResult<()> {
        let normalized = rel_dir.trim_matches('/');
        if self.known_collections.read().await.contains(normalized) {
            return Ok(());
        }

        // Build ancestor chain from mailbox root (`""`) down to `normalized`.
        let mut chain = vec![String::new()];
        if !normalized.is_empty() {
            let mut acc = String::new();
            for segment in normalized.split('/') {
                if !acc.is_empty() {
                    acc.push('/');
                }
                acc.push_str(segment);
                chain.push(acc.clone());
            }
        }

        for dir in chain {
            if self.known_collections.read().await.contains(&dir) {
                continue;
            }
            self.mkcol(&dir).await?;
            self.known_collections.write().await.insert(dir);
        }

        Ok(())
    }

    async fn invalidate_collections(&self) {
        self.known_collections.write().await.clear();
    }

    async fn mkcol(&self, rel_dir: &str) -> TransportResult<()> {
        let mkcol = Method::from_bytes(b"MKCOL").expect("MKCOL is a valid HTTP method");
        let url = self.collection_url(rel_dir);
        let resp = self
            .request(mkcol, url)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        match resp.status() {
            StatusCode::CREATED
            | StatusCode::OK
            | StatusCode::NO_CONTENT
            | StatusCode::METHOD_NOT_ALLOWED => Ok(()),
            // Some WebDAV servers redirect MKCOL on an already-existing collection.
            StatusCode::MOVED_PERMANENTLY
            | StatusCode::FOUND
            | StatusCode::PERMANENT_REDIRECT => Ok(()),
            status => Err(map_status_error(status, &resp, format!("MKCOL {rel_dir}"))),
        }
    }

    async fn get_bytes(&self, rel_path: &str) -> TransportResult<(Vec<u8>, Option<String>)> {
        let url = self.object_url(rel_path);
        let resp = self
            .request(Method::GET, url)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        match resp.status() {
            StatusCode::OK => {
                let etag = extract_etag(&resp);
                let bytes = resp.bytes().await.map_err(map_reqwest_error)?.to_vec();
                Ok((bytes, etag))
            }
            StatusCode::NOT_FOUND => Err(TransportError::NotFound(rel_path.to_string())),
            status => Err(map_status_error(status, &resp, format!("GET {rel_path}"))),
        }
    }

    async fn head_etag(&self, rel_path: &str) -> TransportResult<Option<String>> {
        let url = self.object_url(rel_path);
        let resp = self
            .request(Method::HEAD, url)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        match resp.status() {
            StatusCode::OK | StatusCode::NO_CONTENT => Ok(extract_etag(&resp)),
            StatusCode::NOT_FOUND => Err(TransportError::NotFound(rel_path.to_string())),
            status => Err(map_status_error(status, &resp, format!("HEAD {rel_path}"))),
        }
    }

    async fn put_immutable(
        &self,
        parent_dir: &str,
        rel_path: &str,
        content_type: &str,
        bytes: &[u8],
    ) -> TransportResult<()> {
        self.ensure_collection(parent_dir).await?;

        let mut retried_missing_parent = false;
        loop {
            let url = self.object_url(rel_path);
            let resp = self
                .request(Method::PUT, url)
                .header(CONTENT_TYPE, content_type)
                .header(IF_NONE_MATCH, "*")
                .body(bytes.to_vec())
                .send()
                .await
                .map_err(map_reqwest_error)?;

            match resp.status() {
                StatusCode::OK | StatusCode::CREATED | StatusCode::NO_CONTENT => return Ok(()),
                StatusCode::PRECONDITION_FAILED => {
                    // Resource already exists; verify byte-for-byte idempotency.
                    let (existing, _) = self.get_bytes(rel_path).await?;
                    if existing == bytes {
                        return Ok(());
                    }
                    return Err(TransportError::Conflict(rel_path.to_string()));
                }
                StatusCode::CONFLICT | StatusCode::NOT_FOUND if !retried_missing_parent => {
                    // Parent collection may have been removed externally; recreate and retry once.
                    retried_missing_parent = true;
                    self.invalidate_collections().await;
                    self.ensure_collection(parent_dir).await?;
                }
                status => {
                    return Err(map_status_error(status, &resp, format!("PUT {rel_path}")));
                }
            }
        }
    }

    async fn put_mutable(
        &self,
        parent_dir: &str,
        rel_path: &str,
        bytes: &[u8],
        if_match: Option<&str>,
    ) -> TransportResult<Option<String>> {
        self.ensure_collection(parent_dir).await?;

        let mut retried_missing_parent = false;
        loop {
            let url = self.object_url(rel_path);
            let mut req = self
                .request(Method::PUT, url)
                .header(CONTENT_TYPE, "application/octet-stream")
                .body(bytes.to_vec());

            if let Some(etag) = if_match {
                req = req.header(IF_MATCH, etag);
            }

            let resp = req.send().await.map_err(map_reqwest_error)?;
            match resp.status() {
                StatusCode::OK | StatusCode::CREATED | StatusCode::NO_CONTENT => {
                    let etag = extract_etag(&resp);
                    return Ok(etag);
                }
                StatusCode::PRECONDITION_FAILED => {
                    return Err(TransportError::PreconditionFailed {
                        expected: if_match.map(str::to_string),
                        actual: None,
                    });
                }
                StatusCode::CONFLICT | StatusCode::NOT_FOUND if !retried_missing_parent => {
                    retried_missing_parent = true;
                    self.invalidate_collections().await;
                    self.ensure_collection(parent_dir).await?;
                }
                status => {
                    return Err(map_status_error(status, &resp, format!("PUT {rel_path}")));
                }
            }
        }
    }

    async fn delete_if_present(&self, rel_path: &str) -> TransportResult<()> {
        let url = self.object_url(rel_path);
        let resp = self
            .request(Method::DELETE, url)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        match resp.status() {
            StatusCode::OK
            | StatusCode::ACCEPTED
            | StatusCode::NO_CONTENT
            | StatusCode::NOT_FOUND => Ok(()),
            status => Err(map_status_error(
                status,
                &resp,
                format!("DELETE {rel_path}"),
            )),
        }
    }

    async fn propfind_children(&self, rel_dir: &str) -> TransportResult<Vec<PropfindEntry>> {
        let propfind = Method::from_bytes(b"PROPFIND").expect("PROPFIND is a valid HTTP method");
        let url = self.collection_url(rel_dir);
        let collection_path = normalize_dav_path(url.path());

        let resp = self
            .request(propfind, url)
            .header("Depth", "1")
            .header(CONTENT_TYPE, "application/xml; charset=utf-8")
            .body(PROPFIND_BODY)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        match resp.status() {
            StatusCode::NOT_FOUND => Ok(Vec::new()),
            StatusCode::MULTI_STATUS | StatusCode::OK => {
                let xml = resp.text().await.map_err(map_reqwest_error)?;
                parse_propfind_multistatus(&xml, &collection_path)
            }
            status => Err(map_status_error(
                status,
                &resp,
                format!("PROPFIND {rel_dir}"),
            )),
        }
    }
}

impl Transport for WebDavTransport {
    fn get_format(&self) -> BoxFuture<'_, TransportResult<Vec<u8>>> {
        Box::pin(async move { Ok(self.get_bytes(FORMAT_PATH).await?.0) })
    }

    fn put_format<'a>(&'a self, bytes: &'a [u8]) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.put_immutable("", FORMAT_PATH, "application/json", bytes)
                .await
        })
    }

    fn get_manifest(&self) -> BoxFuture<'_, TransportResult<ManifestObject>> {
        Box::pin(async move {
            let (bytes, etag) = self.get_bytes(MANIFEST_PATH).await?;
            Ok(ManifestObject { bytes, etag })
        })
    }

    fn put_manifest<'a>(
        &'a self,
        bytes: &'a [u8],
        if_match: Option<&'a str>,
    ) -> BoxFuture<'a, TransportResult<Option<String>>> {
        Box::pin(async move {
            let etag = self
                .put_mutable("state", MANIFEST_PATH, bytes, if_match)
                .await?;
            if etag.is_some() {
                return Ok(etag);
            }
            // Some WebDAV servers omit ETag on PUT responses; follow up with HEAD.
            self.head_etag(MANIFEST_PATH).await
        })
    }

    fn put_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            validate_seq(seq)?;
            let parent = format!("logs/{device_id}");
            let path = log_item_path(device_id, seq);
            self.put_immutable(&parent, &path, "application/octet-stream", bytes)
                .await
        })
    }

    fn list_devices(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            let entries = self.propfind_children("logs").await?;
            let mut devices: Vec<String> = entries
                .into_iter()
                .filter(|e| e.is_collection || !e.name.ends_with(".enc"))
                .filter(|e| validate_device_id(&e.name).is_ok())
                .map(|e| e.name)
                .collect();
            devices.sort();
            devices.dedup();
            Ok(devices)
        })
    }

    fn list_log_items<'a>(
        &'a self,
        device_id: &'a str,
        after_seq: u64,
        limit: Option<usize>,
    ) -> BoxFuture<'a, TransportResult<Vec<u64>>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            if limit == Some(0) {
                return Ok(Vec::new());
            }
            let dir = format!("logs/{device_id}");
            let entries = self.propfind_children(&dir).await?;
            let mut seqs: Vec<u64> = entries
                .into_iter()
                .filter(|e| !e.is_collection)
                .filter_map(|e| parse_log_item_filename(&e.name))
                .filter(|&seq| seq > after_seq)
                .collect();
            seqs.sort_unstable();
            seqs.dedup();
            if let Some(lim) = limit {
                seqs.truncate(lim);
            }
            Ok(seqs)
        })
    }

    fn get_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
    ) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            validate_seq(seq)?;
            let path = log_item_path(device_id, seq);
            Ok(self.get_bytes(&path).await?.0)
        })
    }

    fn delete_log_items<'a>(
        &'a self,
        device_id: &'a str,
        seqs: &'a [u64],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            for &seq in seqs {
                validate_seq(seq)?;
            }
            for &seq in seqs {
                let path = log_item_path(device_id, seq);
                self.delete_if_present(&path).await?;
            }
            Ok(())
        })
    }

    fn put_ack<'a>(
        &'a self,
        device_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            let path = ack_path(device_id);
            let _ = self.put_mutable("acks", &path, bytes, None).await?;
            Ok(())
        })
    }

    fn get_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            let path = ack_path(device_id);
            Ok(self.get_bytes(&path).await?.0)
        })
    }

    fn list_acks(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            let entries = self.propfind_children("acks").await?;
            let mut devices: Vec<String> = entries
                .into_iter()
                .filter(|e| !e.is_collection)
                .filter_map(|e| e.name.strip_suffix(".enc").map(str::to_string))
                .filter(|id| validate_device_id(id).is_ok())
                .collect();
            devices.sort();
            devices.dedup();
            Ok(devices)
        })
    }

    fn delete_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_device_id(device_id)?;
            let path = ack_path(device_id);
            self.delete_if_present(&path).await
        })
    }

    fn put_snapshot<'a>(
        &'a self,
        snapshot_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_snapshot_id(snapshot_id)?;
            let path = snapshot_path(snapshot_id);
            self.put_immutable("snapshots", &path, "application/octet-stream", bytes)
                .await
        })
    }

    fn get_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            validate_snapshot_id(snapshot_id)?;
            let path = snapshot_path(snapshot_id);
            Ok(self.get_bytes(&path).await?.0)
        })
    }

    fn list_snapshots(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            let entries = self.propfind_children("snapshots").await?;
            let mut snaps: Vec<String> = entries
                .into_iter()
                .filter(|e| !e.is_collection)
                .filter_map(|e| e.name.strip_suffix(".enc").map(str::to_string))
                .filter(|id| validate_snapshot_id(id).is_ok())
                .collect();
            snaps.sort();
            snaps.dedup();
            Ok(snaps)
        })
    }

    fn delete_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_snapshot_id(snapshot_id)?;
            let path = snapshot_path(snapshot_id);
            self.delete_if_present(&path).await
        })
    }

    fn put_blob<'a>(
        &'a self,
        blob_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_blob_id(blob_id)?;
            let path = blob_path(blob_id);
            self.put_immutable("blobs", &path, "application/octet-stream", bytes)
                .await
        })
    }

    fn get_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            validate_blob_id(blob_id)?;
            let path = blob_path(blob_id);
            Ok(self.get_bytes(&path).await?.0)
        })
    }

    fn blob_exists<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<bool>> {
        Box::pin(async move {
            validate_blob_id(blob_id)?;
            let path = blob_path(blob_id);
            let url = self.object_url(&path);
            let resp = self
                .request(Method::HEAD, url)
                .send()
                .await
                .map_err(map_reqwest_error)?;

            match resp.status() {
                StatusCode::OK | StatusCode::NO_CONTENT => Ok(true),
                StatusCode::NOT_FOUND => Ok(false),
                status => Err(map_status_error(status, &resp, format!("HEAD {path}"))),
            }
        })
    }

    fn delete_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            validate_blob_id(blob_id)?;
            let path = blob_path(blob_id);
            self.delete_if_present(&path).await
        })
    }
}

// ---------------------------------------------------------------------------
// Validation & HTTP helpers
// ---------------------------------------------------------------------------

fn validate_mailbox_id(mailbox_id: &str) -> TransportResult<()> {
    if mailbox_id.len() != 32
        || !mailbox_id
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
    {
        return Err(TransportError::InvalidArgument(format!(
            "mailbox_id must be 32 lowercase hex chars: {mailbox_id}"
        )));
    }
    Ok(())
}

fn is_loopback_host(url: &Url) -> bool {
    match url.host() {
        Some(Host::Domain(domain)) => domain.eq_ignore_ascii_case("localhost"),
        Some(Host::Ipv4(ip)) => ip.is_loopback(),
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

fn extract_etag(resp: &reqwest::Response) -> Option<String> {
    resp.headers()
        .get(ETAG)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn map_reqwest_error(err: reqwest::Error) -> TransportError {
    if err.is_timeout() {
        TransportError::Timeout(err.to_string())
    } else if err.is_connect() {
        TransportError::ConnectionDropped(err.to_string())
    } else {
        TransportError::Backend(err.to_string())
    }
}

fn map_status_error(
    status: StatusCode,
    resp: &reqwest::Response,
    context: String,
) -> TransportError {
    match status {
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN => {
            TransportError::Unauthorized(format!("{context}: HTTP {status}"))
        }
        StatusCode::NOT_FOUND => TransportError::NotFound(format!("{context}: HTTP 404")),
        StatusCode::CONFLICT => TransportError::Conflict(format!("{context}: HTTP 409")),
        StatusCode::PRECONDITION_FAILED => TransportError::PreconditionFailed {
            expected: None,
            actual: None,
        },
        StatusCode::PAYLOAD_TOO_LARGE => {
            TransportError::PayloadTooLarge(format!("{context}: HTTP 413"))
        }
        StatusCode::TOO_MANY_REQUESTS => {
            let retry_after_ms = resp
                .headers()
                .get(RETRY_AFTER)
                .and_then(|v| v.to_str().ok())
                .and_then(|s| s.trim().parse::<u64>().ok())
                .map(|secs| secs.saturating_mul(1000));
            TransportError::RateLimited { retry_after_ms }
        }
        _ => TransportError::Backend(format!("{context}: HTTP {status}")),
    }
}

// ---------------------------------------------------------------------------
// PROPFIND XML parsing (RFC 4918, namespace-agnostic across DAV dialects)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
struct PropfindEntry {
    name: String,
    is_collection: bool,
}

fn is_dav_tag(node: roxmltree::Node<'_, '_>, local_name: &str) -> bool {
    node.is_element()
        && node.tag_name().name().eq_ignore_ascii_case(local_name)
        && matches!(node.tag_name().namespace(), Some("DAV:") | None)
}

fn normalize_dav_path(raw: &str) -> String {
    let path_only = if raw.starts_with("http://") || raw.starts_with("https://") {
        Url::parse(raw)
            .map(|u| u.path().to_string())
            .unwrap_or_else(|_| raw.to_string())
    } else {
        raw.split(['?', '#']).next().unwrap_or(raw).to_string()
    };

    let decoded = percent_decode_str(&path_only).decode_utf8_lossy();
    let trimmed = decoded.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        "/".to_string()
    } else if trimmed.starts_with('/') {
        trimmed.to_string()
    } else {
        format!("/{trimmed}")
    }
}

fn parse_propfind_multistatus(
    xml: &str,
    collection_path: &str,
) -> TransportResult<Vec<PropfindEntry>> {
    let doc = roxmltree::Document::parse(xml).map_err(|err| {
        TransportError::Backend(format!("failed to parse WebDAV PROPFIND XML: {err}"))
    })?;

    let prefix = if collection_path == "/" {
        "/".to_string()
    } else {
        format!("{collection_path}/")
    };

    let mut entries = Vec::new();

    for response in doc
        .descendants()
        .filter(|n| is_dav_tag(*n, "response"))
    {
        let Some(href_node) = response.children().find(|n| is_dav_tag(*n, "href")) else {
            continue;
        };
        let Some(href_text) = href_node.text() else {
            continue;
        };

        let normalized = normalize_dav_path(href_text);
        if normalized == collection_path {
            // Skip the collection itself.
            continue;
        }

        let Some(remainder) = normalized.strip_prefix(&prefix) else {
            continue;
        };
        if remainder.is_empty() || remainder.contains('/') {
            // Ignore unexpected grandchildren or empty segments.
            continue;
        }

        let is_collection = response
            .descendants()
            .filter(|n| is_dav_tag(*n, "resourcetype"))
            .any(|rt| rt.children().any(|c| is_dav_tag(c, "collection")))
            || href_text.trim().ends_with('/');

        entries.push(PropfindEntry {
            name: remainder.to_string(),
            is_collection,
        });
    }

    Ok(entries)
}

// ---------------------------------------------------------------------------
// TLS & Private Home-Server Certificate Verification (spec §6.1, §6.2)
// ---------------------------------------------------------------------------

/// Compute the SHA-256 hash of a DER-encoded X.509 certificate's Subject Public Key Info (SPKI).
pub fn spki_sha256_from_der(cert_der: &[u8]) -> TransportResult<[u8; 32]> {
    let spki = extract_spki_from_der(cert_der)?;
    Ok(Sha256::digest(spki).into())
}

/// Format a 32-byte SPKI SHA-256 digest as the 43-char Base64url (no padding) pin used in pairing URIs.
pub fn format_spki_pin_b64u(digest: &[u8; 32]) -> String {
    URL_SAFE_NO_PAD.encode(digest)
}

/// Parse a 43-char Base64url (no padding) SPKI SHA-256 fingerprint into its raw 32 bytes.
pub fn parse_spki_pin_b64u(pin: &str) -> TransportResult<[u8; 32]> {
    let trimmed = pin.trim();
    if trimmed.len() != 43 {
        return Err(TransportError::InvalidArgument(
            "SPKI SHA-256 pin must be 43 Base64url characters (no padding)".to_string(),
        ));
    }
    let decoded = URL_SAFE_NO_PAD.decode(trimmed).map_err(|err| {
        TransportError::InvalidArgument(format!("invalid Base64url SPKI pin: {err}"))
    })?;
    decoded.try_into().map_err(|_| {
        TransportError::InvalidArgument("SPKI SHA-256 pin must decode to 32 bytes".to_string())
    })
}

fn build_tls_client_config(tls: &TlsTrustConfig) -> TransportResult<ClientConfig> {
    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let supported_algs = provider.signature_verification_algorithms;

    let custom_root_store = if let Some(pem_bytes) = tls.custom_root_ca_pem.as_deref() {
        let mut store = RootCertStore::empty();
        let mut count = 0usize;
        for cert in CertificateDer::pem_slice_iter(pem_bytes) {
            let cert = cert.map_err(|err| {
                TransportError::InvalidArgument(format!("invalid custom root CA PEM: {err}"))
            })?;
            store.add(cert).map_err(|err| {
                TransportError::InvalidArgument(format!(
                    "failed to add custom root CA certificate: {err}"
                ))
            })?;
            count += 1;
        }
        if count == 0 {
            return Err(TransportError::InvalidArgument(
                "custom_root_ca_pem did not contain any PEM certificates".to_string(),
            ));
        }
        Some(Arc::new(store))
    } else {
        None
    };

    let expected_pin = tls
        .spki_sha256_pin_b64u
        .as_deref()
        .map(parse_spki_pin_b64u)
        .transpose()?;

    let builder = ClientConfig::builder_with_provider(Arc::clone(&provider))
        .with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])
        .map_err(|err| TransportError::Backend(format!("failed to configure TLS versions: {err}")))?;

    let config = match (custom_root_store, expected_pin) {
        (None, None) => {
            let mut store = RootCertStore::empty();
            store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
            builder.with_root_certificates(store).with_no_client_auth()
        }
        (Some(store), None) => {
            let verifier = WebPkiServerVerifier::builder_with_provider(store, Arc::clone(&provider))
                .build()
                .map_err(|err| {
                    TransportError::Backend(format!("failed to build custom CA verifier: {err}"))
                })?;
            builder
                .dangerous()
                .with_custom_certificate_verifier(verifier)
                .with_no_client_auth()
        }
        (maybe_store, Some(pin)) => {
            let chain_verifier: Option<Arc<dyn ServerCertVerifier>> = match maybe_store {
                Some(store) => {
                    let v = WebPkiServerVerifier::builder_with_provider(store, Arc::clone(&provider))
                        .build()
                        .map_err(|err| {
                            TransportError::Backend(format!(
                                "failed to build custom CA verifier: {err}"
                            ))
                        })?;
                    Some(v)
                }
                None => None,
            };
            let verifier = Arc::new(SpkiPinVerifier {
                expected_pin: pin,
                supported_algs,
                chain_verifier,
            });
            builder
                .dangerous()
                .with_custom_certificate_verifier(verifier)
                .with_no_client_auth()
        }
    };

    Ok(config)
}

#[derive(Debug)]
struct SpkiPinError(&'static str);

impl fmt::Display for SpkiPinError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for SpkiPinError {}

#[derive(Debug)]
struct SpkiPinVerifier {
    expected_pin: [u8; 32],
    supported_algs: WebPkiSupportedAlgorithms,
    chain_verifier: Option<Arc<dyn ServerCertVerifier>>,
}

impl ServerCertVerifier for SpkiPinVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        server_name: &ServerName<'_>,
        ocsp_response: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        if let Some(chain_verifier) = &self.chain_verifier {
            chain_verifier.verify_server_cert(
                end_entity,
                intermediates,
                server_name,
                ocsp_response,
                now,
            )?;
        }

        let actual_pin = spki_sha256_from_der(end_entity.as_ref()).map_err(|_| {
            rustls::Error::InvalidCertificate(rustls::CertificateError::BadEncoding)
        })?;

        if actual_pin.as_slice().ct_eq(&self.expected_pin).into() {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::InvalidCertificate(
                rustls::CertificateError::Other(rustls::OtherError(Arc::new(SpkiPinError(
                    "server SPKI SHA-256 fingerprint does not match pinned value",
                )))),
            ))
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &self.supported_algs)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &self.supported_algs)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.supported_algs.supported_schemes()
    }
}

/// Extract the raw DER TLV bytes of `subjectPublicKeyInfo` from a DER-encoded X.509 certificate.
fn extract_spki_from_der(cert_der: &[u8]) -> TransportResult<&[u8]> {
    let (cert_tag, cert_val, cert_rest) = parse_der_tlv(cert_der)?;
    if cert_tag != 0x30 || !cert_rest.is_empty() {
        return Err(TransportError::InvalidArgument(
            "invalid X.509 DER certificate outer SEQUENCE".to_string(),
        ));
    }

    let (tbs_tag, tbs_val, _) = parse_der_tlv(cert_val)?;
    if tbs_tag != 0x30 {
        return Err(TransportError::InvalidArgument(
            "invalid X.509 DER TBSCertificate SEQUENCE".to_string(),
        ));
    }

    let mut cursor = tbs_val;

    // Optional explicit [0] version tag.
    if cursor.first() == Some(&0xA0) {
        let (_, _, rest) = parse_der_tlv(cursor)?;
        cursor = rest;
    }

    // Skip: serialNumber, signature, issuer, validity, subject (5 fields).
    for _ in 0..5 {
        let (_, _, rest) = parse_der_tlv(cursor)?;
        cursor = rest;
    }

    // Next element is subjectPublicKeyInfo (SEQUENCE, tag 0x30).
    let (spki_tag, _, rest) = parse_der_tlv(cursor)?;
    if spki_tag != 0x30 {
        return Err(TransportError::InvalidArgument(
            "invalid X.509 DER SubjectPublicKeyInfo SEQUENCE".to_string(),
        ));
    }

    let spki_len = cursor.len() - rest.len();
    Ok(&cursor[..spki_len])
}

/// Parse one DER TLV element, returning `(tag, value_slice, remaining_slice)`.
fn parse_der_tlv(input: &[u8]) -> TransportResult<(u8, &[u8], &[u8])> {
    let (&tag, after_tag) = input.split_first().ok_or_else(|| {
        TransportError::InvalidArgument("unexpected EOF while reading DER tag".to_string())
    })?;
    let (&first_len, after_len_byte) = after_tag.split_first().ok_or_else(|| {
        TransportError::InvalidArgument("unexpected EOF while reading DER length".to_string())
    })?;

    let (len, value_and_rest) = if first_len & 0x80 == 0 {
        (usize::from(first_len), after_len_byte)
    } else {
        let num_octets = usize::from(first_len & 0x7F);
        if num_octets == 0 || num_octets > std::mem::size_of::<usize>() {
            return Err(TransportError::InvalidArgument(
                "unsupported DER length encoding".to_string(),
            ));
        }
        if after_len_byte.len() < num_octets {
            return Err(TransportError::InvalidArgument(
                "truncated DER length octets".to_string(),
            ));
        }
        let mut len = 0usize;
        for &b in &after_len_byte[..num_octets] {
            len = (len << 8) | usize::from(b);
        }
        (len, &after_len_byte[num_octets..])
    };

    if value_and_rest.len() < len {
        return Err(TransportError::InvalidArgument(
            "truncated DER element payload".to_string(),
        ));
    }

    Ok((tag, &value_and_rest[..len], &value_and_rest[len..]))
}

#[cfg(test)]
mod tests {
    use super::*;

    const MAILBOX_ID: &str = "0123456789abcdef0123456789abcdef";

    #[test]
    fn enforces_https_and_loopback_only_exception() {
        // Reject non-loopback HTTP even when loopback flag is true.
        let mut cfg = WebDavConfig::new(
            "http://cloud.example.com/remote.php/dav/files/alice",
            MAILBOX_ID,
            WebDavCredentials::None,
        );
        cfg.allow_insecure_loopback_http = true;
        assert!(matches!(
            WebDavTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));

        // Reject loopback HTTP by default.
        let cfg = WebDavConfig::new(
            "http://127.0.0.1:8080/dav",
            MAILBOX_ID,
            WebDavCredentials::None,
        );
        assert!(matches!(
            WebDavTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));

        // Allow loopback HTTP when explicitly enabled.
        let mut cfg = WebDavConfig::new(
            "http://127.0.0.1:8080/dav/",
            MAILBOX_ID,
            WebDavCredentials::None,
        );
        cfg.allow_insecure_loopback_http = true;
        let transport = WebDavTransport::new(cfg).unwrap();
        assert_eq!(
            transport.mailbox_root_url().as_str(),
            format!("http://127.0.0.1:8080/dav/seton-{MAILBOX_ID}")
        );

        // Allow HTTPS for any host.
        let cfg = WebDavConfig::new(
            "https://cloud.example.com/remote.php/dav/files/alice/Notes/",
            MAILBOX_ID,
            WebDavCredentials::Basic {
                username: "alice".into(),
                password: "app-password".into(),
            },
        );
        let transport = WebDavTransport::new(cfg).unwrap();
        assert_eq!(
            transport.mailbox_root_url().as_str(),
            format!(
                "https://cloud.example.com/remote.php/dav/files/alice/Notes/seton-{MAILBOX_ID}"
            )
        );
    }

    #[test]
    fn rejects_embedded_url_credentials_and_redacts_debug() {
        let cfg = WebDavConfig::new(
            "https://alice:secret@cloud.example.com/dav",
            MAILBOX_ID,
            WebDavCredentials::None,
        );
        assert!(matches!(
            WebDavTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));

        let basic = WebDavCredentials::Basic {
            username: "alice".into(),
            password: "super-secret-app-password".into(),
        };
        let dbg_basic = format!("{basic:?}");
        assert!(dbg_basic.contains("alice"));
        assert!(!dbg_basic.contains("super-secret-app-password"));
        assert!(dbg_basic.contains("[REDACTED]"));

        let bearer = WebDavCredentials::Bearer {
            token: "bearer-secret-token".into(),
        };
        let dbg_bearer = format!("{bearer:?}");
        assert!(!dbg_bearer.contains("bearer-secret-token"));
        assert!(dbg_bearer.contains("[REDACTED]"));
    }

    #[test]
    fn parses_propfind_across_nextcloud_apache_and_default_namespaces() {
        // Nextcloud / SabreDAV (`xmlns:d="DAV:"`)
        let nextcloud_xml = r#"<?xml version="1.0"?>
        <d:multistatus xmlns:d="DAV:">
          <d:response>
            <d:href>/remote.php/dav/files/alice/seton-0123456789abcdef0123456789abcdef/logs/</d:href>
            <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
          </d:response>
          <d:response>
            <d:href>/remote.php/dav/files/alice/seton-0123456789abcdef0123456789abcdef/logs/550e8400-e29b-41d4-a716-446655440000/</d:href>
            <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
          </d:response>
        </d:multistatus>"#;

        let entries = parse_propfind_multistatus(
            nextcloud_xml,
            "/remote.php/dav/files/alice/seton-0123456789abcdef0123456789abcdef/logs",
        )
        .unwrap();
        assert_eq!(
            entries,
            vec![PropfindEntry {
                name: "550e8400-e29b-41d4-a716-446655440000".into(),
                is_collection: true,
            }]
        );

        // Default `xmlns="DAV:"` with full URL hrefs (dufs / dav-server / Apache style)
        let default_ns_xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <multistatus xmlns="DAV:">
          <response>
            <href>https://dav.local:8443/dav/seton-0123456789abcdef0123456789abcdef/snapshots/</href>
            <propstat><prop><resourcetype><collection/></resourcetype></prop></propstat>
          </response>
          <response>
            <href>https://dav.local:8443/dav/seton-0123456789abcdef0123456789abcdef/snapshots/00000001-1735689600000-a1b2c3d4.enc</href>
            <propstat><prop><resourcetype/></prop></propstat>
          </response>
        </multistatus>"#;

        let entries = parse_propfind_multistatus(
            default_ns_xml,
            "/dav/seton-0123456789abcdef0123456789abcdef/snapshots",
        )
        .unwrap();
        assert_eq!(
            entries,
            vec![PropfindEntry {
                name: "00000001-1735689600000-a1b2c3d4.enc".into(),
                is_collection: false,
            }]
        );
    }

    #[test]
    fn spki_pin_roundtrip_and_validation() {
        let digest = [0x42u8; 32];
        let b64u = format_spki_pin_b64u(&digest);
        assert_eq!(b64u.len(), 43);
        assert_eq!(parse_spki_pin_b64u(&b64u).unwrap(), digest);
        assert!(parse_spki_pin_b64u("too-short").is_err());
    }
}
