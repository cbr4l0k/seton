//! Blind-storage filesystem backend for `seton-relay`.
//!
//! Stores ONLY opaque encrypted bytes (plus unencrypted `format.json` layout marker)
//! using atomic write-to-temp + `fsync` + `rename` per `docs/sync-mailbox-spec.md` §7.

use std::collections::HashMap;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::sync::{Mutex, RwLock};

const AUTH_FILE: &str = ".auth";
const MANIFEST_ETAG_FILE: &str = "state/manifest.etag";

static TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, thiserror::Error)]
pub enum StorageError {
    #[error("unauthorized")]
    Unauthorized,
    #[error("invalid identifier: {0}")]
    InvalidArgument(String),
    #[error("not found")]
    NotFound,
    #[error("conflict on immutable object")]
    Conflict,
    #[error("precondition failed")]
    PreconditionFailed,
    #[error("payload exceeds size or mailbox quota limit: {0}")]
    PayloadTooLarge(String),
    #[error("internal storage error: {0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PutOutcome {
    Created,
    Unchanged,
}

#[derive(Debug)]
struct MailboxGuardState {
    /// Cached `SHA-256(access_key)` once loaded or registered.
    auth_hash: Option<[u8; 32]>,
    /// Cached total bytes stored across all mailbox objects (excluding metadata files).
    used_bytes: Option<u64>,
    /// Monotonic counter for manifest ETag generation.
    manifest_gen: u64,
}

impl MailboxGuardState {
    fn new(preconfigured_hash: Option<[u8; 32]>) -> Self {
        Self {
            auth_hash: preconfigured_hash,
            used_bytes: None,
            manifest_gen: 0,
        }
    }
}

/// Filesystem-backed blind mailbox store.
pub struct MailboxStore {
    root: PathBuf,
    max_item_bytes: usize,
    max_mailbox_bytes: u64,
    allow_registration: bool,
    static_auth: HashMap<String, [u8; 32]>,
    locks: RwLock<HashMap<String, Arc<Mutex<MailboxGuardState>>>>,
}

impl MailboxStore {
    pub fn new(
        root: PathBuf,
        max_item_bytes: usize,
        max_mailbox_bytes: u64,
        allow_registration: bool,
        static_auth: HashMap<String, [u8; 32]>,
    ) -> Result<Self, StorageError> {
        std::fs::create_dir_all(root.join("mailboxes"))?;
        Ok(Self {
            root,
            max_item_bytes,
            max_mailbox_bytes,
            allow_registration,
            static_auth,
            locks: RwLock::new(HashMap::new()),
        })
    }

