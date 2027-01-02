//! Pluggable mailbox storage transport contract, in-memory backend, and conformance suite.
//! See docs/sync-mailbox-spec.md §3, §6.3, and §7.

pub mod conformance;
pub mod memory;
#[cfg(feature = "sync-net")]
pub mod relay;
#[cfg(feature = "sync-net")]
pub mod tls;
#[cfg(feature = "sync-net")]
pub mod webdav;

use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

pub use memory::{
    FaultController, InMemoryTransport, ListAnomaly, TransportOp, TransportStats,
};
#[cfg(feature = "sync-net")]
pub use relay::{RelayConfig, RelayTransport};
#[cfg(feature = "sync-net")]
pub use tls::{TlsTrustConfig, format_spki_pin_b64u, parse_spki_pin_b64u, spki_sha256_from_der};
#[cfg(feature = "sync-net")]
pub use webdav::{WebDavConfig, WebDavCredentials, WebDavTransport};

pub const FORMAT_PATH: &str = "format.json";
pub const MANIFEST_PATH: &str = "state/manifest.enc";

pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;
pub type TransportResult<T> = Result<T, TransportError>;

#[derive(Debug, thiserror::Error, Clone, PartialEq, Eq)]
pub enum TransportError {
    #[error("mailbox object not found: {0}")]
    NotFound(String),

    #[error("conflict on immutable mailbox object: {0}")]
    Conflict(String),

    #[error("manifest precondition failed (expected {expected:?}, actual {actual:?})")]
    PreconditionFailed {
        expected: Option<String>,
        actual: Option<String>,
    },

    #[error("invalid transport argument: {0}")]
    InvalidArgument(String),

    #[error("transport authentication failed: {0}")]
    Unauthorized(String),

    #[error("transport rate limited")]
    RateLimited { retry_after_ms: Option<u64> },

    #[error("payload too large: {0}")]
    PayloadTooLarge(String),

    #[error("connection dropped: {0}")]
    ConnectionDropped(String),

    #[error("transport timeout: {0}")]
    Timeout(String),

    #[error("transport backend error: {0}")]
    Backend(String),
}

impl TransportError {
    /// Returns `true` for transient errors where retrying the same request is safe.
    pub fn is_retryable(&self) -> bool {
        matches!(
            self,
            Self::RateLimited { .. }
                | Self::ConnectionDropped(_)
                | Self::Timeout(_)
                | Self::Backend(_)
        )
    }
}

/// Encrypted `state/manifest.enc` payload paired with its optional backend ETag.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ManifestObject {
    pub bytes: Vec<u8>,
    pub etag: Option<String>,
}

/// Minimal, vendor-neutral storage backend contract for Seton encrypted mailboxes.
pub trait Transport: Send + Sync {
    /// Read `format.json`.
    fn get_format(&self) -> BoxFuture<'_, TransportResult<Vec<u8>>>;

    /// Initialize `format.json`. Idempotent on identical bytes; returns `Conflict` on mismatch.
    fn put_format<'a>(&'a self, bytes: &'a [u8]) -> BoxFuture<'a, TransportResult<()>>;

    /// Read `state/manifest.enc` and its optional ETag.
    fn get_manifest(&self) -> BoxFuture<'_, TransportResult<ManifestObject>>;

