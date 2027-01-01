//! In-memory [`Transport`] backend with fault-injection hooks for testing.

use std::collections::{BTreeMap, HashMap, VecDeque};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::{
    BoxFuture, FORMAT_PATH, MANIFEST_PATH, ManifestObject, Transport, TransportError,
    TransportResult, ack_path, blob_path, log_item_path, snapshot_path, validate_blob_id,
    validate_device_id, validate_seq, validate_snapshot_id,
};

/// Individual transport operations that can be targeted by fault injection.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum TransportOp {
    GetFormat,
    PutFormat,
    GetManifest,
    PutManifest,
    PutLogItem,
    ListDevices,
    ListLogItems,
    GetLogItem,
    DeleteLogItems,
    PutAck,
    GetAck,
    ListAcks,
    DeleteAck,
    PutSnapshot,
    GetSnapshot,
    ListSnapshots,
    DeleteSnapshot,
    PutBlob,
    GetBlob,
    BlobExists,
    DeleteBlob,
}

impl TransportOp {
    fn is_read(self) -> bool {
        matches!(
            self,
            Self::GetFormat
                | Self::GetManifest
                | Self::ListDevices
                | Self::ListLogItems
                | Self::GetLogItem
                | Self::GetAck
                | Self::ListAcks
                | Self::GetSnapshot
                | Self::ListSnapshots
                | Self::GetBlob
                | Self::BlobExists
        )
    }

    fn is_delete(self) -> bool {
        matches!(
            self,
            Self::DeleteLogItems | Self::DeleteAck | Self::DeleteSnapshot | Self::DeleteBlob
        )
    }
}

/// Optional listing anomalies for testing client resilience against misbehaving servers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ListAnomaly {
    #[default]
    Normal,
    /// Reverse listing order (e.g. descending sequence numbers).
    Reverse,
    /// Duplicate each returned listing entry.
    Duplicate,
}

/// Operation counters recorded by [`InMemoryTransport`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct TransportStats {
    pub reads: u64,
    pub writes: u64,
    pub deletes: u64,
    pub errors: u64,
}

#[derive(Default)]
struct FaultState {
    connection_dropped: bool,
    latency: Option<Duration>,
    list_anomaly: ListAnomaly,
    next_read_errors: VecDeque<TransportError>,
    next_write_errors: VecDeque<TransportError>,
    op_errors: HashMap<TransportOp, VecDeque<TransportError>>,
}

#[derive(Default)]
struct Store {
    format: Option<Vec<u8>>,
    manifest: Option<(Vec<u8>, u64)>,
    manifest_version: u64,
    logs: BTreeMap<String, BTreeMap<u64, Vec<u8>>>,
    acks: BTreeMap<String, Vec<u8>>,
    snapshots: BTreeMap<String, Vec<u8>>,
    blobs: BTreeMap<String, Vec<u8>>,
}

#[derive(Default)]
struct Inner {
    store: Mutex<Store>,
    faults: Mutex<FaultState>,
    stats: Mutex<TransportStats>,
}

/// Handle for configuring fault injection on an [`InMemoryTransport`].
#[derive(Clone)]
pub struct FaultController {
    inner: Arc<Inner>,
}

impl FaultController {
    /// Fail the next `count` read/list/exists operations with `error`.
    pub fn fail_next_reads(&self, count: usize, error: TransportError) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        for _ in 0..count {
            faults.next_read_errors.push_back(error.clone());
        }
    }

    /// Fail the next `count` write/delete operations with `error`.
    pub fn fail_next_writes(&self, count: usize, error: TransportError) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        for _ in 0..count {
            faults.next_write_errors.push_back(error.clone());
        }
    }

    /// Fail the next `count` calls to a specific [`TransportOp`] with `error`.
    pub fn fail_next_op(&self, op: TransportOp, count: usize, error: TransportError) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        let queue = faults.op_errors.entry(op).or_default();
        for _ in 0..count {
            queue.push_back(error.clone());
        }
    }

    /// Simulate a dropped network connection for all operations until cleared.
    pub fn drop_connection(&self, dropped: bool) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        faults.connection_dropped = dropped;
    }

    /// Inject artificial async latency before each operation executes.
    pub fn set_latency(&self, latency: Option<Duration>) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        faults.latency = latency;
    }

    /// Configure listing anomalies (e.g. out-of-order or duplicated entries).
    pub fn set_list_anomaly(&self, anomaly: ListAnomaly) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        faults.list_anomaly = anomaly;
    }

    /// Clear all injected faults, latency, and listing anomalies.
    pub fn reset(&self) {
        let mut faults = self.inner.faults.lock().expect("faults lock");
        *faults = FaultState::default();
    }
}

