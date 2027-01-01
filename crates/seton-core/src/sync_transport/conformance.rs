//! Reusable backend conformance test suite for any [`Transport`] implementation.
//!
//! Call [`run_transport_conformance_suite`] (or individual `test_*` functions) from any
//! backend crate's test suite (`InMemoryTransport`, `seton-relay`, WebDAV, etc.).

use std::future::Future;
use std::sync::Arc;

use super::{Transport, TransportError};

const DEVICE_A: &str = "550e8400-e29b-41d4-a716-446655440000";
const DEVICE_B: &str = "7c9e6679-7425-40de-944b-e07fc1f90ae7";
const DEVICE_C: &str = "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d";
const DEVICE_D: &str = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed";

const BLOB_A: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const BLOB_B: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

const SNAPSHOT_1: &str = "00000001-1735689600000-a1b2c3d4";
const SNAPSHOT_2: &str = "00000001-1735776000000-b2c3d4e5";

/// Configuration knobs for backends with weaker optional capabilities (e.g., WebDAV servers
/// that omit `ETag` / `If-Match` support per docs/sync-mailbox-spec.md §7).
#[derive(Debug, Clone, Copy)]
pub struct ConformanceOptions {
    /// Require `get_manifest` / `put_manifest` to return ETags and enforce `If-Match`.
    pub strict_manifest_etag: bool,
    /// Require conflicting overwrites of immutable objects to return `TransportError::Conflict`.
    pub strict_immutable_conflict: bool,
}

impl Default for ConformanceOptions {
    fn default() -> Self {
        Self {
            strict_manifest_etag: true,
            strict_immutable_conflict: true,
        }
    }
}

/// Run the complete mailbox transport conformance suite with default strict options.
///
/// `make_transport` MUST return a fresh, empty mailbox instance on each call.
pub async fn run_transport_conformance_suite<F, Fut, T>(make_transport: F)
where
    F: FnMut() -> Fut,
    Fut: Future<Output = T>,
    T: Transport + 'static,
{
    run_transport_conformance_suite_with_options(make_transport, ConformanceOptions::default())
        .await;
}

/// Run the complete mailbox transport conformance suite with custom [`ConformanceOptions`].
pub async fn run_transport_conformance_suite_with_options<F, Fut, T>(
    mut make_transport: F,
    options: ConformanceOptions,
) where
    F: FnMut() -> Fut,
    Fut: Future<Output = T>,
    T: Transport + 'static,
{
    test_missing_items_not_found(&make_transport().await).await;
    test_format_lifecycle(&make_transport().await, options).await;
    test_manifest_optimistic_concurrency(&make_transport().await, options).await;
    test_log_idempotent_and_conflict(&make_transport().await, options).await;
    test_cursor_pagination_and_out_of_order(&make_transport().await).await;
    test_concurrent_multi_device_writers(Arc::new(make_transport().await)).await;
    test_acks_lifecycle(&make_transport().await).await;
    test_snapshots_lifecycle(&make_transport().await, options).await;
    test_blobs_lifecycle(&make_transport().await, options).await;
    test_safe_log_trimming_and_deletion(&make_transport().await).await;
}

/// Verify missing objects return `TransportError::NotFound` and empty listings succeed.
pub async fn test_missing_items_not_found<T: Transport + ?Sized>(transport: &T) {
    assert!(matches!(
        transport.get_format().await,
        Err(TransportError::NotFound(_))
    ));
    assert!(matches!(
        transport.get_manifest().await,
        Err(TransportError::NotFound(_))
    ));
    assert!(matches!(
        transport.get_log_item(DEVICE_A, 1).await,
        Err(TransportError::NotFound(_))
    ));
    assert!(matches!(
        transport.get_ack(DEVICE_A).await,
        Err(TransportError::NotFound(_))
    ));
    assert!(matches!(
        transport.get_snapshot(SNAPSHOT_1).await,
        Err(TransportError::NotFound(_))
    ));
    assert!(matches!(
        transport.get_blob(BLOB_A).await,
        Err(TransportError::NotFound(_))
    ));
    assert!(!transport.blob_exists(BLOB_A).await.unwrap());
    assert!(transport.list_devices().await.unwrap().is_empty());
    assert!(
        transport
            .list_log_items(DEVICE_A, 0, None)
            .await
            .unwrap()
            .is_empty()
    );
    assert!(transport.list_acks().await.unwrap().is_empty());
    assert!(transport.list_snapshots().await.unwrap().is_empty());
}

