//! Deterministic projection of authenticated mailbox operations.
use super::{
    repository::{NoteRepository, upsert_note_search_index},
    sync,
};
use crate::error::{CoreError, CoreResult};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use similar::{DiffTag, TextDiff};
use sqlx::{Sqlite, Transaction};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Operation {
    pub op_id: String,
    pub hlc: String,
    pub kind: String,
    pub critical: bool,
    pub data: Value,
}

// Use Unicode scalar offsets so separate edits within one line can commute.
fn merge_body(base: &str, left: &str, right: &str) -> Option<String> {
    if left == right || right == base {
        return Some(left.into());
    }
    if left == base {
        return Some(right.into());
    }
    let mut edits = Vec::new();
    for side in [left, right] {
        let chars: Vec<_> = side.chars().collect();
        let diff = TextDiff::from_chars(base, side);
        for op in diff.ops() {
            if op.tag() != DiffTag::Equal {
                let range = op.old_range();
                edits.push((
                    range.start,
                    range.end,
                    chars[op.new_range()].iter().collect::<String>(),
                ));
            }
        }
    }
    edits.sort();
    edits.dedup();
    let original: Vec<_> = base.chars().collect();
    let mut result = String::new();
    let mut cursor = 0;
    let mut insertion = None;
    for (start, end, text) in edits {
        if start < cursor || (start == end && insertion == Some(start)) {
            return None;
        }
        result.extend(&original[cursor..start]);
        result.push_str(&text);
        insertion = (start == end).then_some(start);
        cursor = end;
    }
    result.extend(&original[cursor..]);
    Some(result)
}

impl NoteRepository {
    /// Apply a batch atomically. Missing parents are retried on subsequent deliveries.
    pub async fn apply_remote_operations(&self, ops: &[Operation]) -> CoreResult<()> {
        let mut tx = self.begin_remote(None).await?;
        let mut newest = None;
        let mut changed_notes = std::collections::BTreeSet::new();
        for op in ops {
            match op.kind.as_str() {
                "note_upsert" | "note_delete" | "context_upsert" | "context_delete"
                | "tag_upsert" | "tag_rename" | "tag_delete" | "note_link_upsert"
                | "note_link_delete" | "note_memory_review" => (),
                _ if !op.critical => continue,
                _ => {
                    return Err(CoreError::Invalid(format!(
                        "unsupported operation {}",
                        op.kind
                    )));
                }
            }
            let clock = sync::parse_clock(&op.hlc)?;
            let inserted = sqlx::query(
                "INSERT INTO sync_history(op_id,hlc,kind,data) VALUES(?,?,?,?)
                 ON CONFLICT(op_id) DO NOTHING",
            )
            .bind(&op.op_id)
            .bind(&op.hlc)
            .bind(&op.kind)
            .bind(op.data.to_string())
            .execute(&mut *tx)
            .await?;
            if inserted.rows_affected() > 0 {
                newest = newest.max(Some(clock));
                if op.kind == "note_upsert" {
                    changed_notes.insert(
                        op.data["note_id"]
                            .as_str()
                            .ok_or_else(|| CoreError::Invalid("missing note id".into()))?,
                    );
                }
            }
        }
        if let Some((wall, counter)) = newest {
            sqlx::query(
                "UPDATE sync_state SET wall_ms=?1,counter=?2 WHERE (wall_ms,counter)<(?1,?2)",
            )
            .bind(wall)
            .bind(counter)
            .execute(&mut *tx)
            .await?;
            sqlx::query("INSERT INTO sync_tick DEFAULT VALUES")
                .execute(&mut *tx)
                .await?;
            for id in changed_notes {
                project_note(&mut tx, id).await?;
            }
            sqlx::raw_sql(include_str!("project_items.sql"))
                .execute(&mut *tx)
                .await?;
            let live: Vec<(String, String)> = sqlx::query_as("SELECT id,body FROM live_notes")
                .fetch_all(&mut *tx)
                .await?;
            for (id, body) in live {
                upsert_note_search_index(&mut tx, &id, &body).await?;
            }
        }
        sync::commit_remote(tx).await
    }
}

async fn project_note(tx: &mut Transaction<'_, Sqlite>, id: &str) -> CoreResult<()> {
    // Replay patches against their recorded ancestors, never against arrival order.
    let rows: Vec<(String, String)> = sqlx::query_as(
        "SELECT op_id,data FROM sync_history WHERE entity_id=? AND kind='note_upsert'
         ORDER BY hlc,op_id",
    )
    .bind(id)
    .fetch_all(&mut **tx)
    .await?;
    sqlx::query("DELETE FROM note_conflicts WHERE note_id=? AND resolved_at IS NULL")
        .bind(id)
        .execute(&mut **tx)
        .await?;
    let mut iter = rows.into_iter().peekable();
    let mut body = None;
    while let Some((op, data)) = iter.next() {
        let value: Value =
            serde_json::from_str(&data).map_err(|e| CoreError::Invalid(e.to_string()))?;
        let incoming = value["body"]
            .as_str()
            .ok_or_else(|| CoreError::Invalid("missing body".into()))?;
        let base = value["base_body"].as_str();
        let current = body
            .take()
            .unwrap_or_else(|| base.unwrap_or(incoming).to_owned());
        let merged = match base {
            Some(base) => merge_body(base, &current, incoming),
            // Legacy operations have no reliable ancestor.
            None => (current == incoming).then(|| incoming.to_owned()),
        };
        if merged.is_none() {
            sqlx::query("INSERT INTO note_conflicts(op_id,note_id,base_body,current_body,incoming_body) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING")
                .bind(op).bind(id).bind(base).bind(&current).bind(incoming).execute(&mut **tx).await?;
        }
        let result = merged.unwrap_or_else(|| incoming.to_owned());
        if iter.peek().is_some() {
            body = Some(result);
            continue;
        }
        let hash = if result == incoming {
            value["content_hash"].as_str().map(str::to_owned)
        } else {
            None
        }
        .unwrap_or_else(|| format!("{:x}", Sha256::digest(result.as_bytes())));
        sqlx::query("INSERT INTO notes(id,body,content_hash,analysis_status,created_at,updated_at,reviewed_at,last_opened_at)
        VALUES(?1,?2,?3,'not_requested',?4->>'created_at',?4->>'updated_at',?4->>'reviewed_at',?4->>'last_opened_at')
        ON CONFLICT(id) DO UPDATE SET body=excluded.body,content_hash=excluded.content_hash,
        created_at=excluded.created_at,updated_at=excluded.updated_at,reviewed_at=excluded.reviewed_at,last_opened_at=excluded.last_opened_at")
        .bind(id).bind(result).bind(hash).bind(data).execute(&mut **tx).await?;
    }
    Ok(())
}

#[cfg(test)]
mod tests;