    /// Provision or update a mailbox's `SHA-256(access_key)` hash on disk.
    pub async fn register_mailbox(
        &self,
        mailbox_id: &str,
        access_key_sha256: [u8; 32],
    ) -> Result<(), StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;
        let auth_path = self.mailbox_dir(mailbox_id).join(AUTH_FILE);
        let hex_hash = hex::encode(access_key_sha256);
        write_atomic(&auth_path, hex_hash.as_bytes())?;
        guard.auth_hash = Some(access_key_sha256);
        Ok(())
    }

    /// Verify `Authorization: Bearer <hex(access_key)>` in constant time.
    ///
    /// When `allow_registration` is true and `allow_tofu` is true (on write requests),
    /// an unregistered mailbox is atomically bound to `SHA-256(access_key)`.
    pub async fn authenticate(
        &self,
        mailbox_id: &str,
        bearer_hex: &str,
        allow_tofu: bool,
    ) -> Result<(), StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let presented_key = decode_hex_32(bearer_hex).ok_or(StorageError::Unauthorized)?;
        let presented_hash: [u8; 32] = Sha256::digest(presented_key).into();

        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;

        let expected = self.load_or_cached_auth_hash(mailbox_id, &mut guard)?;
        match expected {
            Some(stored_hash) => {
                if bool::from(stored_hash.ct_eq(&presented_hash)) {
                    Ok(())
                } else {
                    Err(StorageError::Unauthorized)
                }
            }
            None => {
                if self.allow_registration && allow_tofu {
                    let auth_path = self.mailbox_dir(mailbox_id).join(AUTH_FILE);
                    let hex_hash = hex::encode(presented_hash);
                    write_atomic(&auth_path, hex_hash.as_bytes())?;
                    guard.auth_hash = Some(presented_hash);
                    Ok(())
                } else {
                    Err(StorageError::Unauthorized)
                }
            }
        }
    }

    /// Atomically replace the mailbox's stored `SHA-256(access_key)` (spec §8.3).
    pub async fn rotate_access_key(
        &self,
        mailbox_id: &str,
        new_hash_hex: &str,
    ) -> Result<(), StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let new_hash = decode_hex_32(new_hash_hex).ok_or_else(|| {
            StorageError::InvalidArgument(
                "new_access_key_sha256 must be 64 lowercase hex chars".to_string(),
            )
        })?;
        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;
        let auth_path = self.mailbox_dir(mailbox_id).join(AUTH_FILE);
        write_atomic(&auth_path, new_hash_hex.as_bytes())?;
        guard.auth_hash = Some(new_hash);
        Ok(())
    }

    pub async fn get_object(&self, mailbox_id: &str, rel_path: &str) -> Result<Vec<u8>, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let path = self.mailbox_dir(mailbox_id).join(rel_path);
        match std::fs::read(&path) {
            Ok(bytes) => Ok(bytes),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Err(StorageError::NotFound),
            Err(err) => Err(StorageError::Io(err)),
        }
    }

    pub async fn head_object(&self, mailbox_id: &str, rel_path: &str) -> Result<u64, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let path = self.mailbox_dir(mailbox_id).join(rel_path);
        match std::fs::metadata(&path) {
            Ok(meta) if meta.is_file() => Ok(meta.len()),
            Ok(_) => Err(StorageError::NotFound),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Err(StorageError::NotFound),
            Err(err) => Err(StorageError::Io(err)),
        }
    }

    /// Put an immutable object (`format.json`, log item, snapshot, blob).
    /// Idempotent when identical bytes are already stored; returns `Conflict` on mismatch.
    pub async fn put_immutable(
        &self,
        mailbox_id: &str,
        rel_path: &str,
        bytes: &[u8],
    ) -> Result<PutOutcome, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        self.check_item_size(bytes.len())?;

        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;
        let path = self.mailbox_dir(mailbox_id).join(rel_path);

        if path.exists() {
            let existing = std::fs::read(&path)?;
            if existing == bytes {
                return Ok(PutOutcome::Unchanged);
            }
            return Err(StorageError::Conflict);
        }

        let used = self.ensure_used_bytes(mailbox_id, &mut guard)?;
        let new_total = used.saturating_add(bytes.len() as u64);
        if new_total > self.max_mailbox_bytes {
            return Err(StorageError::PayloadTooLarge(format!(
                "mailbox quota exceeded ({new_total} > {} bytes)",
                self.max_mailbox_bytes
            )));
        }

        write_atomic(&path, bytes)?;
        guard.used_bytes = Some(new_total);
        Ok(PutOutcome::Created)
    }

    /// Put a mutable object (`acks/<device_id>.enc`).
    pub async fn put_mutable(
        &self,
        mailbox_id: &str,
        rel_path: &str,
        bytes: &[u8],
    ) -> Result<(), StorageError> {
        validate_mailbox_id(mailbox_id)?;
        self.check_item_size(bytes.len())?;

        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;
        let path = self.mailbox_dir(mailbox_id).join(rel_path);
        let old_len = file_len_if_exists(&path)?;

        let used = self.ensure_used_bytes(mailbox_id, &mut guard)?;
        let new_total = used
            .saturating_sub(old_len)
            .saturating_add(bytes.len() as u64);
        if new_total > self.max_mailbox_bytes {
            return Err(StorageError::PayloadTooLarge(format!(
                "mailbox quota exceeded ({new_total} > {} bytes)",
                self.max_mailbox_bytes
            )));
        }

        write_atomic(&path, bytes)?;
        guard.used_bytes = Some(new_total);
        Ok(())
    }

    /// Read `state/manifest.enc` along with its ETag.
    pub async fn get_manifest(&self, mailbox_id: &str) -> Result<(Vec<u8>, String), StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let lock = self.mailbox_lock(mailbox_id).await;
        let _guard = lock.lock().await;
        let dir = self.mailbox_dir(mailbox_id);
        let manifest_path = dir.join("state/manifest.enc");
        let bytes = match std::fs::read(&manifest_path) {
            Ok(b) => b,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                return Err(StorageError::NotFound);
            }
            Err(err) => return Err(StorageError::Io(err)),
        };

        let etag_path = dir.join(MANIFEST_ETAG_FILE);
        let etag = match std::fs::read_to_string(&etag_path) {
            Ok(s) if !s.trim().is_empty() => s.trim().to_string(),
            _ => compute_manifest_etag(0, &bytes),
        };

        Ok((bytes, etag))
    }

    /// Write `state/manifest.enc` enforcing optional `If-Match` / `If-None-Match` preconditions.
    pub async fn put_manifest(
        &self,
        mailbox_id: &str,
        bytes: &[u8],
        if_match: Option<&str>,
        if_none_match: Option<&str>,
    ) -> Result<String, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        self.check_item_size(bytes.len())?;

        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;
        let dir = self.mailbox_dir(mailbox_id);
        let manifest_path = dir.join("state/manifest.enc");
        let etag_path = dir.join(MANIFEST_ETAG_FILE);

        let existing_exists = manifest_path.exists();
        let current_etag = if existing_exists {
            match std::fs::read_to_string(&etag_path) {
                Ok(s) if !s.trim().is_empty() => Some(s.trim().to_string()),
                _ => {
                    let cur_bytes = std::fs::read(&manifest_path)?;
                    Some(compute_manifest_etag(0, &cur_bytes))
                }
            }
        } else {
            None
        };

        if let Some(inm) = if_none_match {
            if inm.trim() == "*" && existing_exists {
                return Err(StorageError::PreconditionFailed);
            }
            if let Some(cur) = current_etag.as_deref()
                && cur == inm.trim()
            {
                return Err(StorageError::PreconditionFailed);
            }
        }

        if let Some(expected) = if_match {
            let expected = expected.trim();
            match current_etag.as_deref() {
                Some(cur) if cur == expected || expected == "*" => {}
                _ => return Err(StorageError::PreconditionFailed),
            }
        }

        let old_len = file_len_if_exists(&manifest_path)?;
        let used = self.ensure_used_bytes(mailbox_id, &mut guard)?;
        let new_total = used
            .saturating_sub(old_len)
            .saturating_add(bytes.len() as u64);
        if new_total > self.max_mailbox_bytes {
            return Err(StorageError::PayloadTooLarge(format!(
                "mailbox quota exceeded ({new_total} > {} bytes)",
                self.max_mailbox_bytes
            )));
        }

        guard.manifest_gen = guard.manifest_gen.saturating_add(1);
        let mut new_etag = compute_manifest_etag(guard.manifest_gen, bytes);
        if current_etag.as_deref() == Some(new_etag.as_str()) {
            guard.manifest_gen = guard.manifest_gen.saturating_add(1);
            new_etag = compute_manifest_etag(guard.manifest_gen, bytes);
        }

        write_atomic(&manifest_path, bytes)?;
        write_atomic(&etag_path, new_etag.as_bytes())?;
        guard.used_bytes = Some(new_total);
        Ok(new_etag)
    }

    /// Delete an object idempotently. Missing objects return `Ok(())`.
    pub async fn delete_object(&self, mailbox_id: &str, rel_path: &str) -> Result<(), StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let lock = self.mailbox_lock(mailbox_id).await;
        let mut guard = lock.lock().await;
        let path = self.mailbox_dir(mailbox_id).join(rel_path);
        let old_len = file_len_if_exists(&path)?;
        match std::fs::remove_file(&path) {
            Ok(()) => {
                if let Some(used) = guard.used_bytes {
                    guard.used_bytes = Some(used.saturating_sub(old_len));
                }
                Ok(())
            }
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(StorageError::Io(err)),
        }
    }

    pub async fn list_devices(&self, mailbox_id: &str) -> Result<Vec<String>, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let logs_dir = self.mailbox_dir(mailbox_id).join("logs");
        let entries = match std::fs::read_dir(&logs_dir) {
            Ok(rd) => rd,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(err) => return Err(StorageError::Io(err)),
        };

        let mut devices = Vec::new();
        for entry in entries {
            let entry = entry?;
            if entry.file_type()?.is_dir()
                && let Some(name) = entry.file_name().to_str()
                && validate_device_id(name).is_ok()
            {
                devices.push(name.to_string());
            }
        }
        devices.sort();
        Ok(devices)
    }

    pub async fn list_log_items(
        &self,
        mailbox_id: &str,
        device_id: &str,
        after_seq: u64,
        limit: Option<usize>,
    ) -> Result<Vec<u64>, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        validate_device_id(device_id)?;
        if limit == Some(0) {
            return Ok(Vec::new());
        }

        let dev_dir = self.mailbox_dir(mailbox_id).join("logs").join(device_id);
        let entries = match std::fs::read_dir(&dev_dir) {
            Ok(rd) => rd,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(err) => return Err(StorageError::Io(err)),
        };

        let mut seqs = Vec::new();
        for entry in entries {
            let entry = entry?;
            if entry.file_type()?.is_file()
                && let Some(name) = entry.file_name().to_str()
                && let Some(seq) = parse_log_item_filename(name)
                && seq > after_seq
            {
                seqs.push(seq);
            }
        }
        seqs.sort_unstable();
        if let Some(lim) = limit {
            seqs.truncate(lim);
        }
        Ok(seqs)
    }

    pub async fn list_acks(&self, mailbox_id: &str) -> Result<Vec<String>, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let acks_dir = self.mailbox_dir(mailbox_id).join("acks");
        let entries = match std::fs::read_dir(&acks_dir) {
            Ok(rd) => rd,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(err) => return Err(StorageError::Io(err)),
        };

        let mut devices = Vec::new();
        for entry in entries {
            let entry = entry?;
            if entry.file_type()?.is_file()
                && let Some(name) = entry.file_name().to_str()
                && let Some(id) = name.strip_suffix(".enc")
                && validate_device_id(id).is_ok()
            {
                devices.push(id.to_string());
            }
        }
        devices.sort();
        Ok(devices)
    }

    pub async fn list_snapshots(&self, mailbox_id: &str) -> Result<Vec<String>, StorageError> {
        validate_mailbox_id(mailbox_id)?;
        let snaps_dir = self.mailbox_dir(mailbox_id).join("snapshots");
        let entries = match std::fs::read_dir(&snaps_dir) {
            Ok(rd) => rd,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(err) => return Err(StorageError::Io(err)),
        };

        let mut snapshots = Vec::new();
        for entry in entries {
            let entry = entry?;
            if entry.file_type()?.is_file()
                && let Some(name) = entry.file_name().to_str()
                && let Some(id) = name.strip_suffix(".enc")
                && validate_snapshot_id(id).is_ok()
            {
                snapshots.push(id.to_string());
            }
        }
        snapshots.sort();
        Ok(snapshots)
    }

    fn mailbox_dir(&self, mailbox_id: &str) -> PathBuf {
        self.root.join("mailboxes").join(mailbox_id)
    }

    fn check_item_size(&self, len: usize) -> Result<(), StorageError> {
        if len > self.max_item_bytes {
            return Err(StorageError::PayloadTooLarge(format!(
                "item size {len} exceeds max_item_bytes {}",
                self.max_item_bytes
            )));
        }
        Ok(())
    }

    async fn mailbox_lock(&self, mailbox_id: &str) -> Arc<Mutex<MailboxGuardState>> {
        if let Some(existing) = self.locks.read().await.get(mailbox_id) {
            return Arc::clone(existing);
        }
        let mut map = self.locks.write().await;
        Arc::clone(map.entry(mailbox_id.to_string()).or_insert_with(|| {
            let preconfigured = self.static_auth.get(mailbox_id).copied();
            Arc::new(Mutex::new(MailboxGuardState::new(preconfigured)))
        }))
    }

    fn load_or_cached_auth_hash(
        &self,
        mailbox_id: &str,
        guard: &mut MailboxGuardState,
    ) -> Result<Option<[u8; 32]>, StorageError> {
        if let Some(hash) = guard.auth_hash {
            return Ok(Some(hash));
        }
        let auth_path = self.mailbox_dir(mailbox_id).join(AUTH_FILE);
        match std::fs::read_to_string(&auth_path) {
            Ok(text) => {
                let parsed = decode_hex_32(text.trim()).ok_or_else(|| {
                    StorageError::Io(std::io::Error::new(
                        std::io::ErrorKind::InvalidData,
                        "corrupted mailbox .auth file",
                    ))
                })?;
                guard.auth_hash = Some(parsed);
                Ok(Some(parsed))
            }
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(err) => Err(StorageError::Io(err)),
        }
    }

    fn ensure_used_bytes(
        &self,
        mailbox_id: &str,
        guard: &mut MailboxGuardState,
    ) -> Result<u64, StorageError> {
        if let Some(used) = guard.used_bytes {
            return Ok(used);
        }
        let total = compute_mailbox_used_bytes(&self.mailbox_dir(mailbox_id))?;
        guard.used_bytes = Some(total);
        Ok(total)
    }
}