/// Thread-safe, clonable in-memory [`Transport`] sharing state across clones.
#[derive(Clone, Default)]
pub struct InMemoryTransport {
    inner: Arc<Inner>,
}

impl InMemoryTransport {
    pub fn new() -> Self {
        Self::default()
    }

    /// Return a handle for configuring fault injection on this transport.
    pub fn faults(&self) -> FaultController {
        FaultController {
            inner: Arc::clone(&self.inner),
        }
    }

    /// Return a snapshot of recorded operation counters.
    pub fn stats(&self) -> TransportStats {
        *self.inner.stats.lock().expect("stats lock")
    }

    /// Reset recorded operation counters to zero.
    pub fn reset_stats(&self) {
        *self.inner.stats.lock().expect("stats lock") = TransportStats::default();
    }

    async fn before_op(&self, op: TransportOp) -> TransportResult<()> {
        let (latency, injected_err) = {
            let mut faults = self.inner.faults.lock().expect("faults lock");
            let latency = faults.latency;
            let err = if faults.connection_dropped {
                Some(TransportError::ConnectionDropped(
                    "injected connection drop".to_string(),
                ))
            } else if let Some(err) = faults
                .op_errors
                .get_mut(&op)
                .and_then(VecDeque::pop_front)
            {
                Some(err)
            } else if op.is_read() {
                faults.next_read_errors.pop_front()
            } else {
                faults.next_write_errors.pop_front()
            };
            (latency, err)
        };

        if let Some(delay) = latency {
            tokio::time::sleep(delay).await;
        }

        {
            let mut stats = self.inner.stats.lock().expect("stats lock");
            if op.is_read() {
                stats.reads += 1;
            } else if op.is_delete() {
                stats.deletes += 1;
            } else {
                stats.writes += 1;
            }
            if injected_err.is_some() {
                stats.errors += 1;
            }
        }

        if let Some(err) = injected_err {
            return Err(err);
        }
        Ok(())
    }

    fn record_err<T>(&self, res: TransportResult<T>) -> TransportResult<T> {
        if res.is_err() {
            let mut stats = self.inner.stats.lock().expect("stats lock");
            stats.errors += 1;
        }
        res
    }

    fn apply_list_anomaly<T: Clone>(&self, mut items: Vec<T>) -> Vec<T> {
        let anomaly = self.inner.faults.lock().expect("faults lock").list_anomaly;
        match anomaly {
            ListAnomaly::Normal => items,
            ListAnomaly::Reverse => {
                items.reverse();
                items
            }
            ListAnomaly::Duplicate => {
                let mut duped = Vec::with_capacity(items.len() * 2);
                for item in items {
                    duped.push(item.clone());
                    duped.push(item);
                }
                duped
            }
        }
    }
}

fn format_etag(version: u64) -> String {
    format!("\"v{version}\"")
}