    /// Write `state/manifest.enc` with optional `If-Match` optimistic concurrency check.
    /// Returns the updated ETag when supported by the backend.
    fn put_manifest<'a>(
        &'a self,
        bytes: &'a [u8],
        if_match: Option<&'a str>,
    ) -> BoxFuture<'a, TransportResult<Option<String>>>;

    /// Store an immutable encrypted log item at `logs/<device_id>/<seq:020>.enc`.
    /// Idempotent on identical bytes; returns `Conflict` on mismatched bytes for the same `(device_id, seq)`.
    fn put_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>>;

    /// List `<device_id>` entries present under `logs/`.
    fn list_devices(&self) -> BoxFuture<'_, TransportResult<Vec<String>>>;

    /// Return sorted sequence numbers strictly greater than `after_seq` for `device_id`.
    fn list_log_items<'a>(
        &'a self,
        device_id: &'a str,
        after_seq: u64,
        limit: Option<usize>,
    ) -> BoxFuture<'a, TransportResult<Vec<u64>>>;

    /// Fetch raw encrypted bytes of `logs/<device_id>/<seq:020>.enc`.
    fn get_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
    ) -> BoxFuture<'a, TransportResult<Vec<u8>>>;

    /// Delete trimmed log items for `device_id`. Missing items are ignored idempotently.
    fn delete_log_items<'a>(
        &'a self,
        device_id: &'a str,
        seqs: &'a [u64],
    ) -> BoxFuture<'a, TransportResult<()>>;

    /// Write or replace `acks/<device_id>.enc`.
    fn put_ack<'a>(
        &'a self,
        device_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>>;

    /// Fetch `acks/<device_id>.enc`.
    fn get_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>>;

    /// List `<device_id>` entries present under `acks/`.
    fn list_acks(&self) -> BoxFuture<'_, TransportResult<Vec<String>>>;

    /// Delete `acks/<device_id>.enc`. Missing acks are ignored idempotently.
    fn delete_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<()>>;

    /// Store an immutable encrypted snapshot at `snapshots/<snapshot_id>.enc`.
    /// Idempotent on identical bytes; returns `Conflict` on mismatch.
    fn put_snapshot<'a>(
        &'a self,
        snapshot_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>>;

    /// Fetch `snapshots/<snapshot_id>.enc`.
    fn get_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>>;

    /// List sorted `<snapshot_id>` entries present under `snapshots/`.
    fn list_snapshots(&self) -> BoxFuture<'_, TransportResult<Vec<String>>>;

    /// Delete `snapshots/<snapshot_id>.enc`. Missing snapshots are ignored idempotently.
    fn delete_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<()>>;

    /// Store an immutable content-hashed encrypted blob at `blobs/<blob_id>.enc`.
    /// Idempotent on identical bytes; returns `Conflict` on mismatch.
    fn put_blob<'a>(
        &'a self,
        blob_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>>;

    /// Fetch `blobs/<blob_id>.enc`.
    fn get_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>>;

    /// Check whether `blobs/<blob_id>.enc` exists without downloading its payload.
    fn blob_exists<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<bool>>;

    /// Delete `blobs/<blob_id>.enc`. Missing blobs are ignored idempotently.
    fn delete_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<()>>;
}

impl<T: Transport + ?Sized> Transport for Arc<T> {
    fn get_format(&self) -> BoxFuture<'_, TransportResult<Vec<u8>>> {
        (**self).get_format()
    }

    fn put_format<'a>(&'a self, bytes: &'a [u8]) -> BoxFuture<'a, TransportResult<()>> {
        (**self).put_format(bytes)
    }

    fn get_manifest(&self) -> BoxFuture<'_, TransportResult<ManifestObject>> {
        (**self).get_manifest()
    }

    fn put_manifest<'a>(
        &'a self,
        bytes: &'a [u8],
        if_match: Option<&'a str>,
    ) -> BoxFuture<'a, TransportResult<Option<String>>> {
        (**self).put_manifest(bytes, if_match)
    }

    fn put_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        (**self).put_log_item(device_id, seq, bytes)
    }

    fn list_devices(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        (**self).list_devices()
    }

    fn list_log_items<'a>(
        &'a self,
        device_id: &'a str,
        after_seq: u64,
        limit: Option<usize>,
    ) -> BoxFuture<'a, TransportResult<Vec<u64>>> {
        (**self).list_log_items(device_id, after_seq, limit)
    }

    fn get_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
    ) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        (**self).get_log_item(device_id, seq)
    }

    fn delete_log_items<'a>(
        &'a self,
        device_id: &'a str,
        seqs: &'a [u64],
    ) -> BoxFuture<'a, TransportResult<()>> {
        (**self).delete_log_items(device_id, seqs)
    }

    fn put_ack<'a>(
        &'a self,
        device_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        (**self).put_ack(device_id, bytes)
    }

    fn get_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        (**self).get_ack(device_id)
    }

    fn list_acks(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        (**self).list_acks()
    }

    fn delete_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        (**self).delete_ack(device_id)
    }

    fn put_snapshot<'a>(
        &'a self,
        snapshot_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        (**self).put_snapshot(snapshot_id, bytes)
    }

    fn get_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        (**self).get_snapshot(snapshot_id)
    }

    fn list_snapshots(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        (**self).list_snapshots()
    }

    fn delete_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        (**self).delete_snapshot(snapshot_id)
    }

    fn put_blob<'a>(
        &'a self,
        blob_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        (**self).put_blob(blob_id, bytes)
    }

    fn get_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        (**self).get_blob(blob_id)
    }

    fn blob_exists<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<bool>> {
        (**self).blob_exists(blob_id)
    }

    fn delete_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        (**self).delete_blob(blob_id)
    }
}

