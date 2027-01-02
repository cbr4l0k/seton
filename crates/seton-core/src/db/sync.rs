use sqlx::{Sqlite, Transaction};
use uuid::{Uuid, Variant, Version};

use super::repository::NoteRepository;
use crate::error::{CoreError, CoreResult};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SyncLocalStatus {
    pub enabled: bool,
    pub device_id: String,
    pub mailbox_id: Option<String>,
    pub key_epoch: Option<u32>,
    pub pending_outbox_count: u64,
    pub unresolved_conflict_count: u64,
}

impl NoteRepository {
    /// Controls future enqueues only. Pairing bootstraps earlier edits by snapshot.
    /// Pausing leaves any already pending operations intact.
    pub async fn set_sync_enabled(&self, enabled: bool) -> CoreResult<()> {
        sqlx::query("UPDATE sync_state SET enabled = ?")
            .bind(enabled)
            .execute(self.pool())
            .await?;
        Ok(())
    }

    pub async fn sync_clock(&self) -> CoreResult<(i64, i64, String)> {
        Ok(
            sqlx::query_as("SELECT wall_ms, counter, device_id FROM sync_state")
                .fetch_one(self.pool())
                .await?,
        )
    }

    pub async fn sync_local_status(&self) -> CoreResult<SyncLocalStatus> {
        let (enabled, device_id, mailbox_id, key_epoch): (
            bool,
            String,
            Option<String>,
            Option<i64>,
        ) = sqlx::query_as("SELECT enabled, device_id, mailbox_id, key_epoch FROM sync_state")
            .fetch_one(self.pool())
            .await?;
        let pending_outbox_count: i64 = sqlx::query_scalar("SELECT count(*) FROM sync_outbox")
            .fetch_one(self.pool())
            .await?;
        let unresolved_conflict_count: i64 =
            sqlx::query_scalar("SELECT count(*) FROM note_conflicts WHERE resolved_at IS NULL")
                .fetch_one(self.pool())
                .await?;
        Ok(SyncLocalStatus {
            enabled,
            device_id,
            mailbox_id,
            key_epoch: key_epoch.and_then(|v| u32::try_from(v).ok()),
            pending_outbox_count: pending_outbox_count.max(0) as u64,
            unresolved_conflict_count: unresolved_conflict_count.max(0) as u64,
        })
    }

    /// Disables sync and clears local mailbox binding, cursors, staged uploads, and outbox.
    /// Local notes and tags remain untouched.
    pub async fn unpair_sync(&self) -> CoreResult<()> {
        let mut tx = self.pool().begin_with("BEGIN IMMEDIATE").await?;
        sqlx::query(
            "UPDATE sync_state
             SET enabled = 0,
                 mailbox_id = NULL,
                 key_epoch = NULL,
                 maintained_at = NULL,
                 cursors = '{}',
                 applied_snapshot_id = NULL",
        )
        .execute(&mut *tx)
        .await?;
        sqlx::query("DELETE FROM sync_upload")
            .execute(&mut *tx)
            .await?;
        sqlx::query("DELETE FROM sync_outbox")
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        Ok(())
    }

    // BEGIN IMMEDIATE serializes writers. The suppression flag never commits as
    // true, even on an early error (dropping the transaction rolls it back).
    pub(super) async fn begin_remote(
        &self,
        hlc: Option<&str>,
    ) -> CoreResult<Transaction<'static, Sqlite>> {
        let mut tx = self.pool().begin_with("BEGIN IMMEDIATE").await?;
        if let Some(hlc) = hlc {
            let (wall, counter) = parse_clock(hlc)?;
            // Take the lexicographic maximum before the same tick used by local writes.
            sqlx::query(
                "UPDATE sync_state SET wall_ms = ?1, counter = ?2
                         WHERE (wall_ms, counter) < (?1, ?2)",
            )
            .bind(wall)
            .bind(counter)
            .execute(&mut *tx)
            .await?;
            sqlx::query("INSERT INTO sync_tick DEFAULT VALUES")
                .execute(&mut *tx)
                .await?;
        }
        sqlx::query("UPDATE sync_state SET applying_remote = 1")
            .execute(&mut *tx)
            .await?;
        Ok(tx)
    }
}

pub(super) async fn commit_remote(mut tx: Transaction<'_, Sqlite>) -> CoreResult<()> {
    sqlx::query("UPDATE sync_state SET applying_remote = 0")
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(())
}

pub(super) fn parse_clock(value: &str) -> CoreResult<(i64, i64)> {
    let invalid = || CoreError::Invalid("invalid mailbox HLC".into());
    let mut parts = value.split(':');
    let wall = parts.next().ok_or_else(invalid)?;
    let counter = parts.next().ok_or_else(invalid)?;
    let device = parts.next().ok_or_else(invalid)?;
    let id = Uuid::parse_str(device).map_err(|_| invalid())?;
    if parts.next().is_some()
        || wall.len() != 13
        || counter.len() != 4
        || !wall
            .bytes()
            .chain(counter.bytes())
            .all(|b| b.is_ascii_digit())
        || id.get_version() != Some(Version::Random)
        || id.get_variant() != Variant::RFC4122
        || id.to_string() != device
    {
        return Err(invalid());
    }
    Ok((
        wall.parse().map_err(|_| invalid())?,
        counter.parse().map_err(|_| invalid())?,
    ))
}
