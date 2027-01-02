//! Seton Relay HTTP client backend implementing [`Transport`].
//!
//! Conforms to `docs/sync-mailbox-spec.md` §3, §5.3, §6.1, §6.2, §6.3, §7, and §8.3:
//! - Authenticates using `Authorization: Bearer <hex(access_key)>` derived via HKDF
//!   (never transmitting `root_secret` or `enc_key`).
//! - Uses `reqwest` with `rustls` (TLS 1.2+, TLS 1.3 preferred) and shares HTTPS enforcement
//!   plus private home-server CA / SPKI-pin trust with [`super::webdav::WebDavTransport`].
//! - Supports `ETag` / `If-Match` optimistic concurrency on `state/manifest.enc` and
//!   `409 Conflict` detection on mismatched overwrites of immutable objects.

use std::fmt;
use std::time::Duration;

use reqwest::header::{CONTENT_TYPE, IF_MATCH};
use reqwest::{Client, Method, RequestBuilder, StatusCode};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use url::Url;
use zeroize::Zeroizing;

use super::tls::{
    DEFAULT_HTTP_TIMEOUT, TlsTrustConfig, build_http_client, extract_etag, map_reqwest_error,
    map_status_error, validate_mailbox_id, validate_server_base_url,
};
use super::{
    BoxFuture, FORMAT_PATH, MANIFEST_PATH, ManifestObject, Transport, TransportError,
    TransportResult, ack_path, blob_path, log_item_path, snapshot_path, validate_blob_id,
    validate_device_id, validate_seq, validate_snapshot_id,
};

/// Configuration for constructing a [`RelayTransport`].
#[derive(Clone)]
pub struct RelayConfig {
    /// User-configured Seton Relay base URL (must be `https://` unless loopback testing).
    pub base_url: String,
    /// 32 lowercase hex character mailbox identifier.
    /// Mailbox objects live under `<base_url>/v1/mailboxes/<mailbox_id>/`.
    pub mailbox_id: String,
    /// 32-byte HKDF-derived `access_key` (`MailboxKeys::access_key()`), zeroized on drop.
    access_key: Zeroizing<[u8; 32]>,
    /// Private home-server TLS certificate trust settings.
    pub tls: TlsTrustConfig,
    /// Per-request HTTP timeout (defaults to 30 seconds).
    pub timeout: Duration,
    /// Permit plain `http://` ONLY when the host is a loopback address
    /// (`localhost`, `127.0.0.1`, `[::1]`). Non-loopback `http://` is ALWAYS rejected.
    pub allow_insecure_loopback_http: bool,
}

impl fmt::Debug for RelayConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayConfig")
            .field("base_url", &self.base_url)
            .field("mailbox_id", &self.mailbox_id)
            .field("access_key", &"[REDACTED]")
            .field("tls", &self.tls)
            .field("timeout", &self.timeout)
            .field(
                "allow_insecure_loopback_http",
                &self.allow_insecure_loopback_http,
            )
            .finish()
    }
}

impl RelayConfig {
    /// Create a new HTTPS-enforced Seton Relay configuration with default timeout and WebPKI TLS trust.
    pub fn new(
        base_url: impl Into<String>,
        mailbox_id: impl Into<String>,
        access_key: [u8; 32],
    ) -> Self {
        Self {
            base_url: base_url.into(),
            mailbox_id: mailbox_id.into(),
            access_key: Zeroizing::new(access_key),
            tls: TlsTrustConfig::default(),
            timeout: DEFAULT_HTTP_TIMEOUT,
            allow_insecure_loopback_http: false,
        }
    }
}

/// HTTP client backend for `seton-relay`.
pub struct RelayTransport {
    client: Client,
    /// Resolved mailbox root URL without a trailing slash: `<base_url>/v1/mailboxes/<mailbox_id>`.
    mailbox_root: Url,
    /// 64 lowercase hex characters of the HKDF-derived `access_key`, zeroized on drop.
    bearer_token: Zeroizing<String>,
}