/// Verify `format.json` initialization, idempotent retry, and conflicting overwrite rejection.
pub async fn test_format_lifecycle<T: Transport + ?Sized>(
    transport: &T,
    options: ConformanceOptions,
) {
    let format_v1 = br#"{"layout_version":1,"min_reader_version":1,"mailbox_id":"0123456789abcdef0123456789abcdef"}"#;
    transport.put_format(format_v1).await.unwrap();
    assert_eq!(transport.get_format().await.unwrap(), format_v1);

    // Idempotent retry with identical bytes succeeds.
    transport.put_format(format_v1).await.unwrap();

    if options.strict_immutable_conflict {
        let different = br#"{"layout_version":1,"min_reader_version":1,"mailbox_id":"fedcba9876543210fedcba9876543210"}"#;
        assert!(matches!(
            transport.put_format(different).await,
            Err(TransportError::Conflict(_))
        ));
        assert_eq!(transport.get_format().await.unwrap(), format_v1);
    }
}

/// Verify `state/manifest.enc` reads, writes, and `If-Match` optimistic concurrency.
pub async fn test_manifest_optimistic_concurrency<T: Transport + ?Sized>(
    transport: &T,
    options: ConformanceOptions,
) {
    if options.strict_manifest_etag {
        // Conditional write against a missing manifest must fail precondition.
        assert!(matches!(
            transport
                .put_manifest(b"manifest-0", Some("\"nonexistent\""))
                .await,
            Err(TransportError::PreconditionFailed { .. })
        ));
    }

    let etag1 = transport.put_manifest(b"manifest-v1", None).await.unwrap();
    let obj1 = transport.get_manifest().await.unwrap();
    assert_eq!(obj1.bytes, b"manifest-v1");

    if options.strict_manifest_etag {
        let etag1 = etag1.expect("strict backend must return manifest ETag");
        assert_eq!(obj1.etag.as_deref(), Some(etag1.as_str()));

        // Matching If-Match updates manifest and advances ETag.
        let etag2 = transport
            .put_manifest(b"manifest-v2", Some(&etag1))
            .await
            .unwrap()
            .expect("updated manifest must return ETag");
        assert_ne!(etag1, etag2);

        let obj2 = transport.get_manifest().await.unwrap();
        assert_eq!(obj2.bytes, b"manifest-v2");
        assert_eq!(obj2.etag.as_deref(), Some(etag2.as_str()));

        // Stale ETag must be rejected without mutating manifest.
        assert!(matches!(
            transport
                .put_manifest(b"manifest-stale", Some(&etag1))
                .await,
            Err(TransportError::PreconditionFailed { .. })
        ));
        assert_eq!(transport.get_manifest().await.unwrap().bytes, b"manifest-v2");
    }

    // Unconditional overwrite still succeeds.
    transport.put_manifest(b"manifest-v3", None).await.unwrap();
    assert_eq!(transport.get_manifest().await.unwrap().bytes, b"manifest-v3");
}

/// Verify immutable device log item put/get, idempotent retry, conflict rejection, and seq validation.
pub async fn test_log_idempotent_and_conflict<T: Transport + ?Sized>(
    transport: &T,
    options: ConformanceOptions,
) {
    assert!(matches!(
        transport.put_log_item(DEVICE_A, 0, b"invalid").await,
        Err(TransportError::InvalidArgument(_))
    ));
    assert!(matches!(
        transport.get_log_item(DEVICE_A, 0).await,
        Err(TransportError::InvalidArgument(_))
    ));

    let payload = b"encrypted-log-item-1";
    transport.put_log_item(DEVICE_A, 1, payload).await.unwrap();
    assert_eq!(transport.get_log_item(DEVICE_A, 1).await.unwrap(), payload);

    // Idempotent retry with identical ciphertext succeeds.
    transport.put_log_item(DEVICE_A, 1, payload).await.unwrap();
    assert_eq!(transport.get_log_item(DEVICE_A, 1).await.unwrap(), payload);

    // Conflicting write for the same (device_id, seq) with different ciphertext must be rejected.
    if options.strict_immutable_conflict {
        assert!(matches!(
            transport
                .put_log_item(DEVICE_A, 1, b"different-ciphertext")
                .await,
            Err(TransportError::Conflict(_))
        ));
        assert_eq!(transport.get_log_item(DEVICE_A, 1).await.unwrap(), payload);
    }
}