/// Logical mailbox path for a device log item (`logs/<device_id>/<seq:020>.enc`).
pub fn log_item_path(device_id: &str, seq: u64) -> String {
    format!("logs/{device_id}/{seq:020}.enc")
}

/// Parse a 20-digit zero-padded `<seq:020>.enc` filename into its sequence number (`>= 1`).
pub fn parse_log_item_filename(name: &str) -> Option<u64> {
    let stem = name.strip_suffix(".enc")?;
    if stem.len() != 20 || !stem.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let seq = stem.parse::<u64>().ok()?;
    (seq >= 1).then_some(seq)
}

/// Logical mailbox path for a device ack marker (`acks/<device_id>.enc`).
pub fn ack_path(device_id: &str) -> String {
    format!("acks/{device_id}.enc")
}

/// Logical mailbox path for a snapshot (`snapshots/<snapshot_id>.enc`).
pub fn snapshot_path(snapshot_id: &str) -> String {
    format!("snapshots/{snapshot_id}.enc")
}

/// Logical mailbox path for a content-hashed blob (`blobs/<blob_id>.enc`).
pub fn blob_path(blob_id: &str) -> String {
    format!("blobs/{blob_id}.enc")
}

/// Validate that `device_id` is a canonical lowercase UUIDv4.
pub fn validate_device_id(device_id: &str) -> TransportResult<()> {
    let bytes = device_id.as_bytes();
    if bytes.len() != 36 {
        return Err(TransportError::InvalidArgument(format!(
            "device_id must be a canonical lowercase UUIDv4: {device_id}"
        )));
    }
    for (idx, &b) in bytes.iter().enumerate() {
        let ok = match idx {
            8 | 13 | 18 | 23 => b == b'-',
            14 => b == b'4',
            19 => matches!(b, b'8' | b'9' | b'a' | b'b'),
            _ => matches!(b, b'0'..=b'9' | b'a'..=b'f'),
        };
        if !ok {
            return Err(TransportError::InvalidArgument(format!(
                "device_id must be a canonical lowercase UUIDv4: {device_id}"
            )));
        }
    }
    Ok(())
}

/// Validate that a log sequence number is `>= 1` (`0` is reserved for ack cursors).
pub fn validate_seq(seq: u64) -> TransportResult<()> {
    if seq == 0 {
        return Err(TransportError::InvalidArgument(
            "log sequence number must be >= 1".to_string(),
        ));
    }
    Ok(())
}

/// Validate that `snapshot_id` is non-empty and contains only ASCII alphanumeric characters and `-`.
pub fn validate_snapshot_id(snapshot_id: &str) -> TransportResult<()> {
    if snapshot_id.is_empty()
        || !snapshot_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return Err(TransportError::InvalidArgument(format!(
            "invalid snapshot_id: {snapshot_id}"
        )));
    }
    Ok(())
}