impl fmt::Debug for RelayTransport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RelayTransport")
            .field("mailbox_root", &self.mailbox_root.as_str())
            .field("bearer_token", &"[REDACTED]")
            .finish()
    }
}

#[derive(Deserialize)]
struct DevicesResponse {
    devices: Vec<String>,
}

#[derive(Deserialize)]
struct LogItemsResponse {
    seqs: Vec<u64>,
}

#[derive(Deserialize)]
struct SnapshotsResponse {
    snapshots: Vec<String>,
}

#[derive(Serialize)]
struct RotateAccessKeyRequest<'a> {
    new_access_key_sha256: &'a str,
}

impl RelayTransport {
    /// Construct a validated [`RelayTransport`] enforcing HTTPS and TLS trust rules.
    pub fn new(config: RelayConfig) -> TransportResult<Self> {
        validate_mailbox_id(&config.mailbox_id)?;

        let mut base = validate_server_base_url(
            &config.base_url,
            config.allow_insecure_loopback_http,
            "Relay",
        )?;

        let trimmed_path = base.path().trim_end_matches('/');
        let root_path = format!("{trimmed_path}/v1/mailboxes/{}", config.mailbox_id);
        base.set_path(&root_path);
        base.set_query(None);
        base.set_fragment(None);

        let client = build_http_client(&config.tls, config.timeout, "Relay")?;
        let bearer_token = encode_hex_32(&config.access_key);

        Ok(Self {
            client,
            mailbox_root: base,
            bearer_token,
        })
    }

    /// Returns the resolved mailbox root URL (`<base_url>/v1/mailboxes/<mailbox_id>`).
    pub fn mailbox_root_url(&self) -> &Url {
        &self.mailbox_root
    }

    /// Atomically rotate the relay's stored `SHA-256(access_key)` for this mailbox (spec §8.3).
    ///
    /// Authenticates with the current `access_key` and sends only `SHA-256(new_access_key)`.
    pub async fn rotate_access_key(&self, new_access_key: &[u8; 32]) -> TransportResult<()> {
        let digest: [u8; 32] = Sha256::digest(new_access_key).into();
        let hash_hex = encode_hex_32(&digest);
        let url = self.object_url("rotate-access-key");
        let payload = serde_json::to_vec(&RotateAccessKeyRequest {
            new_access_key_sha256: hash_hex.as_str(),
        })
        .map_err(|err| TransportError::Backend(format!("failed to serialize rotate request: {err}")))?;
        let resp = self
            .request(Method::POST, url)
            .header(CONTENT_TYPE, "application/json")
            .body(payload)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        match resp.status() {
            StatusCode::OK | StatusCode::NO_CONTENT => Ok(()),
            status => Err(map_status_error(
                status,
                &resp,
                "POST rotate-access-key".to_string(),
            )),
        }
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

    fn request(&self, method: Method, url: Url) -> RequestBuilder {
        self.client
            .request(method, url)
            .bearer_auth(self.bearer_token.as_str())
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

    async fn put_object(
        &self,
        rel_path: &str,
        content_type: &str,
        bytes: &[u8],
        if_match: Option<&str>,
    ) -> TransportResult<Option<String>> {
        let url = self.object_url(rel_path);
        let mut req = self
            .request(Method::PUT, url)
            .header(CONTENT_TYPE, content_type)
            .body(bytes.to_vec());

        if let Some(etag) = if_match {
            req = req.header(IF_MATCH, etag);
        }

        let resp = req.send().await.map_err(map_reqwest_error)?;
        match resp.status() {
            StatusCode::OK | StatusCode::CREATED | StatusCode::NO_CONTENT => {
                Ok(extract_etag(&resp))
            }
            StatusCode::PRECONDITION_FAILED => Err(TransportError::PreconditionFailed {
                expected: if_match.map(str::to_string),
                actual: None,
            }),
            status => Err(map_status_error(status, &resp, format!("PUT {rel_path}"))),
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
}

impl Transport for RelayTransport {
    fn get_format(&self) -> BoxFuture<'_, TransportResult<Vec<u8>>> {
        Box::pin(async move { Ok(self.get_bytes(FORMAT_PATH).await?.0) })
    }

    fn put_format<'a>(&'a self, bytes: &'a [u8]) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            let _ = self
                .put_object(FORMAT_PATH, "application/json", bytes, None)
                .await?;
            Ok(())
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
            self.put_object(MANIFEST_PATH, "application/octet-stream", bytes, if_match)
                .await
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
            let path = log_item_path(device_id, seq);
            let _ = self
                .put_object(&path, "application/octet-stream", bytes, None)
                .await?;
            Ok(())
        })
    }