/// Verify out-of-order writes, sorted sequence listing, cursor pagination, and limits.
pub async fn test_cursor_pagination_and_out_of_order<T: Transport + ?Sized>(transport: &T) {
    // Write sequence numbers out of order with gaps.
    for seq in [5_u64, 1, 10, 3, 2, 7] {
        let payload = format!("item-{seq}");
        transport
            .put_log_item(DEVICE_A, seq, payload.as_bytes())
            .await
            .unwrap();
    }

    assert_eq!(
        transport.list_log_items(DEVICE_A, 0, None).await.unwrap(),
        vec![1, 2, 3, 5, 7, 10]
    );
    assert_eq!(
        transport.list_log_items(DEVICE_A, 3, None).await.unwrap(),
        vec![5, 7, 10]
    );
    assert_eq!(
        transport.list_log_items(DEVICE_A, 10, None).await.unwrap(),
        Vec::<u64>::new()
    );
    assert_eq!(
        transport.list_log_items(DEVICE_A, 0, Some(0)).await.unwrap(),
        Vec::<u64>::new()
    );

    // Paginate through all items with limit = 2.
    let mut cursor = 0_u64;
    let mut collected = Vec::new();
    loop {
        let page = transport
            .list_log_items(DEVICE_A, cursor, Some(2))
            .await
            .unwrap();
        if page.is_empty() {
            break;
        }
        assert!(page.len() <= 2);
        cursor = *page.last().unwrap();
        collected.extend(page);
    }
    assert_eq!(collected, vec![1, 2, 3, 5, 7, 10]);

    // Verify out-of-order reads return exact payloads and gaps return NotFound.
    assert_eq!(
        transport.get_log_item(DEVICE_A, 7).await.unwrap(),
        b"item-7"
    );
    assert_eq!(
        transport.get_log_item(DEVICE_A, 2).await.unwrap(),
        b"item-2"
    );
    assert!(matches!(
        transport.get_log_item(DEVICE_A, 4).await,
        Err(TransportError::NotFound(_))
    ));
}

/// Verify concurrent multi-device writers do not corrupt or lose log items or acks.
pub async fn test_concurrent_multi_device_writers<T: Transport + 'static>(transport: Arc<T>) {
    let devices = [DEVICE_A, DEVICE_B, DEVICE_C, DEVICE_D];
    let items_per_device = 16_u64;

    let mut handles = Vec::new();
    for device in devices {
        let transport = Arc::clone(&transport);
        handles.push(tokio::spawn(async move {
            for seq in 1..=items_per_device {
                let payload = format!("{device}:{seq}");
                transport
                    .put_log_item(device, seq, payload.as_bytes())
                    .await
                    .unwrap();
            }
            let ack = format!("ack:{device}:{items_per_device}");
            transport.put_ack(device, ack.as_bytes()).await.unwrap();
        }));
    }

    for handle in handles {
        handle.await.unwrap();
    }

    let mut listed_devices = transport.list_devices().await.unwrap();
    listed_devices.sort();
    let mut expected_devices: Vec<String> = devices.iter().map(|s| (*s).to_string()).collect();
    expected_devices.sort();
    assert_eq!(listed_devices, expected_devices);

    for device in devices {
        let seqs = transport.list_log_items(device, 0, None).await.unwrap();
        assert_eq!(seqs, (1..=items_per_device).collect::<Vec<_>>());
        for seq in 1..=items_per_device {
            let expected = format!("{device}:{seq}");
            assert_eq!(
                transport.get_log_item(device, seq).await.unwrap(),
                expected.as_bytes()
            );
        }
        let expected_ack = format!("ack:{device}:{items_per_device}");
        assert_eq!(
            transport.get_ack(device).await.unwrap(),
            expected_ack.as_bytes()
        );
    }
}

/// Verify per-device ack put, overwrite, get, list, and idempotent delete.
pub async fn test_acks_lifecycle<T: Transport + ?Sized>(transport: &T) {
    transport.put_ack(DEVICE_A, b"ack-a-v1").await.unwrap();
    assert_eq!(transport.get_ack(DEVICE_A).await.unwrap(), b"ack-a-v1");

    // Acks are mutable by their owning device.
    transport.put_ack(DEVICE_A, b"ack-a-v2").await.unwrap();
    assert_eq!(transport.get_ack(DEVICE_A).await.unwrap(), b"ack-a-v2");

    transport.put_ack(DEVICE_B, b"ack-b-v1").await.unwrap();
    let mut acks = transport.list_acks().await.unwrap();
    acks.sort();
    assert_eq!(acks, vec![DEVICE_A.to_string(), DEVICE_B.to_string()]);

    transport.delete_ack(DEVICE_A).await.unwrap();
    // Deleting an already-deleted ack is idempotent.
    transport.delete_ack(DEVICE_A).await.unwrap();
    assert!(matches!(
        transport.get_ack(DEVICE_A).await,
        Err(TransportError::NotFound(_))
    ));
    assert_eq!(transport.list_acks().await.unwrap(), vec![DEVICE_B.to_string()]);
}