/// Validate that `blob_id` is 64 lowercase hex characters.
pub fn validate_blob_id(blob_id: &str) -> TransportResult<()> {
    if blob_id.len() != 64
        || !blob_id
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
    {
        return Err(TransportError::InvalidArgument(format!(
            "blob_id must be 64 lowercase hex chars: {blob_id}"
        )));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::num::{NonZeroU32, NonZeroU64};
    use std::time::{Duration, Instant};

    use sha2::{Digest, Sha256};

    use super::*;
    use crate::sync_crypto::{Object, RootSecret};

    const DEVICE_A: &str = "550e8400-e29b-41d4-a716-446655440000";
    const DEVICE_B: &str = "7c9e6679-7425-40de-944b-e07fc1f90ae7";

    #[tokio::test]
    async fn in_memory_passes_full_conformance_suite() {
        conformance::run_transport_conformance_suite(|| async { InMemoryTransport::new() }).await;
    }

    #[tokio::test]
    async fn transport_trait_is_object_safe() {
        let transport: Arc<dyn Transport> = Arc::new(InMemoryTransport::new());
        transport.put_log_item(DEVICE_A, 1, b"dyn-ok").await.unwrap();
        assert_eq!(
            transport.get_log_item(DEVICE_A, 1).await.unwrap(),
            b"dyn-ok"
        );
    }

    #[test]
    fn path_helpers_and_validation_match_spec() {
        assert_eq!(
            log_item_path(DEVICE_A, 1),
            format!("logs/{DEVICE_A}/00000000000000000001.enc")
        );
        assert_eq!(parse_log_item_filename("00000000000000000042.enc"), Some(42));
        assert_eq!(parse_log_item_filename("00000000000000000000.enc"), None);
        assert_eq!(parse_log_item_filename("42.enc"), None);
        assert_eq!(parse_log_item_filename("00000000000000000042.txt"), None);

        assert_eq!(ack_path(DEVICE_A), format!("acks/{DEVICE_A}.enc"));
        assert_eq!(
            snapshot_path("00000001-1735689600000-a1b2c3d4"),
            "snapshots/00000001-1735689600000-a1b2c3d4.enc"
        );
        let blob = "a".repeat(64);
        assert_eq!(blob_path(&blob), format!("blobs/{blob}.enc"));

        assert!(validate_device_id(DEVICE_A).is_ok());
        assert!(validate_device_id("not-a-uuid").is_err());
        assert!(validate_device_id("550E8400-E29B-41D4-A716-446655440000").is_err());
        assert!(validate_device_id("../escape").is_err());

        assert!(validate_seq(1).is_ok());
        assert!(validate_seq(0).is_err());

        assert!(validate_snapshot_id("00000001-1735689600000-a1b2c3d4").is_ok());
        assert!(validate_snapshot_id("").is_err());
        assert!(validate_snapshot_id("../bad").is_err());

        assert!(validate_blob_id(&blob).is_ok());
        assert!(validate_blob_id("short").is_err());
        assert!(validate_blob_id(&"A".repeat(64)).is_err());
    }

    #[tokio::test]
    async fn fault_injection_reads_writes_drop_and_targeted_ops() {
        let transport = InMemoryTransport::new();
        let faults = transport.faults();

        // Fail next 2 writes, then succeed on retry.
        faults.fail_next_writes(2, TransportError::Timeout("slow".into()));
        assert!(matches!(
            transport.put_log_item(DEVICE_A, 1, b"v1").await,
            Err(TransportError::Timeout(_))
        ));
        assert!(matches!(
            transport.put_log_item(DEVICE_A, 1, b"v1").await,
            Err(TransportError::Timeout(_))
        ));
        transport.put_log_item(DEVICE_A, 1, b"v1").await.unwrap();

        // Fail next read once, then succeed.
        faults.fail_next_reads(1, TransportError::Backend("transient".into()));
        let err = transport.get_log_item(DEVICE_A, 1).await.unwrap_err();
        assert!(err.is_retryable());
        assert_eq!(transport.get_log_item(DEVICE_A, 1).await.unwrap(), b"v1");

        // Targeted op fault: fail PutAck without affecting PutLogItem.
        faults.fail_next_op(
            TransportOp::PutAck,
            1,
            TransportError::RateLimited {
                retry_after_ms: Some(100),
            },
        );
        transport.put_log_item(DEVICE_A, 2, b"v2").await.unwrap();
        assert!(matches!(
            transport.put_ack(DEVICE_A, b"ack").await,
            Err(TransportError::RateLimited {
                retry_after_ms: Some(100)
            })
        ));
        transport.put_ack(DEVICE_A, b"ack").await.unwrap();

        // Persistent connection drop blocks reads and writes until cleared.
        faults.drop_connection(true);
        assert!(matches!(
            transport.get_log_item(DEVICE_A, 1).await,
            Err(TransportError::ConnectionDropped(_))
        ));
        assert!(matches!(
            transport.put_log_item(DEVICE_A, 3, b"v3").await,
            Err(TransportError::ConnectionDropped(_))
        ));
        faults.drop_connection(false);
        transport.put_log_item(DEVICE_A, 3, b"v3").await.unwrap();

        let stats = transport.stats();
        assert!(stats.writes >= 5);
        assert!(stats.reads >= 3);
        assert_eq!(stats.errors, 6);
    }

    #[tokio::test]
    async fn fault_injection_latency_and_list_anomalies() {
        let transport = InMemoryTransport::new();
        let faults = transport.faults();

        for seq in 1..=3_u64 {
            transport
                .put_log_item(DEVICE_A, seq, format!("item-{seq}").as_bytes())
                .await
                .unwrap();
        }
        transport.put_log_item(DEVICE_B, 1, b"b-1").await.unwrap();

        faults.set_list_anomaly(ListAnomaly::Reverse);
        assert_eq!(
            transport.list_log_items(DEVICE_A, 0, None).await.unwrap(),
            vec![3, 2, 1]
        );
        assert_eq!(
            transport.list_devices().await.unwrap(),
            vec![DEVICE_B.to_string(), DEVICE_A.to_string()]
        );

        faults.set_list_anomaly(ListAnomaly::Duplicate);
        assert_eq!(
            transport.list_log_items(DEVICE_A, 0, None).await.unwrap(),
            vec![1, 1, 2, 2, 3, 3]
        );

        faults.reset();
        assert_eq!(
            transport.list_log_items(DEVICE_A, 0, None).await.unwrap(),
            vec![1, 2, 3]
        );

        faults.set_latency(Some(Duration::from_millis(15)));
        let start = Instant::now();
        transport.get_log_item(DEVICE_A, 1).await.unwrap();
        assert!(start.elapsed() >= Duration::from_millis(10));
    }

    #[tokio::test]
    async fn encrypted_mailbox_objects_roundtrip_over_transport() {
        let transport = InMemoryTransport::new();
        let mailbox = [0x11_u8; 16];
        let epoch = NonZeroU32::new(1).unwrap();
        let keys = RootSecret::from_bytes([0x22_u8; 32]).derive(mailbox, epoch);
        let device_uuid = uuid::Uuid::parse_str(DEVICE_A).unwrap();
        let device_bytes = *device_uuid.as_bytes();

        // Log item
        let log_obj = Object::LogItem {
            device: device_bytes,
            seq: NonZeroU64::new(1).unwrap(),
        };
        let log_ct = keys.encrypt(log_obj, br#"{"ops":[]}"#).unwrap();
        transport.put_log_item(DEVICE_A, 1, &log_ct).await.unwrap();
        let fetched_log = transport.get_log_item(DEVICE_A, 1).await.unwrap();
        assert_eq!(
            keys.decrypt(log_obj, &fetched_log, epoch).unwrap(),
            br#"{"ops":[]}"#
        );

        // Blob
        let raw_image = b"fake-png-bytes";
        let plaintext_sha256: [u8; 32] = Sha256::digest(raw_image).into();
        let blob_id = hex::encode(keys.blob_id(&plaintext_sha256));
        let blob_obj = Object::Blob { plaintext_sha256 };
        let blob_ct = keys.encrypt(blob_obj, raw_image).unwrap();
        transport.put_blob(&blob_id, &blob_ct).await.unwrap();
        assert!(transport.blob_exists(&blob_id).await.unwrap());
        let fetched_blob = transport.get_blob(&blob_id).await.unwrap();
        assert_eq!(
            keys.decrypt(blob_obj, &fetched_blob, epoch).unwrap(),
            raw_image
        );

        // Manifest
        let manifest_ct = keys.encrypt(Object::Manifest, br#"{"manifest_seq":1}"#).unwrap();
        let etag = transport.put_manifest(&manifest_ct, None).await.unwrap();
        assert!(etag.is_some());
        let fetched_manifest = transport.get_manifest().await.unwrap();
        assert_eq!(
            keys.decrypt(Object::Manifest, &fetched_manifest.bytes, epoch)
                .unwrap(),
            br#"{"manifest_seq":1}"#
        );
    }
}