    fn list_devices(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            let url = self.object_url("logs");
            let resp = self
                .request(Method::GET, url)
                .send()
                .await
                .map_err(map_reqwest_error)?;

            match resp.status() {
                StatusCode::OK => {
                    let body = resp.bytes().await.map_err(map_reqwest_error)?;
                    let parsed: DevicesResponse = serde_json::from_slice(&body).map_err(|err| {
                        TransportError::Backend(format!("failed to parse devices response: {err}"))
                    })?;
                    let mut devices: Vec<String> = parsed
                        .devices
                        .into_iter()
                        .filter(|id| validate_device_id(id).is_ok())
                        .collect();
                    devices.sort();
                    devices.dedup();
                    Ok(devices)
                }
                StatusCode::NOT_FOUND => Ok(Vec::new()),
                status => Err(map_status_error(status, &resp, "GET logs".to_string())),
            }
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

            let mut url = self.object_url(&format!("logs/{device_id}"));
            {
                let mut pairs = url.query_pairs_mut();
                pairs.append_pair("after_seq", &after_seq.to_string());
                if let Some(lim) = limit {
                    pairs.append_pair("limit", &lim.to_string());
                }
            }

            let resp = self
                .request(Method::GET, url)
                .send()
                .await
                .map_err(map_reqwest_error)?;

            match resp.status() {
                StatusCode::OK => {
                    let body = resp.bytes().await.map_err(map_reqwest_error)?;
                    let parsed: LogItemsResponse = serde_json::from_slice(&body).map_err(|err| {
                        TransportError::Backend(format!("failed to parse log items response: {err}"))
                    })?;
                    let mut seqs: Vec<u64> = parsed
                        .seqs
                        .into_iter()
                        .filter(|&seq| seq > after_seq)
                        .collect();
                    seqs.sort_unstable();
                    seqs.dedup();
                    if let Some(lim) = limit {
                        seqs.truncate(lim);
                    }
                    Ok(seqs)
                }
                StatusCode::NOT_FOUND => Ok(Vec::new()),
                status => Err(map_status_error(
                    status,
                    &resp,
                    format!("GET logs/{device_id}"),
                )),
            }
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
            let _ = self
                .put_object(&path, "application/octet-stream", bytes, None)
                .await?;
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
            let url = self.object_url("acks");
            let resp = self
                .request(Method::GET, url)
                .send()
                .await
                .map_err(map_reqwest_error)?;

            match resp.status() {
                StatusCode::OK => {
                    let body = resp.bytes().await.map_err(map_reqwest_error)?;
                    let parsed: DevicesResponse = serde_json::from_slice(&body).map_err(|err| {
                        TransportError::Backend(format!("failed to parse devices response: {err}"))
                    })?;
                    let mut devices: Vec<String> = parsed
                        .devices
                        .into_iter()
                        .filter(|id| validate_device_id(id).is_ok())
                        .collect();
                    devices.sort();
                    devices.dedup();
                    Ok(devices)
                }
                StatusCode::NOT_FOUND => Ok(Vec::new()),
                status => Err(map_status_error(status, &resp, "GET acks".to_string())),
            }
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
            let _ = self
                .put_object(&path, "application/octet-stream", bytes, None)
                .await?;
            Ok(())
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
            let url = self.object_url("snapshots");
            let resp = self
                .request(Method::GET, url)
                .send()
                .await
                .map_err(map_reqwest_error)?;

            match resp.status() {
                StatusCode::OK => {
                    let body = resp.bytes().await.map_err(map_reqwest_error)?;
                    let parsed: SnapshotsResponse =
                        serde_json::from_slice(&body).map_err(|err| {
                            TransportError::Backend(format!(
                                "failed to parse snapshots response: {err}"
                            ))
                        })?;
                    let mut snaps: Vec<String> = parsed
                        .snapshots
                        .into_iter()
                        .filter(|id| validate_snapshot_id(id).is_ok())
                        .collect();
                    snaps.sort();
                    snaps.dedup();
                    Ok(snaps)
                }
                StatusCode::NOT_FOUND => Ok(Vec::new()),
                status => Err(map_status_error(
                    status,
                    &resp,
                    "GET snapshots".to_string(),
                )),
            }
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
            let _ = self
                .put_object(&path, "application/octet-stream", bytes, None)
                .await?;
            Ok(())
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

fn encode_hex_32(bytes: &[u8; 32]) -> Zeroizing<String> {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(64);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    Zeroizing::new(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    const MAILBOX_ID: &str = "0123456789abcdef0123456789abcdef";
    const ACCESS_KEY: [u8; 32] = [0xab; 32];

    #[test]
    fn enforces_https_loopback_and_redacts_access_key() {
        // Reject non-loopback HTTP even when loopback flag is true.
        let mut cfg = RelayConfig::new("http://relay.example.com", MAILBOX_ID, ACCESS_KEY);
        cfg.allow_insecure_loopback_http = true;
        assert!(matches!(
            RelayTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));

        // Reject loopback HTTP by default.
        let cfg = RelayConfig::new("http://127.0.0.1:8080", MAILBOX_ID, ACCESS_KEY);
        assert!(matches!(
            RelayTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));

        // Allow loopback HTTP when explicitly enabled.
        let mut cfg = RelayConfig::new("http://127.0.0.1:8080/", MAILBOX_ID, ACCESS_KEY);
        cfg.allow_insecure_loopback_http = true;
        let dbg_cfg = format!("{cfg:?}");
        assert!(dbg_cfg.contains("[REDACTED]"));
        assert!(!dbg_cfg.contains("abababab"));

        let transport = RelayTransport::new(cfg).unwrap();
        assert_eq!(
            transport.mailbox_root_url().as_str(),
            format!("http://127.0.0.1:8080/v1/mailboxes/{MAILBOX_ID}")
        );
        let dbg_transport = format!("{transport:?}");
        assert!(dbg_transport.contains("[REDACTED]"));
        assert!(!dbg_transport.contains("abababab"));

        // Allow HTTPS with optional path prefix.
        let cfg = RelayConfig::new("https://relay.example.com/seton/", MAILBOX_ID, ACCESS_KEY);
        let transport = RelayTransport::new(cfg).unwrap();
        assert_eq!(
            transport.mailbox_root_url().as_str(),
            format!("https://relay.example.com/seton/v1/mailboxes/{MAILBOX_ID}")
        );
    }

    #[test]
    fn rejects_embedded_credentials_and_invalid_mailbox_id() {
        let cfg = RelayConfig::new("https://user:pass@relay.example.com", MAILBOX_ID, ACCESS_KEY);
        assert!(matches!(
            RelayTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));

        let cfg = RelayConfig::new("https://relay.example.com", "not-a-mailbox", ACCESS_KEY);
        assert!(matches!(
            RelayTransport::new(cfg),
            Err(TransportError::InvalidArgument(_))
        ));
    }
}