/// Verify immutable snapshot put, get, idempotent retry, conflict rejection, list, and delete.
pub async fn test_snapshots_lifecycle<T: Transport + ?Sized>(
    transport: &T,
    options: ConformanceOptions,
) {
    transport
        .put_snapshot(SNAPSHOT_2, b"snapshot-2")
        .await
        .unwrap();
    transport
        .put_snapshot(SNAPSHOT_1, b"snapshot-1")
        .await
        .unwrap();

    // Idempotent retry.
    transport
        .put_snapshot(SNAPSHOT_1, b"snapshot-1")
        .await
        .unwrap();

    if options.strict_immutable_conflict {
        assert!(matches!(
            transport.put_snapshot(SNAPSHOT_1, b"tampered").await,
            Err(TransportError::Conflict(_))
        ));
    }

    assert_eq!(
        transport.get_snapshot(SNAPSHOT_1).await.unwrap(),
        b"snapshot-1"
    );
    assert_eq!(
        transport.list_snapshots().await.unwrap(),
        vec![SNAPSHOT_1.to_string(), SNAPSHOT_2.to_string()]
    );

    transport.delete_snapshot(SNAPSHOT_1).await.unwrap();
    transport.delete_snapshot(SNAPSHOT_1).await.unwrap();
    assert!(matches!(
        transport.get_snapshot(SNAPSHOT_1).await,
        Err(TransportError::NotFound(_))
    ));
    assert_eq!(
        transport.list_snapshots().await.unwrap(),
        vec![SNAPSHOT_2.to_string()]
    );
}

/// Verify immutable content-hashed blob put, exists, get, idempotent retry, conflict, and delete.
pub async fn test_blobs_lifecycle<T: Transport + ?Sized>(
    transport: &T,
    options: ConformanceOptions,
) {
    assert!(!transport.blob_exists(BLOB_A).await.unwrap());
    transport.put_blob(BLOB_A, b"blob-bytes-a").await.unwrap();
    assert!(transport.blob_exists(BLOB_A).await.unwrap());
    assert!(!transport.blob_exists(BLOB_B).await.unwrap());
    assert_eq!(transport.get_blob(BLOB_A).await.unwrap(), b"blob-bytes-a");

    // Idempotent retry.
    transport.put_blob(BLOB_A, b"blob-bytes-a").await.unwrap();

    if options.strict_immutable_conflict {
        assert!(matches!(
            transport.put_blob(BLOB_A, b"different-blob").await,
            Err(TransportError::Conflict(_))
        ));
        assert_eq!(transport.get_blob(BLOB_A).await.unwrap(), b"blob-bytes-a");
    }

    transport.delete_blob(BLOB_A).await.unwrap();
    transport.delete_blob(BLOB_A).await.unwrap();
    assert!(!transport.blob_exists(BLOB_A).await.unwrap());
    assert!(matches!(
        transport.get_blob(BLOB_A).await,
        Err(TransportError::NotFound(_))
    ));
}

/// Verify safe log trimming deletes only requested items and ignores missing items idempotently.
pub async fn test_safe_log_trimming_and_deletion<T: Transport + ?Sized>(transport: &T) {
    for seq in 1..=10_u64 {
        let payload = format!("log-{seq}");
        transport
            .put_log_item(DEVICE_A, seq, payload.as_bytes())
            .await
            .unwrap();
    }
    transport
        .put_log_item(DEVICE_B, 1, b"peer-log-1")
        .await
        .unwrap();

    // Empty delete list is a no-op.
    transport.delete_log_items(DEVICE_A, &[]).await.unwrap();

    // Trim acknowledged prefix 1..=5 plus a non-existent seq 99.
    transport
        .delete_log_items(DEVICE_A, &[1, 2, 3, 4, 5, 99])
        .await
        .unwrap();
    // Re-deleting already-trimmed items is idempotent.
    transport
        .delete_log_items(DEVICE_A, &[1, 2, 3])
        .await
        .unwrap();

    assert_eq!(
        transport.list_log_items(DEVICE_A, 0, None).await.unwrap(),
        vec![6, 7, 8, 9, 10]
    );
    for seq in 1..=5 {
        assert!(matches!(
            transport.get_log_item(DEVICE_A, seq).await,
            Err(TransportError::NotFound(_))
        ));
    }
    for seq in 6..=10 {
        assert_eq!(
            transport.get_log_item(DEVICE_A, seq).await.unwrap(),
            format!("log-{seq}").as_bytes()
        );
    }

    // Peer device's log must be untouched.
    assert_eq!(
        transport.get_log_item(DEVICE_B, 1).await.unwrap(),
        b"peer-log-1"
    );
}
