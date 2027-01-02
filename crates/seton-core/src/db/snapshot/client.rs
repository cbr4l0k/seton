//! Explicit, caller-scheduled sync. No network activity until sync() is called.
use super::*;
use serde_json::json;
use std::{collections::BTreeSet, time::Duration};

#[derive(Debug, Serialize)]
pub struct SyncSummary {
    /// Counts are log items, not individual operations.
    pub pushed: usize,
    pub pulled: usize,
    /// Unresolved conflicts after this cycle.
    pub conflicts: usize,
    pub trimmed: usize,
    pub last_sync: String,
}

pub struct SyncClient<'a, T: Transport> {
    repo: &'a NoteRepository,
    keys: &'a MailboxKeys,
    transport: &'a T,
    pub snapshot_interval: Duration,
}

impl<'a, T: Transport> SyncClient<'a, T> {
    pub fn new(repo: &'a NoteRepository, keys: &'a MailboxKeys, transport: &'a T) -> Self {
        Self {
            repo,
            keys,
            transport,
            snapshot_interval: Duration::from_secs(86400),
        }
    }

    /// Pair on first use. Call again after transient errors, including lost upload replies.
    pub async fn sync(&self) -> Result<SyncSummary> {
        let mailbox = Mailbox {
            repo: self.repo,
            keys: self.keys,
            transport: self.transport,
        };
        let id = self.repo.sync_clock().await?.2;
        let manifest = mailbox.join(&id).await?;
        let mut pushed = 0;
        while let Some((seq, bytes)) = mailbox.stage(&id).await? {
            self.transport.put_log_item(&id, seq, &bytes).await?;
            mailbox.finish(&id, seq).await?;
            pushed += 1;
        }
        let cursors = self.repo.sync_cursors().await?;
        let mut peers: BTreeSet<_> = self.transport.list_devices().await?.into_iter().collect();
        peers.extend(manifest.devices.keys().cloned());
        let mut pulled = 0;
        for peer in peers {
            if peer == id || manifest.active(&peer).is_err() {
                continue;
            }
            let after = cursors.get(&peer).copied().unwrap_or_default();
            let items: BTreeSet<_> = self
                .transport
                .list_log_items(&peer, after, None)
                .await?
                .into_iter()
                .collect();
            let mut last = after;
            for seq in items {
                mailbox.apply_log_item(&peer, seq).await?;
                last = seq;
                pulled += 1;
            }
            if last
                < manifest
                    .latest_snapshot_cursors
                    .get(&peer)
                    .copied()
                    .unwrap_or_default()
            {
                return Err(Invalid("missing peer log history"));
            }
        }
        mailbox.publish_ack().await?;
        // A foreground sync should not download the entire library to check
        // retention. Persist the schedule only after all maintenance succeeds.
        let maintained: Option<i64> = sqlx::query_scalar("SELECT maintained_at FROM sync_state")
            .fetch_one(self.repo.pool())
            .await?;
        let timestamp = Utc::now().timestamp_millis();
        let trimmed = if maintained.is_none_or(|last| {
            last > timestamp
                || Duration::from_millis(timestamp.abs_diff(last)) >= self.snapshot_interval
        }) {
            mailbox
                .publish_snapshot_if_due(self.snapshot_interval)
                .await?;
            // Keep replay available to both offline members and future joiners.
            let trimmed = mailbox.trim(true).await?;
            mailbox.compact_snapshots().await?;
            sqlx::query("UPDATE sync_state SET maintained_at=?")
                .bind(timestamp)
                .execute(self.repo.pool())
                .await?;
            trimmed
        } else {
            0
        };
        let conflicts: i64 =
            sqlx::query_scalar("SELECT count(*) FROM note_conflicts WHERE resolved_at IS NULL")
                .fetch_one(self.repo.pool())
                .await?;
        Ok(SyncSummary {
            pushed,
            pulled,
            conflicts: conflicts as usize,
            trimmed,
            last_sync: now(),
        })
    }
}

fn now() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true)
}