fn compute_manifest_etag(generation: u64, bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let prefix = hex::encode(&digest[..8]);
    format!("\"{generation}-{prefix}\"")
}

fn file_len_if_exists(path: &Path) -> Result<u64, StorageError> {
    match std::fs::metadata(path) {
        Ok(meta) => Ok(meta.len()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(0),
        Err(err) => Err(StorageError::Io(err)),
    }
}

fn compute_mailbox_used_bytes(dir: &Path) -> Result<u64, StorageError> {
    if !dir.exists() {
        return Ok(0);
    }
    let mut total = 0u64;
    let mut stack = vec![dir.to_path_buf()];
    while let Some(current) = stack.pop() {
        for entry in std::fs::read_dir(&current)? {
            let entry = entry?;
            let ft = entry.file_type()?;
            let name = entry.file_name();
            let name_str = name.to_string_lossy();
            if name_str.starts_with('.') || name_str == "manifest.etag" {
                continue;
            }
            if ft.is_dir() {
                stack.push(entry.path());
            } else if ft.is_file() {
                total = total.saturating_add(entry.metadata()?.len());
            }
        }
    }
    Ok(total)
}

/// Atomically write `bytes` to `target` using temp file + `sync_all` + `rename`.
fn write_atomic(target: &Path, bytes: &[u8]) -> Result<(), std::io::Error> {
    let parent = target.parent().ok_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::InvalidInput, "target has no parent dir")
    })?;
    std::fs::create_dir_all(parent)?;

    let counter = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp_name = format!(".tmp-{}-{counter}", std::process::id());
    let tmp_path = parent.join(tmp_name);

    let write_res = (|| -> Result<(), std::io::Error> {
        let mut file = std::fs::File::create(&tmp_path)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(err);
    }

    if let Err(err) = std::fs::rename(&tmp_path, target) {
        let _ = std::fs::remove_file(&tmp_path);
        return Err(err);
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Strict identifier validation matching docs/sync-mailbox-spec.md §2
// ---------------------------------------------------------------------------

pub fn validate_mailbox_id(mailbox_id: &str) -> Result<(), StorageError> {
    if mailbox_id.len() != 32
        || !mailbox_id
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
    {
        return Err(StorageError::InvalidArgument(format!(
            "invalid mailbox_id: {mailbox_id}"
        )));
    }
    Ok(())
}

pub fn validate_device_id(device_id: &str) -> Result<(), StorageError> {
    let bytes = device_id.as_bytes();
    if bytes.len() != 36 {
        return Err(StorageError::InvalidArgument(format!(
            "invalid device_id: {device_id}"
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
            return Err(StorageError::InvalidArgument(format!(
                "invalid device_id: {device_id}"
            )));
        }
    }
    Ok(())
}

pub fn parse_log_item_filename(name: &str) -> Option<u64> {
    let stem = name.strip_suffix(".enc")?;
    if stem.len() != 20 || !stem.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let seq = stem.parse::<u64>().ok()?;
    (seq >= 1).then_some(seq)
}

pub fn validate_snapshot_id(snapshot_id: &str) -> Result<(), StorageError> {
    if snapshot_id.is_empty()
        || snapshot_id.len() > 128
        || !snapshot_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return Err(StorageError::InvalidArgument(format!(
            "invalid snapshot_id: {snapshot_id}"
        )));
    }
    Ok(())
}

pub fn validate_blob_id(blob_id: &str) -> Result<(), StorageError> {
    if blob_id.len() != 64
        || !blob_id
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
    {
        return Err(StorageError::InvalidArgument(format!(
            "invalid blob_id: {blob_id}"
        )));
    }
    Ok(())
}

pub fn decode_hex_32(input: &str) -> Option<[u8; 32]> {
    if input.len() != 64 || !input.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
        return None;
    }
    let bytes = hex::decode(input).ok()?;
    bytes.try_into().ok()
}