impl Transport for InMemoryTransport {
    fn get_format(&self) -> BoxFuture<'_, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            self.before_op(TransportOp::GetFormat).await?;
            let store = self.inner.store.lock().expect("store lock");
            self.record_err(
                store
                    .format
                    .clone()
                    .ok_or_else(|| TransportError::NotFound(FORMAT_PATH.to_string())),
            )
        })
    }

    fn put_format<'a>(&'a self, bytes: &'a [u8]) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::PutFormat).await?;
            let mut store = self.inner.store.lock().expect("store lock");
            let res = match &store.format {
                Some(existing) if existing.as_slice() == bytes => Ok(()),
                Some(_) => Err(TransportError::Conflict(FORMAT_PATH.to_string())),
                None => {
                    store.format = Some(bytes.to_vec());
                    Ok(())
                }
            };
            self.record_err(res)
        })
    }

    fn get_manifest(&self) -> BoxFuture<'_, TransportResult<ManifestObject>> {
        Box::pin(async move {
            self.before_op(TransportOp::GetManifest).await?;
            let store = self.inner.store.lock().expect("store lock");
            self.record_err(
                store
                    .manifest
                    .as_ref()
                    .map(|(bytes, version)| ManifestObject {
                        bytes: bytes.clone(),
                        etag: Some(format_etag(*version)),
                    })
                    .ok_or_else(|| TransportError::NotFound(MANIFEST_PATH.to_string())),
            )
        })
    }

    fn put_manifest<'a>(
        &'a self,
        bytes: &'a [u8],
        if_match: Option<&'a str>,
    ) -> BoxFuture<'a, TransportResult<Option<String>>> {
        Box::pin(async move {
            self.before_op(TransportOp::PutManifest).await?;
            let mut store = self.inner.store.lock().expect("store lock");
            if let Some(expected) = if_match {
                let actual = store.manifest.as_ref().map(|(_, v)| format_etag(*v));
                if actual.as_deref() != Some(expected) {
                    return self.record_err(Err(TransportError::PreconditionFailed {
                        expected: Some(expected.to_string()),
                        actual,
                    }));
                }
            }
            store.manifest_version += 1;
            let version = store.manifest_version;
            store.manifest = Some((bytes.to_vec(), version));
            Ok(Some(format_etag(version)))
        })
    }

    fn put_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::PutLogItem).await?;
            if let Err(err) = validate_device_id(device_id).and_then(|()| validate_seq(seq)) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            let device_log = store.logs.entry(device_id.to_string()).or_default();
            let res = match device_log.get(&seq) {
                Some(existing) if existing.as_slice() == bytes => Ok(()),
                Some(_) => Err(TransportError::Conflict(log_item_path(device_id, seq))),
                None => {
                    device_log.insert(seq, bytes.to_vec());
                    Ok(())
                }
            };
            self.record_err(res)
        })
    }

    fn list_devices(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            self.before_op(TransportOp::ListDevices).await?;
            let devices = {
                let store = self.inner.store.lock().expect("store lock");
                store
                    .logs
                    .iter()
                    .filter(|(_, items)| !items.is_empty())
                    .map(|(device_id, _)| device_id.clone())
                    .collect::<Vec<_>>()
            };
            Ok(self.apply_list_anomaly(devices))
        })
    }

    fn list_log_items<'a>(
        &'a self,
        device_id: &'a str,
        after_seq: u64,
        limit: Option<usize>,
    ) -> BoxFuture<'a, TransportResult<Vec<u64>>> {
        Box::pin(async move {
            self.before_op(TransportOp::ListLogItems).await?;
            if let Err(err) = validate_device_id(device_id) {
                return self.record_err(Err(err));
            }
            let seqs = {
                let store = self.inner.store.lock().expect("store lock");
                let Some(device_log) = store.logs.get(device_id) else {
                    return Ok(Vec::new());
                };
                let iter = device_log
                    .range((
                        std::ops::Bound::Excluded(after_seq),
                        std::ops::Bound::Unbounded,
                    ))
                    .map(|(&seq, _)| seq);
                match limit {
                    Some(max) => iter.take(max).collect::<Vec<_>>(),
                    None => iter.collect::<Vec<_>>(),
                }
            };
            Ok(self.apply_list_anomaly(seqs))
        })
    }

    fn get_log_item<'a>(
        &'a self,
        device_id: &'a str,
        seq: u64,
    ) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            self.before_op(TransportOp::GetLogItem).await?;
            if let Err(err) = validate_device_id(device_id).and_then(|()| validate_seq(seq)) {
                return self.record_err(Err(err));
            }
            let store = self.inner.store.lock().expect("store lock");
            self.record_err(
                store
                    .logs
                    .get(device_id)
                    .and_then(|device_log| device_log.get(&seq))
                    .cloned()
                    .ok_or_else(|| TransportError::NotFound(log_item_path(device_id, seq))),
            )
        })
    }

    fn delete_log_items<'a>(
        &'a self,
        device_id: &'a str,
        seqs: &'a [u64],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::DeleteLogItems).await?;
            if let Err(err) = validate_device_id(device_id) {
                return self.record_err(Err(err));
            }
            for &seq in seqs {
                if let Err(err) = validate_seq(seq) {
                    return self.record_err(Err(err));
                }
            }
            let mut store = self.inner.store.lock().expect("store lock");
            if let Some(device_log) = store.logs.get_mut(device_id) {
                for seq in seqs {
                    device_log.remove(seq);
                }
                if device_log.is_empty() {
                    store.logs.remove(device_id);
                }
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
            self.before_op(TransportOp::PutAck).await?;
            if let Err(err) = validate_device_id(device_id) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            store.acks.insert(device_id.to_string(), bytes.to_vec());
            Ok(())
        })
    }

    fn get_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            self.before_op(TransportOp::GetAck).await?;
            if let Err(err) = validate_device_id(device_id) {
                return self.record_err(Err(err));
            }
            let store = self.inner.store.lock().expect("store lock");
            self.record_err(
                store
                    .acks
                    .get(device_id)
                    .cloned()
                    .ok_or_else(|| TransportError::NotFound(ack_path(device_id))),
            )
        })
    }

    fn list_acks(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            self.before_op(TransportOp::ListAcks).await?;
            let acks = {
                let store = self.inner.store.lock().expect("store lock");
                store.acks.keys().cloned().collect::<Vec<_>>()
            };
            Ok(self.apply_list_anomaly(acks))
        })
    }

    fn delete_ack<'a>(&'a self, device_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::DeleteAck).await?;
            if let Err(err) = validate_device_id(device_id) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            store.acks.remove(device_id);
            Ok(())
        })
    }

    fn put_snapshot<'a>(
        &'a self,
        snapshot_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::PutSnapshot).await?;
            if let Err(err) = validate_snapshot_id(snapshot_id) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            let res = match store.snapshots.get(snapshot_id) {
                Some(existing) if existing.as_slice() == bytes => Ok(()),
                Some(_) => Err(TransportError::Conflict(snapshot_path(snapshot_id))),
                None => {
                    store
                        .snapshots
                        .insert(snapshot_id.to_string(), bytes.to_vec());
                    Ok(())
                }
            };
            self.record_err(res)
        })
    }

    fn get_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            self.before_op(TransportOp::GetSnapshot).await?;
            if let Err(err) = validate_snapshot_id(snapshot_id) {
                return self.record_err(Err(err));
            }
            let store = self.inner.store.lock().expect("store lock");
            self.record_err(
                store
                    .snapshots
                    .get(snapshot_id)
                    .cloned()
                    .ok_or_else(|| TransportError::NotFound(snapshot_path(snapshot_id))),
            )
        })
    }

    fn list_snapshots(&self) -> BoxFuture<'_, TransportResult<Vec<String>>> {
        Box::pin(async move {
            self.before_op(TransportOp::ListSnapshots).await?;
            let snapshots = {
                let store = self.inner.store.lock().expect("store lock");
                store.snapshots.keys().cloned().collect::<Vec<_>>()
            };
            Ok(self.apply_list_anomaly(snapshots))
        })
    }

    fn delete_snapshot<'a>(&'a self, snapshot_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::DeleteSnapshot).await?;
            if let Err(err) = validate_snapshot_id(snapshot_id) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            store.snapshots.remove(snapshot_id);
            Ok(())
        })
    }

    fn put_blob<'a>(
        &'a self,
        blob_id: &'a str,
        bytes: &'a [u8],
    ) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::PutBlob).await?;
            if let Err(err) = validate_blob_id(blob_id) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            let res = match store.blobs.get(blob_id) {
                Some(existing) if existing.as_slice() == bytes => Ok(()),
                Some(_) => Err(TransportError::Conflict(blob_path(blob_id))),
                None => {
                    store.blobs.insert(blob_id.to_string(), bytes.to_vec());
                    Ok(())
                }
            };
            self.record_err(res)
        })
    }

    fn get_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<Vec<u8>>> {
        Box::pin(async move {
            self.before_op(TransportOp::GetBlob).await?;
            if let Err(err) = validate_blob_id(blob_id) {
                return self.record_err(Err(err));
            }
            let store = self.inner.store.lock().expect("store lock");
            self.record_err(
                store
                    .blobs
                    .get(blob_id)
                    .cloned()
                    .ok_or_else(|| TransportError::NotFound(blob_path(blob_id))),
            )
        })
    }

    fn blob_exists<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<bool>> {
        Box::pin(async move {
            self.before_op(TransportOp::BlobExists).await?;
            if let Err(err) = validate_blob_id(blob_id) {
                return self.record_err(Err(err));
            }
            let store = self.inner.store.lock().expect("store lock");
            Ok(store.blobs.contains_key(blob_id))
        })
    }

    fn delete_blob<'a>(&'a self, blob_id: &'a str) -> BoxFuture<'a, TransportResult<()>> {
        Box::pin(async move {
            self.before_op(TransportOp::DeleteBlob).await?;
            if let Err(err) = validate_blob_id(blob_id) {
                return self.record_err(Err(err));
            }
            let mut store = self.inner.store.lock().expect("store lock");
            store.blobs.remove(blob_id);
            Ok(())
        })
    }
}