impl Mailbox<'_> {
    async fn join(&self, id: &str) -> Result<Manifest> {
        let mailbox = self.keys.mailbox_id();
        let epoch = self.keys.epoch().get();
        let (bound, known): (Option<String>, Option<u32>) =
            sqlx::query_as("SELECT mailbox_id,key_epoch FROM sync_state")
                .fetch_one(self.repo.pool())
                .await?;
        if bound.as_ref().is_some_and(|v| v != &mailbox) || known.is_some_and(|v| v != epoch) {
            return Err(Invalid("database paired to another mailbox or epoch"));
        }
        match self.validate_format().await {
            Err(SnapshotError::Transport(TransportError::NotFound(_))) if bound.is_none() => {
                self.transport
                    .put_format(&serde_json::to_vec(
                        &json!({"layout_version":1,"min_reader_version":1,"mailbox_id":mailbox}),
                    )?)
                    .await?;
            }
            result => result?,
        }
        let mut restored = false;
        for _ in 0..4 {
            let (mut m, etag) = match self.read_manifest().await {
                Err(SnapshotError::Transport(TransportError::NotFound(_))) if bound.is_none() => {
                    // Expose the initial library and first membership together. Capture
                    // subsequent saves in the outbox even if publication is interrupted.
                    self.repo.set_sync_enabled(true).await?;
                    let s = self.export().await?;
                    self.transport
                        .put_snapshot(
                            &s.snapshot_id,
                            &self.seal(Object::Snapshot(&s.snapshot_id), &s)?,
                        )
                        .await?;
                    (
                        Manifest {
                            payload_version: 1,
                            mailbox_id: mailbox.clone(),
                            key_epoch: epoch,
                            manifest_seq: 0,
                            latest_snapshot_id: Some(s.snapshot_id),
                            latest_snapshot_cursors: s.covered_cursors,
                            devices: BTreeMap::new(),
                            extra: BTreeMap::new(),
                        },
                        None,
                    )
                }
                r => r?,
            };
            let existing = m.devices.contains_key(id);
            if existing {
                m.active(id)?;
            }
            if bound.is_none() && !restored && m.manifest_seq > 0 && m.latest_snapshot_id.is_some()
            {
                let snapshot = self.latest(&m).await?;
                if snapshot.created_by_device_id != id {
                    self.restore(snapshot, true).await?;
                    restored = true;
                }
            }
            if !existing {
                m.devices.insert(
                    id.into(),
                    Device {
                        status: "active".into(),
                        extra: BTreeMap::from([
                            ("joined_at".into(), now().into()),
                            ("revoked_at".into(), Value::Null),
                        ]),
                    },
                );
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
                    r => {
                        r?;
                    }
                }
            }
            if bound.is_none() && !restored {
                sqlx::query("UPDATE sync_state SET mailbox_id=?,key_epoch=?,enabled=1")
                    .bind(&mailbox)
                    .bind(epoch)
                    .execute(self.repo.pool())
                    .await?;
            }
            return Ok(m);
        }
        Err(Invalid("concurrent manifest updates"))
    }

    async fn stage(&self, id: &str) -> Result<Option<(u64, Vec<u8>)>> {
        let mut tx = self.repo.pool().begin_with("BEGIN IMMEDIATE").await?;
        let pending: Option<(String, Vec<u8>)> =
            sqlx::query_as("SELECT seq,envelope FROM sync_upload")
                .fetch_optional(&mut *tx)
                .await?;
        if let Some((seq, bytes)) = pending {
            tx.commit().await?;
            return Ok(Some((
                seq.parse().map_err(|_| Invalid("pending sequence"))?,
                bytes,
            )));
        }
        let rows: Vec<(i64, String, String, String, bool, String)> = sqlx::query_as(
            "SELECT id,op_id,hlc,kind,critical,data FROM sync_outbox ORDER BY id LIMIT 128",
        )
        .fetch_all(&mut *tx)
        .await?;
        let Some(through) = rows.last().map(|r| r.0) else {
            tx.commit().await?;
            return Ok(None);
        };
        let mut ops = Vec::new();
        for (_, op_id, hlc, kind, critical, data) in rows {
            let mut data: Value = serde_json::from_str(&data)?;
            self.add_blob_id(&mut data)?;
            ops.push(Operation {
                op_id,
                hlc,
                kind,
                critical,
                data,
            });
        }
        let json: String = sqlx::query_scalar("SELECT cursors FROM sync_state")
            .fetch_one(&mut *tx)
            .await?;
        let cursors: Cursors = serde_json::from_str(&json)?;
        let seq = cursors
            .get(id)
            .copied()
            .unwrap_or_default()
            .checked_add(1)
            .ok_or(Invalid("sequence overflow"))?;
        let bytes = self.seal(
            Object::LogItem {
                device: device(id)?,
                seq: seq.try_into().unwrap(),
            },
            &json!({"payload_version":1,"device_id":id,"seq":seq,"created_at":now(),"ops":ops}),
        )?;
        sqlx::query("INSERT INTO sync_upload VALUES(1,?,?,?)")
            .bind(seq.to_string())
            .bind(through)
            .bind(&bytes)
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        Ok(Some((seq, bytes)))
    }

    async fn finish(&self, id: &str, seq: u64) -> Result<()> {
        let mut tx = self.repo.pool().begin_with("BEGIN IMMEDIATE").await?;
        let through: i64 =
            sqlx::query_scalar("DELETE FROM sync_upload WHERE seq=? RETURNING through_id")
                .bind(seq.to_string())
                .fetch_one(&mut *tx)
                .await?;
        sqlx::query("DELETE FROM sync_outbox WHERE id<=?")
            .bind(through)
            .execute(&mut *tx)
            .await?;
        let raw: String = sqlx::query_scalar("SELECT cursors FROM sync_state")
            .fetch_one(&mut *tx)
            .await?;
        let mut cursors: Cursors = serde_json::from_str(&raw)?;
        cursors.insert(id.into(), seq);
        sqlx::query("UPDATE sync_state SET cursors=?")
            .bind(serde_json::to_string(&cursors)?)
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        Ok(())
    }
}
