//! Mailbox v1 checkpoints and retention (§3.3–3.7).
use super::{
    merge::{Operation, apply_batch},
    repository::upsert_note_search_index,
    sync,
};
use crate::{
    CoreError, NoteRepository,
    sync_crypto::{CryptoError, MailboxKeys, Object},
    sync_transport::{Transport, TransportError, validate_device_id, validate_snapshot_id},
};
use chrono::{SecondsFormat, Utc};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::Value;
use std::collections::BTreeMap;
use uuid::Uuid;

pub mod client;

pub type Cursors = BTreeMap<String, u64>;
type Result<T> = std::result::Result<T, SnapshotError>;
#[derive(Debug, thiserror::Error)]
pub enum SnapshotError {
    #[error(transparent)]
    Crypto(#[from] CryptoError),
    #[error(transparent)]
    Transport(#[from] TransportError),
    #[error(transparent)]
    Core(#[from] CoreError),
    #[error(transparent)]
    Database(#[from] sqlx::Error),
    #[error(transparent)]
    Json(#[from] serde_json::Error),
    #[error("invalid mailbox: {0}")]
    Invalid(&'static str),
}
use SnapshotError::Invalid;

#[derive(Serialize, Deserialize)]
struct Manifest {
    payload_version: u32,
    mailbox_id: String,
    key_epoch: u32,
    manifest_seq: u64,
    latest_snapshot_id: Option<String>,
    latest_snapshot_cursors: Cursors,
    devices: BTreeMap<String, Device>,
    #[serde(flatten)]
    extra: BTreeMap<String, Value>,
}
#[derive(Serialize, Deserialize)]
struct Device {
    status: String,
    #[serde(flatten)]
    extra: BTreeMap<String, Value>,
}
impl Manifest {
    fn active(&self, id: &str) -> Result<()> {
        if !self.devices.get(id).is_some_and(|d| d.status == "active") {
            return Err(Invalid("inactive device"));
        }
        Ok(())
    }
}
#[derive(Serialize, Deserialize)]
struct Snapshot {
    payload_version: u32,
    snapshot_id: String,
    key_epoch: u32,
    created_by_device_id: String,
    created_at: String,
    covered_cursors: Cursors,
    hlc: String,
    state: Value,
    previous_snapshot_id: Option<String>,
}
#[derive(Serialize, Deserialize, Debug)]
pub struct Ack {
    pub payload_version: u32,
    pub device_id: String,
    pub updated_at: String,
    pub applied_snapshot_id: Option<String>,
    pub cursors: Cursors,
}

fn device(id: &str) -> Result<[u8; 16]> {
    validate_device_id(id)?;
    Ok(*Uuid::parse_str(id)
        .map_err(|_| Invalid("device id"))?
        .as_bytes())
}
fn check_cursors(c: &Cursors) -> Result<()> {
    for id in c.keys() {
        validate_device_id(id)?;
    }
    Ok(())
}

impl NoteRepository {
    pub async fn sync_cursors(&self) -> Result<Cursors> {
        let json: String = sqlx::query_scalar("SELECT cursors FROM sync_state")
            .fetch_one(self.pool())
            .await?;
        Ok(serde_json::from_str(&json)?)
    }
    /// Commit a contiguous authenticated batch, including local batches after durable upload.
    /// Local operation IDs are already in history, so they will not be projected twice.
    async fn apply_log_batch(&self, peer: &str, seq: u64, ops: &[Operation]) -> Result<()> {
        validate_device_id(peer)?;
        let mut tx = self.begin_remote(None).await?;
        let json: String = sqlx::query_scalar("SELECT cursors FROM sync_state")
            .fetch_one(&mut *tx)
            .await?;
        let mut cursors: Cursors = serde_json::from_str(&json)?;
        let current = cursors.entry(peer.to_owned()).or_default();
        if seq == 0 || ops.is_empty() {
            return Err(Invalid("empty or zero log item"));
        }
        if seq <= *current {
            return sync::commit_remote(tx).await.map_err(Into::into);
        }
        if seq != *current + 1 {
            return Err(Invalid("log gap"));
        }
        apply_batch(&mut tx, ops).await?;
        *current = seq;
        sqlx::query("UPDATE sync_state SET cursors=?")
            .bind(serde_json::to_string(&cursors)?)
            .execute(&mut *tx)
            .await?;
        Ok(sync::commit_remote(tx).await?)
    }
}

pub struct Mailbox<'a> {
    pub repo: &'a NoteRepository,
    pub keys: &'a MailboxKeys,
    pub transport: &'a dyn Transport,
}
impl Mailbox<'_> {
    fn seal(&self, obj: Object<'_>, value: &impl Serialize) -> Result<Vec<u8>> {
        Ok(self.keys.encrypt(obj, &serde_json::to_vec(value)?)?)
    }
    fn open<T: DeserializeOwned>(&self, obj: Object<'_>, bytes: &[u8]) -> Result<T> {
        Ok(serde_json::from_slice(&self.keys.decrypt(
            obj,
            bytes,
            self.keys.epoch(),
        )?)?)
    }
    async fn validate_format(&self) -> Result<()> {
        let format: Value = serde_json::from_slice(&self.transport.get_format().await?)?;
        if format["layout_version"] != 1
            || format["min_reader_version"] != 1
            || format["mailbox_id"] != self.keys.mailbox_id()
        {
            return Err(Invalid("unsupported format or wrong mailbox"));
        }
        Ok(())
    }

    async fn manifest(&self) -> Result<(Manifest, Option<String>)> {
        self.validate_format().await?;
        self.read_manifest().await
    }

    async fn read_manifest(&self) -> Result<(Manifest, Option<String>)> {
        let raw = self.transport.get_manifest().await?;
        let m: Manifest = self.open(Object::Manifest, &raw.bytes)?;
        if m.payload_version != 1
            || m.key_epoch != self.keys.epoch().get()
            || m.mailbox_id != self.keys.mailbox_id()
        {
            return Err(Invalid("manifest version or identity"));
        }
        for (id, d) in &m.devices {
            validate_device_id(id)?;
            if !matches!(d.status.as_str(), "active" | "revoked") {
                return Err(Invalid("unknown membership"));
            }
        }
        check_cursors(&m.latest_snapshot_cursors)?;
        Ok((m, raw.etag))
    }

    async fn latest(&self, m: &Manifest) -> Result<Snapshot> {
        let id = m
            .latest_snapshot_id
            .as_deref()
            .ok_or(Invalid("no snapshot"))?;
        validate_snapshot_id(id)?;
        let s: Snapshot = self.open(
            Object::Snapshot(id),
            &self.transport.get_snapshot(id).await?,
        )?;
        if s.payload_version != 1
            || s.snapshot_id != id
            || s.key_epoch != m.key_epoch
            || s.covered_cursors != m.latest_snapshot_cursors
        {
            return Err(Invalid("snapshot mismatch"));
        }
        validate_device_id(&s.created_by_device_id)?;
        sync::parse_clock(&s.hlc)?;
        for k in [
            "notes",
            "note_tombstones",
            "capture_contexts",
            "text_contexts",
            "note_memory",
            "note_links",
            "unresolved_conflicts",
            "history",
            "sync_tombstones",
            "text_context_aliases",
        ] {
            if !s.state[k].is_array() {
                return Err(Invalid("incomplete snapshot"));
            }
        }
        Ok(s)
    }
    fn add_blob_id(&self, context: &mut Value) -> Result<()> {
        if let Some(hash) = context["plaintext_sha256"].as_str() {
            let mut bytes = [0; 32];
            hex::decode_to_slice(hash, &mut bytes).map_err(|_| Invalid("image digest"))?;
            context["blob_id"] = hex::encode(self.keys.blob_id(&bytes)).into();
        }
        Ok(())
    }

    async fn export(&self) -> Result<Snapshot> {
        let mut tx = self.repo.pool().begin().await?;
        let (id, clock, cursors): (String, String, String) = sqlx::query_as(
            "SELECT device_id, printf('%013d:%04d:%s',wall_ms,counter,device_id), cursors
             FROM sync_state",
        )
        .fetch_one(&mut *tx)
        .await?;
        let json: String = sqlx::query_scalar(include_str!("export_snapshot.sql"))
            .fetch_one(&mut *tx)
            .await?;
        tx.commit().await?;
        let mut state: Value = serde_json::from_str(&json)?;
        for context in state["capture_contexts"]
            .as_array_mut()
            .ok_or(Invalid("missing contexts"))?
        {
            self.add_blob_id(context)?;
        }
        let now = Utc::now();
        let epoch = self.keys.epoch().get();
        Ok(Snapshot {
            payload_version: 1,
            snapshot_id: format!(
                "{epoch:08}-{:013}-{:08x}",
                now.timestamp_millis(),
                Uuid::new_v4().as_u128() as u32
            ),
            key_epoch: epoch,
            created_by_device_id: id,
            created_at: now.to_rfc3339_opts(SecondsFormat::Millis, true),
            covered_cursors: serde_json::from_str(&cursors)?,
            hlc: clock,
            state,
            previous_snapshot_id: None,
        })
    }

    pub async fn publish_snapshot(&self) -> Result<String> {
        self.publish_snapshot_if_due(std::time::Duration::ZERO)
            .await?
            .ok_or(Invalid("snapshot not due"))
    }

    /// Call from a paired client's sync cycle. No background worker runs while offline.
    pub async fn publish_snapshot_if_due(
        &self,
        interval: std::time::Duration,
    ) -> Result<Option<String>> {
        for _ in 0..4 {
            let (mut m, etag) = self.manifest().await?;
            let previous = if m.latest_snapshot_id.is_some() {
                let previous = self.latest(&m).await?;
                let created = chrono::DateTime::parse_from_rfc3339(&previous.created_at)
                    .map_err(|_| Invalid("snapshot timestamp"))?;
                if (Utc::now() - created.to_utc()).to_std().unwrap_or_default() < interval {
                    return Ok(None);
                }
                Some(previous)
            } else {
                None
            };
            let mut s = self.export().await?;
            m.active(&s.created_by_device_id)?;
            if m.latest_snapshot_cursors
                .iter()
                .any(|(id, n)| s.covered_cursors.get(id).copied().unwrap_or(0) < *n)
            {
                return Err(Invalid("snapshot would regress coverage"));
            }
            // Equal watermarks alone do not prove inclusion of pre-pairing notes
            // or operations captured before their first log upload.
            if let Some(previous) = previous {
                for (table, key) in [("notes", "note_id"), ("history", "op_id")] {
                    let ids: std::collections::BTreeSet<_> = s.state[table]
                        .as_array()
                        .ok_or(Invalid("missing snapshot state"))?
                        .iter()
                        .filter_map(|row| row[key].as_str())
                        .collect();
                    if previous.state[table]
                        .as_array()
                        .ok_or(Invalid("missing prior state"))?
                        .iter()
                        .any(|row| row[key].as_str().is_none_or(|id| !ids.contains(id)))
                    {
                        return Err(Invalid("snapshot would discard prior state"));
                    }
                }
            }
            s.previous_snapshot_id = m.latest_snapshot_id.take();
            let id = &s.snapshot_id;
            self.transport
                .put_snapshot(id, &self.seal(Object::Snapshot(id), &s)?)
                .await?;
            m.latest_snapshot_id = Some(id.clone());
            m.latest_snapshot_cursors = s.covered_cursors;
            m.manifest_seq = m
                .manifest_seq
                .checked_add(1)
                .ok_or(Invalid("manifest overflow"))?;
            match self
                .transport
                .put_manifest(&self.seal(Object::Manifest, &m)?, etag.as_deref())
                .await
            {
                Err(TransportError::PreconditionFailed { .. }) => continue,
                result => {
                    result?;
                    return Ok(Some(s.snapshot_id));
                }
            }
        }
        Err(Invalid("concurrent manifest updates"))
    }

    pub async fn restore_latest(&self) -> Result<Cursors> {
        let (m, _) = self.manifest().await?;
        let s = self.latest(&m).await?;
        self.restore(s, false).await
    }

    async fn restore(&self, s: Snapshot, pair: bool) -> Result<Cursors> {
        let mut tx = self.repo.begin_remote(Some(&s.hlc)).await?;
        let occupied: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM notes
                UNION ALL SELECT 1 FROM text_contexts
                UNION ALL SELECT 1 FROM sync_history
                UNION ALL SELECT 1 FROM sync_outbox
                UNION ALL SELECT 1 FROM sync_tombstones
                UNION ALL SELECT 1 FROM sync_state
                    WHERE cursors!='{}' OR applied_snapshot_id IS NOT NULL)",
        )
        .fetch_one(&mut *tx)
        .await?;
        if occupied {
            return Err(Invalid("restore requires an empty library"));
        }
        let state = serde_json::to_string(&s.state)?;
        for statement in include_str!("restore_snapshot.sql")
            .split(';')
            .filter(|s| !s.trim().is_empty())
        {
            sqlx::query(statement)
                .bind(&state)
                .execute(&mut *tx)
                .await?;
        }
        sqlx::query("DELETE FROM note_search")
            .execute(&mut *tx)
            .await?;
        let live: Vec<(String, String)> = sqlx::query_as("SELECT id,body FROM live_notes")
            .fetch_all(&mut *tx)
            .await?;
        for (id, body) in live {
            upsert_note_search_index(&mut tx, &id, &body).await?;
        }
        sqlx::query("UPDATE sync_state SET cursors=?,applied_snapshot_id=?")
            .bind(serde_json::to_string(&s.covered_cursors)?)
            .bind(s.snapshot_id)
            .execute(&mut *tx)
            .await?;
        if pair {
            sqlx::query("UPDATE sync_state SET mailbox_id=?,key_epoch=?,enabled=1")
                .bind(self.keys.mailbox_id())
                .bind(self.keys.epoch().get())
                .execute(&mut *tx)
                .await?;
        }
        sync::commit_remote(tx).await?;
        Ok(s.covered_cursors)
    }
    pub async fn publish_ack(&self) -> Result<()> {
        let (m, _) = self.manifest().await?;
        let (id, applied_snapshot_id, json): (String, Option<String>, String) =
            sqlx::query_as("SELECT device_id,applied_snapshot_id,cursors FROM sync_state")
                .fetch_one(self.repo.pool())
                .await?;
        m.active(&id)?;
        let mut cursors: Cursors = serde_json::from_str(&json)?;
        for peer in m.devices.keys() {
            cursors.entry(peer.clone()).or_default();
        }
        let ack = Ack {
            payload_version: 1,
            device_id: id.clone(),
            updated_at: Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true),
            applied_snapshot_id,
            cursors,
        };
        self.transport
            .put_ack(&id, &self.seal(Object::Ack(device(&id)?), &ack)?)
            .await?;
        Ok(())
    }

    pub async fn active_acks(&self) -> Result<BTreeMap<String, Option<Ack>>> {
        self.acks(&self.manifest().await?.0).await
    }
    async fn acks(&self, m: &Manifest) -> Result<BTreeMap<String, Option<Ack>>> {
        let mut acks = BTreeMap::new();
        for (id, d) in &m.devices {
            if d.status != "active" {
                continue;
            }
            let ack = match self.transport.get_ack(id).await {
                Err(TransportError::NotFound(_)) => None,
                raw => {
                    let ack: Ack = self.open(Object::Ack(device(id)?), &raw?)?;
                    if ack.payload_version != 1 || ack.device_id != *id {
                        return Err(Invalid("ack mismatch"));
                    }
                    check_cursors(&ack.cursors)?;
                    Some(ack)
                }
            };
            acks.insert(id.clone(), ack);
        }
        Ok(acks)
    }

    /// Only the local writer can trim this log. Missing readers contribute zero.
    pub async fn trim_log(&self) -> Result<usize> {
        self.trim(false).await
    }

    async fn trim(&self, require_both: bool) -> Result<usize> {
        let id = self.repo.sync_clock().await?.2;
        let (m, _) = self.manifest().await?;
        m.active(&id)?;
        let acknowledged = self
            .acks(&m)
            .await?
            .values()
            .map(|a| {
                a.as_ref()
                    .and_then(|a| a.cursors.get(&id))
                    .copied()
                    .unwrap_or(0)
            })
            .min()
            .unwrap_or(0);
        let covered = if m.latest_snapshot_id.is_some() {
            self.latest(&m)
                .await?
                .covered_cursors
                .get(&id)
                .copied()
                .unwrap_or(0)
        } else {
            0
        };
        let mut seqs = self.transport.list_log_items(&id, 0, None).await?;
        let limit = if require_both {
            acknowledged.min(covered)
        } else {
            acknowledged.max(covered)
        };
        seqs.retain(|&s| s > 0 && s <= limit);
        if !seqs.is_empty() {
            if self.manifest().await?.0.manifest_seq != m.manifest_seq {
                return Err(Invalid("manifest changed during trim"));
            }
            self.transport.delete_log_items(&id, &seqs).await?;
        }
        Ok(seqs.len())
    }

    /// Follow published ancestry only. Never collect a concurrent writer's staged object.
    pub async fn compact_snapshots(&self) -> Result<usize> {
        let (m, _) = self.manifest().await?;
        m.active(&self.repo.sync_clock().await?.2)?;
        let latest = self.latest(&m).await?;
        let Some(previous) = latest.previous_snapshot_id else {
            return Ok(0);
        };
        let mut next = Some(previous.clone());
        let mut obsolete = Vec::new();
        while let Some(id) = next {
            validate_snapshot_id(&id)?;
            if id == latest.snapshot_id || obsolete.contains(&id) {
                return Err(Invalid("snapshot cycle"));
            }
            let raw = match self.transport.get_snapshot(&id).await {
                Err(TransportError::NotFound(_)) => break,
                r => r?,
            };
            let ancestor: Snapshot = self.open(Object::Snapshot(&id), &raw)?;
            if ancestor.snapshot_id != id
                || ancestor.payload_version != 1
                || ancestor.key_epoch != m.key_epoch
                || ancestor
                    .covered_cursors
                    .iter()
                    .any(|(peer, n)| latest.covered_cursors.get(peer).copied().unwrap_or(0) < *n)
            {
                return Err(Invalid("invalid snapshot ancestry"));
            }
            next = ancestor.previous_snapshot_id;
            if next.as_ref() == Some(&previous) {
                return Err(Invalid("snapshot cycle"));
            }
            if id != previous {
                obsolete.push(id);
            }
        }
        if self.manifest().await?.0.manifest_seq != m.manifest_seq {
            return Err(Invalid("manifest changed during compaction"));
        }
        for id in obsolete.iter().rev() {
            self.transport.delete_snapshot(id).await?;
        }
        Ok(obsolete.len())
    }
}

impl Mailbox<'_> {
    /// Authenticate the exact requested coordinates before advancing durable progress.
    pub async fn apply_log_item(&self, peer: &str, seq: u64) -> Result<()> {
        #[derive(Deserialize)]
        struct LogItem {
            payload_version: u32,
            device_id: String,
            seq: u64,
            ops: Vec<Operation>,
        }
        let object = Object::LogItem {
            device: device(peer)?,
            seq: seq.try_into().map_err(|_| Invalid("zero log sequence"))?,
        };
        self.manifest().await?.0.active(peer)?;
        let item: LogItem = self.open(object, &self.transport.get_log_item(peer, seq).await?)?;
        if item.payload_version != 1 || item.device_id != peer || item.seq != seq {
            return Err(Invalid("log coordinates or version"));
        }
        self.repo.apply_log_batch(peer, seq, &item.ops).await
    }
}

#[cfg(test)]
mod tests;
