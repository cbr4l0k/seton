use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::ffi::OsStr;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use chrono::{DateTime, Days, NaiveDate, TimeZone, Utc};
use sha2::{Digest, Sha256};
use sqlx::{QueryBuilder, Sqlite, SqlitePool};
use uuid::Uuid;

use crate::domain::capture_context::{
    CaptureContext, CaptureContextInput, CaptureContextKind, SourceCapture,
};
use crate::domain::note::{
    DayCounts, DayNotes, EditableTextContext, HighlightedText, KnownTextContext, MatchedTag,
    NoteDetail, NoteSearchResult, RecentNote, ReviewNotes, TextContextRelationship,
    TextContextSuggestionData, UrlLabelLookup,
};
use crate::error::{CoreError, CoreResult};
use crate::logic::format::preview_text;
use crate::logic::memory::{MemoryState, is_note_due_for_recall};
use crate::logic::resonance::{ResonantEcho, extract_echo_keywords};
use crate::logic::highlight::{
    HIGHLIGHT_END_STR, HIGHLIGHT_START, HIGHLIGHT_START_STR, parse_highlighted_text,
    strip_highlight_sentinels,
};
use crate::paths::AppPaths;
#[cfg(feature = "url-title-worker")]
use crate::url_titles::fetcher::HttpUrlTitleFetcher;
use crate::url_titles::fetcher::{UrlTitleFetchResult, UrlTitleFetcher};

const CALENDAR_COUNT_CANDIDATES_SQL: &str = "SELECT created_at
 FROM live_notes AS notes
 WHERE (CASE
            WHEN created_at GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]*'
            THEN unixepoch(UPPER(created_at))
        END) >= ?1
   AND (CASE
            WHEN created_at GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]*'
            THEN unixepoch(UPPER(created_at))
        END) < ?2";

const CALENDAR_DAY_CANDIDATES_SQL: &str = "SELECT id, created_at
 FROM live_notes AS notes
 WHERE (CASE
            WHEN created_at GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]*'
            THEN unixepoch(UPPER(created_at))
        END) >= ?1
   AND (CASE
            WHEN created_at GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]*'
            THEN unixepoch(UPPER(created_at))
        END) < ?2";

#[derive(Clone)]
pub struct NoteRepository {
    pool: SqlitePool,
    paths: AppPaths,
    url_title_fetcher: Option<Arc<dyn UrlTitleFetcher>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SaveNoteInput {
    pub note_id: Option<String>,
    pub body: String,
    pub capture_contexts: Vec<CaptureContextInput>,
    pub known_tags: Option<Vec<String>>,
}

/// Replicated note fields. Local open history and analysis state stay on device.
#[derive(Clone, Debug, PartialEq, Eq, sqlx::FromRow)]
pub struct SyncNote {
    pub id: String,
    pub body: String,
    pub content_hash: String,
    pub reviewed_at: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub deleted_at: Option<String>,
}

/// Replicated shared tag (`text_contexts`) state for sync (`#93`).
#[derive(Clone, Debug, PartialEq, Eq, sqlx::FromRow, serde::Serialize, serde::Deserialize)]
pub struct SyncTag {
    pub id: String,
    pub label: String,
    pub normalized_label: String,
    pub created_at: String,
    pub updated_at: String,
    pub updated_by_device_id: String,
}

/// Remote tag deletion event (`tag_delete` in docs/sync-mailbox-spec.md §3.2).
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct SyncTagDelete {
    pub id: String,
    pub deleted_at: String,
    pub device_id: String,
}

/// Outcome of applying a remote tag upsert, rename, or delete.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TagReconcileOutcome {
    /// Tag was inserted or updated in place under its own ID.
    Applied { canonical_id: String, label: String },
    /// Two tags shared the same `normalized_label` and converged deterministically
    /// onto `canonical_id` (`merged_from_id` was remapped).
    Merged {
        canonical_id: String,
        merged_from_id: String,
        label: String,
    },
    /// Tag was deleted and detached from all notes.
    Deleted { id: String },
    /// Incoming operation lost the deterministic tie-breaker.
    Ignored,
}

/// Result of migrating legacy UUID-named managed images to content-hashed storage.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ImageMigrationReport {
    /// Legacy rows updated with `image_sha256` and content-hashed `managed_path`.
    pub migrated: usize,
    /// Legacy rows that deduplicated onto an already-present content-hashed file.
    pub deduplicated: usize,
    /// Legacy rows whose file was missing or outside managed storage (left untouched).
    pub skipped_missing: usize,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProcessedUrlTitleJob {
    pub url: String,
    pub display_label: Option<String>,
    pub status: String,
}

impl NoteRepository {
    pub fn new(pool: SqlitePool, paths: AppPaths) -> Self {
        Self {
            pool,
            paths,
            #[cfg(feature = "url-title-worker")]
            url_title_fetcher: Some(Arc::new(HttpUrlTitleFetcher::default())),
            #[cfg(not(feature = "url-title-worker"))]
            url_title_fetcher: None,
        }
    }

    pub fn new_with_url_title_fetcher(
        pool: SqlitePool,
        paths: AppPaths,
        url_title_fetcher: Arc<dyn UrlTitleFetcher>,
    ) -> Self {
        Self {
            pool,
            paths,
            url_title_fetcher: Some(url_title_fetcher),
        }
    }

    pub fn pool(&self) -> &SqlitePool {
        &self.pool
    }

    pub fn paths(&self) -> &AppPaths {
        &self.paths
    }

    /// Migrates any legacy managed images (rows with `managed_path` but NULL `image_sha256`)
    /// to content-hashed storage (`<images_dir>/<sha256>.<ext>`), deduplicating identical bytes
    /// and cleaning up unreferenced legacy files. Safe and idempotent to call multiple times.
    pub async fn migrate_legacy_managed_images(&self) -> CoreResult<ImageMigrationReport> {
        migrate_legacy_managed_images_on_pool(&self.pool, &self.paths).await
    }

    async fn begin_immediate(&self) -> CoreResult<sqlx::Transaction<'static, Sqlite>> {
        Ok(self.pool.begin_with("BEGIN IMMEDIATE").await?)
    }

    /// Reads SQLite's per-connection `PRAGMA data_version`, which increments
    /// whenever another connection commits to the database file.
    pub async fn data_version(&self) -> CoreResult<i64> {
        let version: i64 = sqlx::query_scalar("PRAGMA data_version")
            .fetch_one(&self.pool)
            .await?;
        Ok(version)
    }

    pub async fn count_unreviewed_notes(&self) -> CoreResult<u32> {
        let total: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM live_notes AS notes WHERE reviewed_at IS NULL",
        )
        .fetch_one(&self.pool)
        .await?;
        Ok(u32::try_from(total).unwrap_or(u32::MAX))
    }

    /// Recovers any URL title jobs left `in_progress` by an unclean shutdown.
    pub async fn recover_stuck_url_title_jobs(&self) -> CoreResult<u64> {
        let result = sqlx::query(
            "UPDATE url_title_jobs
             SET status = 'pending', started_at = NULL, updated_at = ?
             WHERE status = 'in_progress'",
        )
        .bind(now_timestamp())
        .execute(&self.pool)
        .await?;

        Ok(result.rows_affected())
    }

    pub async fn save_note(&self, input: SaveNoteInput) -> CoreResult<NoteDetail> {
        let body = input.body.trim();
        for context in &input.capture_contexts {
            match context {
                CaptureContextInput::Source(source) => {
                    if source.media_position_ms.is_some_and(|ms| ms < 0)
                        || ![
                            &source.quote,
                            &source.label,
                            &source.uri,
                            &source.media_artist,
                        ]
                        .into_iter()
                        .flatten()
                        .any(|s| !s.trim().is_empty())
                    {
                        return Err(CoreError::Invalid("invalid capture source".into()));
                    }
                }
                CaptureContextInput::Url { url, .. } if url.trim().is_empty() => {
                    return Err(CoreError::Invalid("missing URL".into()));
                }
                _ => {}
            }
        }
        if body.is_empty()
            && input
                .capture_contexts
                .iter()
                .all(|c| matches!(c, CaptureContextInput::Text { .. }))
        {
            return Err(CoreError::Invalid("note body cannot be empty".into()));
        }

        let note_id = input
            .note_id
            .clone()
            .unwrap_or_else(|| Uuid::new_v4().to_string());
        let now = now_timestamp();

        let mut tx = self.begin_immediate().await?;
        let existing_note: Option<(String, Option<String>, bool)> = sqlx::query_as(
            "SELECT body, reviewed_at, deleted_at IS NOT NULL FROM notes WHERE id = ?",
        )
        .bind(&note_id)
        .fetch_optional(&mut *tx)
        .await?;

        if matches!(existing_note, Some((_, _, true))) {
            return Err(CoreError::NotFound("note was deleted".into()));
        }
        let mut effective_contexts = input.capture_contexts.clone();
        let mut existing_contexts = load_note_capture_contexts_with(&mut *tx, &note_id).await?;
        let existing_state = if let Some((existing_body, existing_reviewed_at, _)) = existing_note {
            let existing_non_text_sig = non_text_content_signature(&existing_contexts);

            if let Some(known_tags) = &input.known_tags {
                let known_norm: HashSet<String> = known_tags
                    .iter()
                    .filter_map(|tag| normalized_text_label(Some(tag)).map(|(_, norm)| norm))
                    .collect();
                let mut input_norm: HashSet<String> = effective_contexts
                    .iter()
                    .filter_map(|ctx| match ctx {
                        CaptureContextInput::Text { text } => {
                            normalized_text_label(Some(text)).map(|(_, norm)| norm)
                        }
                        _ => None,
                    })
                    .collect();

                for ctx in &existing_contexts {
                    if !matches!(ctx.kind, CaptureContextKind::Text) {
                        continue;
                    }
                    let Some((label, norm)) = normalized_text_label(ctx.text_value.as_deref())
                    else {
                        continue;
                    };
                    if !known_norm.contains(&norm) && input_norm.insert(norm) {
                        effective_contexts.push(CaptureContextInput::Text { text: label });
                    }
                }
            }

            Some((existing_body, existing_reviewed_at, existing_non_text_sig))
        } else {
            None
        };

        let mut persisted_contexts = Vec::with_capacity(effective_contexts.len());
        let mut retained = HashSet::new();
        for context in &effective_contexts {
            // Consume each match once, even for duplicate URLs or tags.
            if let Some(index) = existing_contexts
                .iter()
                .position(|old| matches_input(&self.paths, old, context))
            {
                let old = existing_contexts.swap_remove(index);
                retained.insert(old.id.clone());
                persisted_contexts.push(old);
                continue;
            }
            persisted_contexts
                .push(persist_capture_context(&self.paths, &mut tx, &note_id, context).await?);
        }

        let content_hash = compute_content_hash(body, &effective_contexts);

        if let Some((existing_body, existing_reviewed_at, existing_non_text_sig)) = existing_state {
            let new_non_text_sig = non_text_content_signature(&persisted_contexts);
            let content_changed =
                existing_body != body || existing_non_text_sig != new_non_text_sig;
            let next_reviewed_at = if content_changed {
                None
            } else {
                existing_reviewed_at
            };

            sqlx::query(
                "UPDATE notes
                 SET body = ?, content_hash = ?, reviewed_at = ?, updated_at = ?
                 WHERE id = ?",
            )
            .bind(body)
            .bind(&content_hash)
            .bind(next_reviewed_at.as_deref())
            .bind(&now)
            .bind(&note_id)
            .execute(&mut *tx)
            .await?;

            for removed in existing_contexts {
                sqlx::query("DELETE FROM capture_contexts WHERE id = ?")
                    .bind(removed.id)
                    .execute(&mut *tx)
                    .await?;
            }
        } else {
            sqlx::query(
                "INSERT INTO notes (
                    id, body, content_hash, analysis_status, analysis_requested_at, last_opened_at, created_at, updated_at, reviewed_at
                 ) VALUES (?, ?, ?, 'not_requested', NULL, NULL, ?, ?, NULL)",
            )
            .bind(&note_id)
            .bind(body)
            .bind(&content_hash)
            .bind(&now)
            .bind(&now)
            .execute(&mut *tx)
            .await?;
        }

        let mut urls_to_enqueue = BTreeSet::new();

        for (position, persisted) in persisted_contexts.iter().enumerate() {
            let position = position as i64;
            if matches!(persisted.kind, CaptureContextKind::Url)
                && matches!(
                    persisted.url_title_status.as_deref(),
                    Some("pending") | Some("failed")
                )
                && let Some(url) = persisted.url_value.clone()
                && (url.starts_with("http://") || url.starts_with("https://"))
            {
                urls_to_enqueue.insert(url);
            }

            if retained.contains(&persisted.id) {
                sqlx::query("UPDATE capture_contexts SET sort_order = ?1 WHERE id = ?2 AND sort_order IS NOT ?1")
                    .bind(position)
                    .bind(&persisted.id)
                    .execute(&mut *tx)
                    .await?;
                continue;
            }
            let image = persisted.managed_path.as_deref().map(Path::new);
            let byte_len = image
                .map(std::fs::metadata)
                .transpose()?
                .map(|m| m.len() as i64);
            let mime_type = image.map(|path| match path.extension().and_then(OsStr::to_str) {
                Some("jpg" | "jpeg") => "image/jpeg",
                Some("png") => "image/png",
                Some("gif") => "image/gif",
                Some("webp") => "image/webp",
                Some("bmp") => "image/bmp",
                _ => "application/octet-stream",
            });
            sqlx::query(
                "INSERT INTO capture_contexts (
                    id, note_id, context_type, text_context_id, text_value, url_value, url_label, url_title_status, url_title_error, url_title_fetched_at, source_path, managed_path, image_sha256, quote, source_label, source_uri, media_artist, media_position_ms, created_at, updated_at, sort_order, image_byte_len, image_mime_type
                 ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            )
            .bind(&persisted.id)
            .bind(&persisted.note_id)
            .bind(context_kind_as_str(&persisted.kind))
            .bind(persisted.text_context_id.as_deref())
            .bind(persisted.text_value.as_deref())
            .bind(persisted.url_value.as_deref())
            .bind(persisted.display_label.as_deref().filter(|_| persisted.kind == CaptureContextKind::Url))
            .bind(persisted.url_title_status.as_deref())
            .bind(persisted.url_title_error.as_deref())
            .bind(persisted.url_title_fetched_at.as_deref())
            .bind(persisted.source_path.as_deref())
            .bind(persisted.managed_path.as_deref())
            .bind(persisted.image_sha256.as_deref())
            .bind(persisted.quote.as_deref())
            .bind(persisted.display_label.as_deref().filter(|_| persisted.kind == CaptureContextKind::Source))
            .bind(&persisted.source_uri)
            .bind(&persisted.media_artist)
            .bind(persisted.media_position_ms)
            .bind(&persisted.created_at)
            .bind(&persisted.updated_at)
            .bind(position)
            .bind(byte_len)
            .bind(mime_type)
            .execute(&mut *tx)
            .await?;
        }

        for url in urls_to_enqueue {
            enqueue_url_title_job(&mut tx, &url, UrlTitleJobStatus::Pending).await?;
        }

        upsert_note_search_index(&mut tx, &note_id, body).await?;

        tx.commit().await?;

        self.get_note(&note_id)
            .await?
            .ok_or_else(|| CoreError::NotFound("saved note could not be reloaded".into()))
    }

    pub async fn get_note(&self, note_id: &str) -> CoreResult<Option<NoteDetail>> {
        let note = sqlx::query_as::<_, NoteRow>(
            "SELECT id, body, content_hash, reviewed_at, last_opened_at, created_at, updated_at
             FROM live_notes AS notes WHERE id = ?",
        )
        .bind(note_id)
        .fetch_optional(&self.pool)
        .await?;

        let Some(note) = note else {
            return Ok(None);
        };

        let capture_contexts = load_note_capture_contexts_with(&self.pool, note_id).await?;

        Ok(Some(NoteDetail {
            id: note.id,
            body: note.body,
            content_hash: note.content_hash,
            reviewed_at: note.reviewed_at,
            last_opened_at: note.last_opened_at,
            created_at: note.created_at,
            updated_at: note.updated_at,
            capture_contexts,
        }))
    }

    pub async fn set_note_reviewed(&self, note_id: &str, reviewed: bool) -> CoreResult<NoteDetail> {
        let reviewed_at = reviewed.then(now_timestamp);

        let updated =
            sqlx::query("UPDATE notes SET reviewed_at = ? WHERE id = ? AND deleted_at IS NULL")
                .bind(reviewed_at.as_deref())
                .bind(note_id)
                .execute(&self.pool)
                .await?
                .rows_affected();

        if updated == 0 {
            return Err(CoreError::NotFound(format!("note not found: {note_id}")));
        }

        self.get_note(note_id)
            .await?
            .ok_or_else(|| CoreError::NotFound(format!("note not found: {note_id}")))
    }

    /// Lists notes filtered by review status (`Some(false)` = unreviewed,
    /// `Some(true)` = reviewed, `None` = all), ordered newest created first.
    /// `total` ignores `limit` and `offset`.
    pub async fn list_notes_by_review(
        &self,
        reviewed: Option<bool>,
        limit: i64,
        offset: i64,
    ) -> CoreResult<ReviewNotes> {
        let limit = limit.max(0);
        let offset = offset.max(0);
        let where_clause = match reviewed {
            Some(false) => "WHERE reviewed_at IS NULL",
            Some(true) => "WHERE reviewed_at IS NOT NULL",
            None => "",
        };

        let mut tx = self.pool.begin().await?;

        let count_sql = format!("SELECT COUNT(*) FROM live_notes AS notes {where_clause}");
        let total_i64: i64 = sqlx::query_scalar(&count_sql).fetch_one(&mut *tx).await?;
        let total = u32::try_from(total_i64).unwrap_or(u32::MAX);

        let rows_sql = format!(
            "SELECT id, body, last_opened_at, created_at, updated_at, reviewed_at
             FROM live_notes AS notes
             {where_clause}
             ORDER BY created_at DESC, id DESC
             LIMIT ? OFFSET ?"
        );
        let rows = sqlx::query_as::<_, RecentNoteRow>(&rows_sql)
            .bind(limit)
            .bind(offset)
            .fetch_all(&mut *tx)
            .await?;

        let note_ids: Vec<String> = rows.iter().map(|row| row.id.clone()).collect();
        let text_context_labels =
            Self::load_note_text_context_labels_with(&mut *tx, &note_ids).await?;

        let notes = rows
            .into_iter()
            .map(|row| RecentNote {
                text_context_labels: text_context_labels
                    .get(&row.id)
                    .cloned()
                    .unwrap_or_default(),
                reviewed: row.reviewed_at.is_some(),
                id: row.id,
                preview: preview_text(&row.body),
                last_opened_at: row.last_opened_at,
                created_at: row.created_at,
                updated_at: row.updated_at,
            })
            .collect();

        Ok(ReviewNotes { notes, total })
    }

    /// Adds tags only. Never removes a tag, never edits the body.
    pub async fn assign_tags(
        &self,
        note_id: &str,
        expected_updated_at: &str,
        labels: &[String],
        mark_reviewed: bool,
    ) -> CoreResult<NoteDetail> {
        let mut cleaned_labels: Vec<(String, String)> = Vec::new();
        let mut seen_input: HashSet<String> = HashSet::new();

        for raw in labels {
            let trimmed = raw.trim().trim_start_matches('#').trim();
            if trimmed.is_empty() {
                return Err(CoreError::Invalid("tag label cannot be empty".into()));
            }
            let norm = trimmed.to_lowercase();
            if seen_input.insert(norm.clone()) {
                cleaned_labels.push((trimmed.to_string(), norm));
            }
        }

        let mut tx = self.begin_immediate().await?;
        let note_row: Option<(String, String)> =
            sqlx::query_as("SELECT body, updated_at FROM live_notes AS notes WHERE id = ?")
                .bind(note_id)
                .fetch_optional(&mut *tx)
                .await?;

        let Some((body, current_updated_at)) = note_row else {
            return Err(CoreError::NotFound(format!("note not found: {note_id}")));
        };

        if current_updated_at != expected_updated_at {
            return Err(CoreError::Invalid(
                "note changed since it was read; read it again".into(),
            ));
        }

        let existing_contexts = load_note_capture_contexts_with(&mut *tx, note_id).await?;
        let mut existing_norms: HashSet<String> = existing_contexts
            .iter()
            .filter(|ctx| matches!(ctx.kind, CaptureContextKind::Text))
            .filter_map(|ctx| normalized_text_label(ctx.text_value.as_deref()).map(|(_, n)| n))
            .collect();

        let mut tags_added = false;

        for (label, norm) in cleaned_labels {
            if !existing_norms.insert(norm) {
                continue;
            }
            let text_context_id = find_or_create_text_context(&mut tx, &label).await?;
            let id = Uuid::new_v4().to_string();
            let tag_now = now_timestamp();
            sqlx::query(
                "INSERT INTO capture_contexts (
                    id, note_id, context_type, text_context_id, text_value, url_value, url_label, url_title_status, url_title_error, url_title_fetched_at, source_path, managed_path, quote, created_at, updated_at
                 ) VALUES (?, ?, 'text', ?, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, ?, ?)",
            )
            .bind(&id)
            .bind(note_id)
            .bind(&text_context_id)
            .bind(&tag_now)
            .bind(&tag_now)
            .execute(&mut *tx)
            .await?;
            tags_added = true;
        }

        let now = now_timestamp();

        if tags_added {
            let all_contexts = load_note_capture_contexts_with(&mut *tx, note_id).await?;
            let hash_inputs: Vec<CaptureContextInput> = all_contexts
                .iter()
                .filter_map(domain_context_to_hash_input)
                .collect();
            let content_hash = compute_content_hash(&body, &hash_inputs);

            if mark_reviewed {
                sqlx::query("UPDATE notes SET content_hash = ?, reviewed_at = ? WHERE id = ?")
                    .bind(&content_hash)
                    .bind(&now)
                    .bind(note_id)
                    .execute(&mut *tx)
                    .await?;
            } else {
                sqlx::query("UPDATE notes SET content_hash = ? WHERE id = ?")
                    .bind(&content_hash)
                    .bind(note_id)
                    .execute(&mut *tx)
                    .await?;
            }

            upsert_note_search_index(&mut tx, note_id, &body).await?;
        } else if mark_reviewed {
            sqlx::query("UPDATE notes SET reviewed_at = ? WHERE id = ? AND deleted_at IS NULL")
                .bind(&now)
                .bind(note_id)
                .execute(&mut *tx)
                .await?;
        }

        tx.commit().await?;

        self.get_note(note_id)
            .await?
            .ok_or_else(|| CoreError::NotFound(format!("note not found: {note_id}")))
    }

    pub async fn open_note(&self, note_id: &str) -> CoreResult<NoteDetail> {
        let now = now_timestamp();

        sqlx::query("UPDATE notes SET last_opened_at = ?, updated_at = updated_at WHERE id = ? AND deleted_at IS NULL")
            .bind(&now)
            .bind(note_id)
            .execute(&self.pool)
            .await?;

        self.get_note(note_id)
            .await?
            .ok_or_else(|| CoreError::NotFound(format!("note not found: {note_id}")))
    }

    pub async fn list_recent_notes(&self, limit: i64) -> CoreResult<Vec<RecentNote>> {
        let rows = sqlx::query_as::<_, RecentNoteRow>(
            "SELECT id, body, last_opened_at, created_at, updated_at, reviewed_at
             FROM live_notes AS notes
             ORDER BY COALESCE(last_opened_at, updated_at) DESC, updated_at DESC
             LIMIT ?",
        )
        .bind(limit)
        .fetch_all(&self.pool)
        .await?;

        let note_ids: Vec<String> = rows.iter().map(|row| row.id.clone()).collect();
        let text_context_labels = self.load_note_text_context_labels(&note_ids).await?;

        Ok(rows
            .into_iter()
            .map(|row| RecentNote {
                text_context_labels: text_context_labels
                    .get(&row.id)
                    .cloned()
                    .unwrap_or_default(),
                reviewed: row.reviewed_at.is_some(),
                id: row.id,
                preview: preview_text(&row.body),
                last_opened_at: row.last_opened_at,
                created_at: row.created_at,
                updated_at: row.updated_at,
            })
            .collect())
    }

    /// Includes deleted notes, which are excluded from all desktop reads.
    pub async fn get_note_for_sync(&self, id: &str) -> CoreResult<Option<SyncNote>> {
        Ok(sqlx::query_as(
            "SELECT id, body, content_hash, reviewed_at, created_at, updated_at, deleted_at
             FROM notes WHERE id = ?",
        )
        .bind(id)
        .fetch_optional(&self.pool)
        .await?)
    }

    /// Apply a conflict-resolved note row. Contexts sync separately. A deletion
    /// is terminal for this ID, even if a stale live row arrives afterwards.
    pub async fn apply_remote_note(&self, note: &SyncNote) -> CoreResult<()> {
        self.apply_remote_note_with_hlc(note, None).await
    }

    /// Pass the mailbox operation timestamp when ingesting a stamped change.
    pub async fn apply_remote_note_with_hlc(
        &self,
        note: &SyncNote,
        hlc: Option<&str>,
    ) -> CoreResult<()> {
        let mut tx = self.begin_remote(hlc).await?;
        let result = sqlx::query(
            "INSERT INTO notes
                (id, body, content_hash, analysis_status, reviewed_at, created_at, updated_at, deleted_at)
             VALUES (?, ?, ?, 'not_requested', ?, ?, ?, ?)
             ON CONFLICT(id) DO UPDATE SET
                body = excluded.body, content_hash = excluded.content_hash,
                reviewed_at = excluded.reviewed_at, created_at = excluded.created_at,
                updated_at = excluded.updated_at, deleted_at = excluded.deleted_at
             WHERE notes.deleted_at IS NULL",
        )
        .bind(&note.id)
        .bind(&note.body)
        .bind(&note.content_hash)
        .bind(&note.reviewed_at)
        .bind(&note.created_at)
        .bind(&note.updated_at)
        .bind(&note.deleted_at)
        .execute(&mut *tx)
        .await?;
        if result.rows_affected() != 0 && note.deleted_at.is_none() {
            upsert_note_search_index(&mut tx, &note.id, &note.body).await?;
        }
        super::sync::commit_remote(tx).await?;
        Ok(())
    }

    pub async fn delete_note(&self, note_id: &str) -> CoreResult<()> {
        let mut tx = self.begin_immediate().await?;

        sqlx::query("UPDATE notes SET deleted_at = ? WHERE id = ? AND deleted_at IS NULL")
            .bind(now_timestamp())
            .bind(note_id)
            .execute(&mut *tx)
            .await?;

        tx.commit().await?;
        Ok(())
    }

    pub async fn search_notes(&self, query: &str, limit: i64) -> CoreResult<Vec<NoteSearchResult>> {
        let Some(match_query) = build_fts_match_query(query) else {
            return Ok(Vec::new());
        };

        let rows = sqlx::query_as::<_, NoteSearchRow>(
            "SELECT
                notes.id,
                notes.body,
                COALESCE(
                    NULLIF(snippet(note_search, 1, ?, ?, '...', 18), ''),
                    ''
                ) AS preview,
                notes.last_opened_at,
                notes.updated_at,
                notes.reviewed_at,
                highlight(note_search, 2, ?, ?) AS highlighted_tags
             FROM note_search
             JOIN live_notes AS notes ON notes.id = note_search.note_id
             WHERE note_search MATCH ?
             ORDER BY bm25(note_search), COALESCE(notes.last_opened_at, notes.updated_at) DESC, notes.id ASC
             LIMIT ?",
        )
        .bind(HIGHLIGHT_START_STR)
        .bind(HIGHLIGHT_END_STR)
        .bind(HIGHLIGHT_START_STR)
        .bind(HIGHLIGHT_END_STR)
        .bind(match_query)
        .bind(limit)
        .fetch_all(&self.pool)
        .await?;

        let note_ids: Vec<String> = rows.iter().map(|row| row.id.clone()).collect();
        let text_context_labels = self.load_note_text_context_labels(&note_ids).await?;

        Ok(rows
            .into_iter()
            .map(|row| {
                let note_id = row.id.clone();
                row.into_domain(
                    text_context_labels
                        .get(&note_id)
                        .cloned()
                        .unwrap_or_default(),
                )
            })
            .collect())
    }

    /// Retrieves up to `limit` past notes that resonate with the user's live
    /// prose and/or attached tags via FTS5 `OR` matching, excluding
    /// `exclude_note_id` (the currently edited note).
    pub async fn find_echoes(
        &self,
        body: &str,
        attached_tags: &[String],
        exclude_note_id: Option<&str>,
        limit: i64,
    ) -> CoreResult<Vec<ResonantEcho>> {
        let keywords = extract_echo_keywords(body, 6);
        let mut query_terms: Vec<String> = Vec::new();
        let mut seen = HashSet::new();

        for tag in attached_tags {
            for tok in tag
                .split(|c: char| !c.is_alphanumeric())
                .filter(|t| t.len() >= 2)
            {
                let low = tok.to_lowercase();
                if seen.insert(low.clone()) {
                    query_terms.push(low);
                }
            }
        }
        for kw in &keywords {
            if seen.insert(kw.clone()) {
                query_terms.push(kw.clone());
            }
        }

        if query_terms.is_empty() {
            return Ok(Vec::new());
        }

        let match_query = query_terms
            .iter()
            .take(10)
            .map(|t| format!("\"{}\"*", t.replace('"', "\"\"")))
            .collect::<Vec<_>>()
            .join(" OR ");

        let fetch_limit = (limit.max(1) + 2).min(12);
        let rows = sqlx::query_as::<_, (String, String, String, String)>(
            "SELECT
                notes.id,
                notes.body,
                COALESCE(NULLIF(snippet(note_search, 1, '', '', '…', 20), ''), '') AS preview,
                notes.updated_at
             FROM note_search
             JOIN live_notes AS notes ON notes.id = note_search.note_id
             WHERE note_search MATCH ?
             ORDER BY bm25(note_search), COALESCE(notes.last_opened_at, notes.updated_at) DESC
             LIMIT ?",
        )
        .bind(&match_query)
        .bind(fetch_limit)
        .fetch_all(&self.pool)
        .await?;

        let filtered_rows: Vec<(String, String, String, String)> = rows
            .into_iter()
            .filter(|(id, _, _, _)| exclude_note_id != Some(id.as_str()))
            .take(limit.max(0) as usize)
            .collect();

        if filtered_rows.is_empty() {
            return Ok(Vec::new());
        }

        let note_ids: Vec<String> = filtered_rows.iter().map(|(id, _, _, _)| id.clone()).collect();
        let labels_by_note = self.load_note_text_context_labels(&note_ids).await?;
        let memory_by_note = self.load_note_memories(&note_ids).await?;
        let source_by_note = self.load_note_primary_source_labels(&note_ids).await?;
        let now = Utc::now();
        let attached_lower: HashSet<String> = attached_tags
            .iter()
            .map(|t| t.trim().to_lowercase())
            .filter(|t| !t.is_empty())
            .collect();

        Ok(filtered_rows
            .into_iter()
            .map(|(id, full_body, snippet_preview, updated_at)| {
                let tags = labels_by_note.get(&id).cloned().unwrap_or_default();
                let shared_tags: Vec<String> = tags
                    .iter()
                    .filter(|t| attached_lower.contains(&t.trim().to_lowercase()))
                    .cloned()
                    .collect();

                let body_lower = full_body.to_lowercase();
                let matched_terms: Vec<String> = keywords
                    .iter()
                    .filter(|kw| body_lower.contains(kw.as_str()))
                    .take(3)
                    .cloned()
                    .collect();

                let preview = if snippet_preview.trim().is_empty() {
                    preview_text(&full_body)
                } else {
                    snippet_preview
                };
                let body_excerpt = truncate_excerpt(&full_body, 280);
                let is_due = is_note_due_for_recall(memory_by_note.get(&id), &updated_at, now);
                let source_label = source_by_note.get(&id).cloned();

                ResonantEcho {
                    id,
                    preview,
                    body_excerpt,
                    updated_at,
                    tags,
                    shared_tags,
                    matched_terms,
                    is_due,
                    source_label,
                }
            })
            .collect())
    }

    pub async fn get_note_memory(&self, note_id: &str) -> CoreResult<Option<MemoryState>> {
        let row: Option<(String, f64, f64, i64, Option<String>, String)> = sqlx::query_as(
            "SELECT note_id, stability_days, difficulty, reps, last_reviewed_at, due_at
             FROM note_memory
             WHERE note_id = ?",
        )
        .bind(note_id)
        .fetch_optional(&self.pool)
        .await?;

        Ok(row.map(
            |(note_id, stability_days, difficulty, reps, last_reviewed_at, due_at)| MemoryState {
                note_id,
                stability_days,
                difficulty,
                reps,
                last_reviewed_at,
                due_at,
            },
        ))
    }

    pub async fn upsert_note_memory(&self, state: &MemoryState) -> CoreResult<()> {
        sqlx::query(
            "INSERT INTO note_memory (note_id, stability_days, difficulty, reps, last_reviewed_at, due_at)
             SELECT id, ?, ?, ?, ?, ? FROM live_notes WHERE id = ?
             ON CONFLICT(note_id) DO UPDATE SET
                 stability_days = excluded.stability_days,
                 difficulty = excluded.difficulty,
                 reps = excluded.reps,
                 last_reviewed_at = excluded.last_reviewed_at,
                 due_at = excluded.due_at",
        )
        .bind(state.stability_days)
        .bind(state.difficulty)
        .bind(state.reps)
        .bind(&state.last_reviewed_at)
        .bind(&state.due_at)
        .bind(&state.note_id)
        .execute(&self.pool)
        .await?;
        Ok(())
    }

    async fn load_note_memories(
        &self,
        note_ids: &[String],
    ) -> CoreResult<HashMap<String, MemoryState>> {
        if note_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut qb: QueryBuilder<'_, Sqlite> = QueryBuilder::new(
            "SELECT note_id, stability_days, difficulty, reps, last_reviewed_at, due_at
             FROM note_memory WHERE note_id IN (",
        );
        let mut sep = qb.separated(", ");
        for id in note_ids {
            sep.push_bind(id);
        }
        sep.push_unseparated(")");

        let rows: Vec<(String, f64, f64, i64, Option<String>, String)> =
            qb.build_query_as().fetch_all(&self.pool).await?;

        Ok(rows
            .into_iter()
            .map(
                |(note_id, stability_days, difficulty, reps, last_reviewed_at, due_at)| {
                    (
                        note_id.clone(),
                        MemoryState {
                            note_id,
                            stability_days,
                            difficulty,
                            reps,
                            last_reviewed_at,
                            due_at,
                        },
                    )
                },
            )
            .collect())
    }

    async fn load_note_primary_source_labels(
        &self,
        note_ids: &[String],
    ) -> CoreResult<HashMap<String, String>> {
        if note_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut qb: QueryBuilder<'_, Sqlite> = QueryBuilder::new(
            "SELECT note_id, COALESCE(NULLIF(source_label, ''), source_uri, media_artist, NULLIF(url_label, ''), url_value)
             FROM capture_contexts
             WHERE context_type IN ('url', 'source') AND note_id IN (",
        );
        let mut sep = qb.separated(", ");
        for id in note_ids {
            sep.push_bind(id);
        }
        sep.push_unseparated(") ORDER BY sort_order NULLS LAST, created_at ASC");

        let rows: Vec<(String, Option<String>)> =
            qb.build_query_as().fetch_all(&self.pool).await?;

        let mut map = HashMap::new();
        for (note_id, label) in rows {
            if let Some(l) = label
                && !l.trim().is_empty()
            {
                map.entry(note_id).or_insert(l);
            }
        }
        Ok(map)
    }

    pub async fn list_notes_by_text_contexts(
        &self,
        labels: &[String],
        limit: i64,
    ) -> CoreResult<Vec<RecentNote>> {
        let normalized_labels: Vec<String> = labels
            .iter()
            .filter_map(|label| normalized_text_label(Some(label)).map(|(_, norm)| norm))
            .collect::<BTreeSet<_>>()
            .into_iter()
            .collect();

        if normalized_labels.is_empty() {
            return Ok(Vec::new());
        }

        let mut query = QueryBuilder::<Sqlite>::new(
            "SELECT
                notes.id,
                notes.body,
                notes.last_opened_at,
                notes.created_at,
                notes.updated_at,
                notes.reviewed_at
             FROM live_notes AS notes
             JOIN capture_contexts ON capture_contexts.note_id = notes.id
             LEFT JOIN text_contexts ON text_contexts.id = capture_contexts.text_context_id
             WHERE capture_contexts.context_type = 'text'
               AND COALESCE(text_contexts.normalized_label, LOWER(TRIM(capture_contexts.text_value))) IN (",
        );

        {
            let mut separated = query.separated(", ");
            for label in &normalized_labels {
                separated.push_bind(label);
            }
        }

        query.push(
            ")
             GROUP BY notes.id, notes.body, notes.last_opened_at, notes.created_at, notes.updated_at, notes.reviewed_at
             HAVING COUNT(DISTINCT COALESCE(text_contexts.normalized_label, LOWER(TRIM(capture_contexts.text_value)))) = ",
        );
        query.push_bind(normalized_labels.len() as i64);
        query.push(
            " ORDER BY COALESCE(notes.last_opened_at, notes.updated_at) DESC, notes.updated_at DESC
              LIMIT ",
        );
        query.push_bind(limit);

        let rows = query
            .build_query_as::<RecentNoteRow>()
            .fetch_all(&self.pool)
            .await?;

        let note_ids: Vec<String> = rows.iter().map(|row| row.id.clone()).collect();
        let text_context_labels = self.load_note_text_context_labels(&note_ids).await?;

        Ok(rows
            .into_iter()
            .map(|row| RecentNote {
                text_context_labels: text_context_labels
                    .get(&row.id)
                    .cloned()
                    .unwrap_or_default(),
                reviewed: row.reviewed_at.is_some(),
                id: row.id,
                preview: preview_text(&row.body),
                last_opened_at: row.last_opened_at,
                created_at: row.created_at,
                updated_at: row.updated_at,
            })
            .collect())
    }

    /// Counts notes created on each local calendar day within the inclusive
    /// range `[from, to]` in `tz`.
    pub async fn count_notes_by_day<Tz: TimeZone>(
        &self,
        from: NaiveDate,
        to: NaiveDate,
        tz: &Tz,
    ) -> CoreResult<DayCounts> {
        let (start_epoch, end_epoch) = padded_utc_epoch_bounds(from, to)?;

        let rows: Vec<(String,)> = sqlx::query_as(CALENDAR_COUNT_CANDIDATES_SQL)
            .bind(start_epoch)
            .bind(end_epoch)
            .fetch_all(&self.pool)
            .await?;

        let mut counts = DayCounts::new();
        for (created_at,) in rows {
            match DateTime::parse_from_rfc3339(&created_at) {
                Ok(dt) => {
                    let local_day = dt.with_timezone(tz).date_naive();
                    if local_day >= from && local_day <= to {
                        *counts.entry(local_day).or_insert(0) += 1;
                    }
                }
                Err(err) => {
                    log::debug!("skipping note with malformed created_at {created_at:?}: {err}");
                }
            }
        }

        Ok(counts)
    }

    /// Lists notes created on `date` in `tz`, ordered newest-first
    /// (`created_at DESC, id DESC`), capped at `limit` while reporting the
    /// exact `total` count for that day.
    pub async fn list_notes_on_day<Tz: TimeZone>(
        &self,
        date: NaiveDate,
        tz: &Tz,
        limit: usize,
    ) -> CoreResult<DayNotes> {
        let (start_epoch, end_epoch) = padded_utc_epoch_bounds(date, date)?;
        let mut tx = self.pool.begin().await?;

        let candidates: Vec<(String, String)> = sqlx::query_as(CALENDAR_DAY_CANDIDATES_SQL)
            .bind(start_epoch)
            .bind(end_epoch)
            .fetch_all(&mut *tx)
            .await?;

        let mut matching: Vec<(DateTime<Utc>, String)> = Vec::new();
        for (id, created_at) in candidates {
            match DateTime::parse_from_rfc3339(&created_at) {
                Ok(dt) => {
                    if dt.with_timezone(tz).date_naive() == date {
                        matching.push((dt.with_timezone(&Utc), id));
                    }
                }
                Err(err) => {
                    log::debug!(
                        "skipping note {id} with malformed created_at {created_at:?}: {err}"
                    );
                }
            }
        }

        // Exact subsecond ordering within the day, tie-broken deterministically by id.
        matching.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));

        let total = u32::try_from(matching.len()).unwrap_or(u32::MAX);
        let selected_ids: Vec<String> =
            matching.into_iter().take(limit).map(|(_, id)| id).collect();

        if selected_ids.is_empty() {
            return Ok(DayNotes {
                date,
                notes: Vec::new(),
                total,
            });
        }

        let mut hydrated: HashMap<String, RecentNoteRow> =
            HashMap::with_capacity(selected_ids.len());
        let mut text_context_labels: HashMap<String, Vec<String>> =
            HashMap::with_capacity(selected_ids.len());

        // Chunk IN-clauses so even very large custom limits stay well below SQLite's bind cap.
        for chunk in selected_ids.chunks(500) {
            let mut query = QueryBuilder::<Sqlite>::new(
                "SELECT id, body, last_opened_at, created_at, updated_at, reviewed_at
                 FROM live_notes AS notes
                 WHERE id IN (",
            );
            {
                let mut separated = query.separated(", ");
                for id in chunk {
                    separated.push_bind(id);
                }
            }
            query.push(")");

            let rows = query
                .build_query_as::<RecentNoteRow>()
                .fetch_all(&mut *tx)
                .await?;
            for row in rows {
                hydrated.insert(row.id.clone(), row);
            }

            let chunk_labels = Self::load_note_text_context_labels_with(&mut *tx, chunk).await?;
            text_context_labels.extend(chunk_labels);
        }

        let notes = selected_ids
            .into_iter()
            .filter_map(|id| {
                let row = hydrated.remove(&id)?;
                Some(RecentNote {
                    text_context_labels: text_context_labels.remove(&id).unwrap_or_default(),
                    reviewed: row.reviewed_at.is_some(),
                    id: row.id,
                    preview: preview_text(&row.body),
                    last_opened_at: row.last_opened_at,
                    created_at: row.created_at,
                    updated_at: row.updated_at,
                })
            })
            .collect();

        Ok(DayNotes { date, notes, total })
    }

    async fn load_note_text_context_labels(
        &self,
        note_ids: &[String],
    ) -> CoreResult<HashMap<String, Vec<String>>> {
        Self::load_note_text_context_labels_with(&self.pool, note_ids).await
    }

    async fn load_note_text_context_labels_with<'e, E>(
        executor: E,
        note_ids: &[String],
    ) -> CoreResult<HashMap<String, Vec<String>>>
    where
        E: sqlx::Executor<'e, Database = Sqlite>,
    {
        if note_ids.is_empty() {
            return Ok(HashMap::new());
        }

        let mut query = QueryBuilder::<Sqlite>::new(
            "SELECT
                capture_contexts.note_id,
                COALESCE(text_contexts.label, capture_contexts.text_value) AS text_value
             FROM capture_contexts
             LEFT JOIN text_contexts ON text_contexts.id = capture_contexts.text_context_id
             WHERE capture_contexts.context_type = 'text'
               AND capture_contexts.note_id IN (",
        );

        {
            let mut separated = query.separated(", ");
            for note_id in note_ids {
                separated.push_bind(note_id);
            }
        }

        query.push(")");

        let rows = query
            .build_query_as::<TextContextRow>()
            .fetch_all(executor)
            .await?;

        let mut grouped = HashMap::<String, Vec<String>>::new();
        let mut seen = HashMap::<String, HashSet<String>>::new();

        for row in rows {
            let Some((label, normalized_label)) = normalized_text_label(row.text_value.as_deref())
            else {
                continue;
            };

            if seen
                .entry(row.note_id.clone())
                .or_default()
                .insert(normalized_label)
            {
                grouped.entry(row.note_id).or_default().push(label);
            }
        }

        Ok(grouped)
    }

    pub async fn list_text_context_suggestion_data(&self) -> CoreResult<TextContextSuggestionData> {
        let rows = self.load_text_context_rows().await?;
        let mut contexts: BTreeMap<String, KnownTextContextSummary> = BTreeMap::new();
        let mut note_contexts: HashMap<String, BTreeSet<String>> = HashMap::new();

        for row in rows {
            let Some((label, normalized_label)) = normalized_text_label(row.text_value.as_deref())
            else {
                continue;
            };

            contexts
                .entry(normalized_label.clone())
                .and_modify(|entry| {
                    entry.use_count += 1;
                })
                .or_insert_with(|| KnownTextContextSummary {
                    label,
                    normalized_label: normalized_label.clone(),
                    use_count: 1,
                });

            note_contexts
                .entry(row.note_id)
                .or_default()
                .insert(normalized_label);
        }

        let mut known_text_contexts: Vec<KnownTextContext> = contexts
            .values()
            .map(|summary| KnownTextContext {
                label: summary.label.clone(),
                normalized_label: summary.normalized_label.clone(),
                use_count: summary.use_count,
            })
            .collect();

        known_text_contexts.sort_by(|left, right| {
            right
                .use_count
                .cmp(&left.use_count)
                .then_with(|| left.normalized_label.cmp(&right.normalized_label))
        });

        let mut pair_counts: BTreeMap<(String, String), i64> = BTreeMap::new();

        for normalized_labels in note_contexts.into_values() {
            let labels: Vec<String> = normalized_labels.into_iter().collect();
            for left_index in 0..labels.len() {
                for right_index in (left_index + 1)..labels.len() {
                    let left = labels[left_index].clone();
                    let right = labels[right_index].clone();
                    *pair_counts.entry((left, right)).or_insert(0) += 1;
                }
            }
        }

        let mut text_context_relationships: Vec<TextContextRelationship> = pair_counts
            .into_iter()
            .map(
                |((left_normalized, right_normalized), use_count)| TextContextRelationship {
                    left: contexts
                        .get(&left_normalized)
                        .map(|summary| summary.label.clone())
                        .unwrap_or(left_normalized),
                    right: contexts
                        .get(&right_normalized)
                        .map(|summary| summary.label.clone())
                        .unwrap_or(right_normalized),
                    use_count,
                },
            )
            .collect();

        text_context_relationships.sort_by(|left, right| {
            right
                .use_count
                .cmp(&left.use_count)
                .then_with(|| left.left.cmp(&right.left))
                .then_with(|| left.right.cmp(&right.right))
        });

        Ok(TextContextSuggestionData {
            known_text_contexts,
            text_context_relationships,
        })
    }

    pub async fn list_editable_text_contexts(&self) -> CoreResult<Vec<EditableTextContext>> {
        let rows = sqlx::query_as::<_, EditableTextContextRow>(
            "SELECT
                text_contexts.id,
                text_contexts.label,
                text_contexts.normalized_label,
                COUNT(capture_contexts.id) AS use_count
             FROM text_contexts
             LEFT JOIN capture_contexts ON capture_contexts.text_context_id = text_contexts.id
             GROUP BY text_contexts.id, text_contexts.label, text_contexts.normalized_label
             ORDER BY COUNT(capture_contexts.id) DESC, text_contexts.normalized_label ASC",
        )
        .fetch_all(&self.pool)
        .await?;

        Ok(rows
            .into_iter()
            .map(|row| EditableTextContext {
                id: row.id,
                label: row.label,
                normalized_label: row.normalized_label,
                use_count: row.use_count,
            })
            .collect())
    }

    pub async fn rename_text_context(
        &self,
        text_context_id: &str,
        next_label: &str,
    ) -> CoreResult<()> {
        let trimmed = next_label.trim();
        if trimmed.is_empty() {
            return Err(CoreError::Invalid(
                "text context label cannot be empty".into(),
            ));
        }

        let normalized_label = trimmed.to_lowercase();
        let mut tx = self.begin_immediate().await?;

        let existing_duplicate: Option<String> = sqlx::query_scalar(
            "SELECT id FROM text_contexts WHERE normalized_label = ? AND id != ?",
        )
        .bind(&normalized_label)
        .bind(text_context_id)
        .fetch_optional(&mut *tx)
        .await?;

        if existing_duplicate.is_some() {
            return Err(CoreError::Invalid(
                "a text context with that label already exists".into(),
            ));
        }

        let updated_rows = sqlx::query(
            "UPDATE text_contexts
             SET label = ?, normalized_label = ?, updated_at = ?
             WHERE id = ?",
        )
        .bind(trimmed)
        .bind(&normalized_label)
        .bind(now_timestamp())
        .bind(text_context_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();

        if updated_rows == 0 {
            return Err(CoreError::NotFound("text context not found".into()));
        }

        let affected_notes: Vec<(String, String)> = sqlx::query_as(
            "SELECT notes.id, notes.body
             FROM live_notes AS notes
             JOIN capture_contexts ON capture_contexts.note_id = notes.id
             WHERE capture_contexts.text_context_id = ?
             GROUP BY notes.id, notes.body",
        )
        .bind(text_context_id)
        .fetch_all(&mut *tx)
        .await?;

        for (note_id, body) in affected_notes {
            upsert_note_search_index(&mut tx, &note_id, &body).await?;
        }

        tx.commit().await?;
        Ok(())
    }

    /// Renames a tag, or merges it cleanly into an existing tag if `next_label`
    /// already exists (deduplicating per note and updating FTS5).
    /// Returns `true` when merged into an existing tag, `false` on plain rename.
    pub async fn rename_or_merge_text_context(
        &self,
        text_context_id: &str,
        next_label: &str,
    ) -> CoreResult<bool> {
        let trimmed = next_label.trim();
        if trimmed.is_empty() {
            return Err(CoreError::Invalid(
                "text context label cannot be empty".into(),
            ));
        }
        let normalized_label = trimmed.to_lowercase();
        let mut tx = self.begin_immediate().await?;

        let existing_target: Option<(String, String)> = sqlx::query_as(
            "SELECT id, label FROM text_contexts WHERE normalized_label = ? AND id != ?",
        )
        .bind(&normalized_label)
        .bind(text_context_id)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some((target_id, target_label)) = existing_target {
            let affected_notes: Vec<(String, String)> = sqlx::query_as(
                "SELECT DISTINCT notes.id, notes.body
                 FROM live_notes AS notes
                 JOIN capture_contexts ON capture_contexts.note_id = notes.id
                 WHERE capture_contexts.text_context_id = ?",
            )
            .bind(text_context_id)
            .fetch_all(&mut *tx)
            .await?;

            // Remove source link on notes that already have the target tag.
            sqlx::query(
                "DELETE FROM capture_contexts
                 WHERE text_context_id = ?
                   AND note_id IN (
                       SELECT note_id FROM capture_contexts WHERE text_context_id = ?
                   )",
            )
            .bind(text_context_id)
            .bind(&target_id)
            .execute(&mut *tx)
            .await?;

            // Move remaining references to the target tag.
            sqlx::query(
                "UPDATE capture_contexts
                 SET text_context_id = ?, text_value = ?, updated_at = ?
                 WHERE text_context_id = ?",
            )
            .bind(&target_id)
            .bind(&target_label)
            .bind(now_timestamp())
            .bind(text_context_id)
            .execute(&mut *tx)
            .await?;

            sqlx::query("DELETE FROM text_contexts WHERE id = ?")
                .bind(text_context_id)
                .execute(&mut *tx)
                .await?;

            for (note_id, body) in affected_notes {
                upsert_note_search_index(&mut tx, &note_id, &body).await?;
            }

            tx.commit().await?;
            return Ok(true);
        }

        drop(tx);
        self.rename_text_context(text_context_id, trimmed).await?;
        Ok(false)
    }

    /// Permanently deletes a tag and detaches it from all notes.
    pub async fn delete_text_context(&self, text_context_id: &str) -> CoreResult<()> {
        let mut tx = self.begin_immediate().await?;

        let affected_notes: Vec<(String, String)> = sqlx::query_as(
            "SELECT DISTINCT notes.id, notes.body
             FROM live_notes AS notes
             JOIN capture_contexts ON capture_contexts.note_id = notes.id
             WHERE capture_contexts.text_context_id = ?",
        )
        .bind(text_context_id)
        .fetch_all(&mut *tx)
        .await?;

        sqlx::query("DELETE FROM capture_contexts WHERE text_context_id = ?")
            .bind(text_context_id)
            .execute(&mut *tx)
            .await?;

        sqlx::query("DELETE FROM text_contexts WHERE id = ?")
            .bind(text_context_id)
            .execute(&mut *tx)
            .await?;

        for (note_id, body) in affected_notes {
            upsert_note_search_index(&mut tx, &note_id, &body).await?;
        }

        tx.commit().await?;
        Ok(())
    }

    /// Reads a live shared tag (`text_contexts`) for sync export/inspection.
    pub async fn get_tag_for_sync(&self, id: &str) -> CoreResult<Option<SyncTag>> {
        Ok(sqlx::query_as(
            "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
             FROM text_contexts WHERE id = ?",
        )
        .bind(id)
        .fetch_optional(&self.pool)
        .await?)
    }

    /// Lists all live shared tags ordered deterministically by ID.
    pub async fn list_tags_for_sync(&self) -> CoreResult<Vec<SyncTag>> {
        Ok(sqlx::query_as(
            "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
             FROM text_contexts ORDER BY id ASC",
        )
        .fetch_all(&self.pool)
        .await?)
    }

    /// Resolves a possibly-merged tag ID through `text_context_aliases` to its
    /// current canonical `text_contexts.id`.
    pub async fn resolve_canonical_tag_id(&self, id: &str) -> CoreResult<String> {
        let canonical: Option<String> = sqlx::query_scalar(
            "SELECT canonical_id FROM text_context_aliases WHERE alias_id = ?",
        )
        .bind(id)
        .fetch_optional(&self.pool)
        .await?;
        Ok(canonical.unwrap_or_else(|| id.to_string()))
    }

    /// Applies a remote `tag_upsert` or `tag_rename` using deterministic
    /// reconciliation rules (`#93`):
    ///
    /// - **Concurrent creation** (two distinct IDs with the same `normalized_label`):
    ///   converges to canonical ID `min((created_at, id))` and LWW label
    ///   `max((updated_at, updated_by_device_id, label, id))`, remapping all
    ///   `capture_contexts.text_context_id` references (deduplicated per note)
    ///   and recording an alias in `text_context_aliases`.
    /// - **Concurrent rename** (same ID, different labels): LWW on
    ///   `(updated_at, updated_by_device_id)` with lexicographical label tie-break.
    ///   If the winning label collides with another live tag's `normalized_label`,
    ///   both tags merge deterministically without unique-index violations.
    /// - **Rename/upsert vs delete**: compared by `(timestamp, device_id)`;
    ///   delete wins on greater-or-equal revision, while a strictly newer rename
    ///   or upsert resurrects the tag.
    pub async fn apply_remote_tag_upsert(
        &self,
        incoming: &SyncTag,
    ) -> CoreResult<TagReconcileOutcome> {
        self.apply_remote_tag_upsert_with_hlc(incoming, None).await
    }

    /// Pass the mailbox operation timestamp when ingesting a stamped change.
    pub async fn apply_remote_tag_upsert_with_hlc(
        &self,
        incoming: &SyncTag,
        hlc: Option<&str>,
    ) -> CoreResult<TagReconcileOutcome> {
        let label = incoming.label.trim();
        if label.is_empty() {
            return Err(CoreError::Invalid(
                "text context label cannot be empty".into(),
            ));
        }
        let normalized_label = label.to_lowercase();
        let incoming = SyncTag {
            id: incoming.id.clone(),
            label: label.to_string(),
            normalized_label: normalized_label.clone(),
            created_at: incoming.created_at.clone(),
            updated_at: incoming.updated_at.clone(),
            updated_by_device_id: incoming.updated_by_device_id.clone(),
        };

        let mut tx = self.begin_remote(hlc).await?;

        // 1. Check tombstone: delete wins on equal or newer (timestamp, device_id).
        let tombstone: Option<(String, String)> = sqlx::query_as(
            "SELECT deleted_at, deleted_by_device_id
             FROM sync_tombstones
             WHERE entity_type = 'text_context' AND entity_id = ?",
        )
        .bind(&incoming.id)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some((deleted_at, deleted_by_device_id)) = tombstone {
            let cmp = cmp_tag_revision(
                (&incoming.updated_at, &incoming.updated_by_device_id),
                (&deleted_at, &deleted_by_device_id),
            );
            if cmp != std::cmp::Ordering::Greater {
                super::sync::commit_remote(tx).await?;
                return Ok(TagReconcileOutcome::Ignored);
            }
            sqlx::query(
                "DELETE FROM sync_tombstones
                 WHERE entity_type = 'text_context' AND entity_id = ?",
            )
            .bind(&incoming.id)
            .execute(&mut *tx)
            .await?;
        }

        // 2. Check whether `incoming.id` is already a live tag.
        let current: Option<SyncTag> = sqlx::query_as(
            "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
             FROM text_contexts WHERE id = ?",
        )
        .bind(&incoming.id)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some(current) = current {
            let rev_cmp = cmp_tag_revision(
                (&incoming.updated_at, &incoming.updated_by_device_id),
                (&current.updated_at, &current.updated_by_device_id),
            );
            let incoming_wins = match rev_cmp {
                std::cmp::Ordering::Greater => true,
                std::cmp::Ordering::Less => false,
                std::cmp::Ordering::Equal => {
                    (incoming.normalized_label.as_str(), incoming.label.as_str())
                        > (current.normalized_label.as_str(), current.label.as_str())
                }
            };

            if !incoming_wins {
                // Still tighten created_at to min(current, incoming) for convergence.
                let min_created = min_timestamp(&current.created_at, &incoming.created_at);
                if min_created != current.created_at {
                    sqlx::query("UPDATE text_contexts SET created_at = ? WHERE id = ?")
                        .bind(min_created)
                        .bind(&current.id)
                        .execute(&mut *tx)
                        .await?;
                }
                super::sync::commit_remote(tx).await?;
                return Ok(TagReconcileOutcome::Ignored);
            }

            let updated_current = SyncTag {
                id: current.id.clone(),
                label: incoming.label.clone(),
                normalized_label: incoming.normalized_label.clone(),
                created_at: min_timestamp(&current.created_at, &incoming.created_at).to_string(),
                updated_at: incoming.updated_at.clone(),
                updated_by_device_id: incoming.updated_by_device_id.clone(),
            };

            // Check if another live tag already owns `normalized_label`.
            let colliding: Option<SyncTag> = sqlx::query_as(
                "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
                 FROM text_contexts WHERE normalized_label = ? AND id != ?",
            )
            .bind(&updated_current.normalized_label)
            .bind(&updated_current.id)
            .fetch_optional(&mut *tx)
            .await?;

            if let Some(other) = colliding {
                let outcome = merge_two_live_tags(&mut tx, &updated_current, &other).await?;
                super::sync::commit_remote(tx).await?;
                return Ok(outcome);
            }

            sqlx::query(
                "UPDATE text_contexts
                 SET label = ?, normalized_label = ?, created_at = ?, updated_at = ?, updated_by_device_id = ?
                 WHERE id = ?",
            )
            .bind(&updated_current.label)
            .bind(&updated_current.normalized_label)
            .bind(&updated_current.created_at)
            .bind(&updated_current.updated_at)
            .bind(&updated_current.updated_by_device_id)
            .bind(&updated_current.id)
            .execute(&mut *tx)
            .await?;

            rebuild_search_for_tag(&mut tx, &updated_current.id).await?;
            super::sync::commit_remote(tx).await?;
            return Ok(TagReconcileOutcome::Applied {
                canonical_id: updated_current.id,
                label: updated_current.label,
            });
        }

        // 3. `incoming.id` is not live. If it was previously aliased, check whether
        //    the incoming label still matches the canonical tag or diverged via rename.
        let existing_alias: Option<String> = sqlx::query_scalar(
            "SELECT canonical_id FROM text_context_aliases WHERE alias_id = ?",
        )
        .bind(&incoming.id)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some(canonical_id) = existing_alias {
            let canonical: Option<SyncTag> = sqlx::query_as(
                "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
                 FROM text_contexts WHERE id = ?",
            )
            .bind(&canonical_id)
            .fetch_optional(&mut *tx)
            .await?;

            if let Some(canonical) = canonical {
                if canonical.normalized_label == incoming.normalized_label {
                    let (win_label, win_updated_at, win_dev) =
                        pick_lww_tag_label(&canonical, &incoming);
                    let min_created = min_timestamp(&canonical.created_at, &incoming.created_at);
                    let changed = win_label != canonical.label
                        || min_created != canonical.created_at
                        || win_updated_at != canonical.updated_at
                        || win_dev != canonical.updated_by_device_id;
                    if changed {
                        sqlx::query(
                            "UPDATE text_contexts
                             SET label = ?, created_at = ?, updated_at = ?, updated_by_device_id = ?
                             WHERE id = ?",
                        )
                        .bind(win_label)
                        .bind(min_created)
                        .bind(win_updated_at)
                        .bind(win_dev)
                        .bind(&canonical.id)
                        .execute(&mut *tx)
                        .await?;
                        rebuild_search_for_tag(&mut tx, &canonical.id).await?;
                        let label = win_label.to_string();
                        super::sync::commit_remote(tx).await?;
                        return Ok(TagReconcileOutcome::Applied {
                            canonical_id: canonical.id,
                            label,
                        });
                    }
                    super::sync::commit_remote(tx).await?;
                    return Ok(TagReconcileOutcome::Ignored);
                } else {
                    // The aliased tag was independently renamed to a different label.
                    sqlx::query("DELETE FROM text_context_aliases WHERE alias_id = ?")
                        .bind(&incoming.id)
                        .execute(&mut *tx)
                        .await?;
                }
            }
        }

        // 4. Check for concurrent creation collision on `normalized_label`.
        let existing_by_label: Option<SyncTag> = sqlx::query_as(
            "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
             FROM text_contexts WHERE normalized_label = ?",
        )
        .bind(&incoming.normalized_label)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some(existing) = existing_by_label {
            let outcome = merge_incoming_into_existing(&mut tx, &incoming, &existing).await?;
            super::sync::commit_remote(tx).await?;
            return Ok(outcome);
        }

        // 5. Fresh insert with no conflict.
        sqlx::query(
            "INSERT INTO text_contexts
                (id, label, normalized_label, created_at, updated_at, updated_by_device_id)
             VALUES (?, ?, ?, ?, ?, ?)",
        )
        .bind(&incoming.id)
        .bind(&incoming.label)
        .bind(&incoming.normalized_label)
        .bind(&incoming.created_at)
        .bind(&incoming.updated_at)
        .bind(&incoming.updated_by_device_id)
        .execute(&mut *tx)
        .await?;

        super::sync::commit_remote(tx).await?;
        Ok(TagReconcileOutcome::Applied {
            canonical_id: incoming.id,
            label: incoming.label,
        })
    }

    /// Applies a remote `tag_delete` using deterministic reconciliation rules (`#93`).
    ///
    /// Delete wins against a concurrent rename/upsert iff
    /// `(delete.deleted_at, delete.device_id) >= (tag.updated_at, tag.updated_by_device_id)`.
    /// Detaches all `capture_contexts` referencing the tag before deleting it so
    /// no dangling note-tag associations are left behind.
    pub async fn apply_remote_tag_delete(
        &self,
        delete: &SyncTagDelete,
    ) -> CoreResult<TagReconcileOutcome> {
        self.apply_remote_tag_delete_with_hlc(delete, None).await
    }

    /// Pass the mailbox operation timestamp when ingesting a stamped change.
    pub async fn apply_remote_tag_delete_with_hlc(
        &self,
        delete: &SyncTagDelete,
        hlc: Option<&str>,
    ) -> CoreResult<TagReconcileOutcome> {
        let mut tx = self.begin_remote(hlc).await?;

        let current: Option<SyncTag> = sqlx::query_as(
            "SELECT id, label, normalized_label, created_at, updated_at, updated_by_device_id
             FROM text_contexts WHERE id = ?",
        )
        .bind(&delete.id)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some(current) = current {
            let cmp = cmp_tag_revision(
                (&delete.deleted_at, &delete.device_id),
                (&current.updated_at, &current.updated_by_device_id),
            );
            if cmp == std::cmp::Ordering::Less {
                super::sync::commit_remote(tx).await?;
                return Ok(TagReconcileOutcome::Ignored);
            }

            let affected_notes: Vec<(String, String)> = sqlx::query_as(
                "SELECT DISTINCT notes.id, notes.body
                 FROM live_notes AS notes
                 JOIN capture_contexts ON capture_contexts.note_id = notes.id
                 WHERE capture_contexts.text_context_id = ?",
            )
            .bind(&delete.id)
            .fetch_all(&mut *tx)
            .await?;

            sqlx::query("DELETE FROM capture_contexts WHERE text_context_id = ?")
                .bind(&delete.id)
                .execute(&mut *tx)
                .await?;

            sqlx::query("DELETE FROM text_contexts WHERE id = ?")
                .bind(&delete.id)
                .execute(&mut *tx)
                .await?;

            sqlx::query(
                "INSERT OR REPLACE INTO sync_tombstones
                    (entity_type, entity_id, deleted_at, deleted_by_device_id)
                 VALUES ('text_context', ?, ?, ?)",
            )
            .bind(&delete.id)
            .bind(&delete.deleted_at)
            .bind(&delete.device_id)
            .execute(&mut *tx)
            .await?;

            for (note_id, body) in affected_notes {
                upsert_note_search_index(&mut tx, &note_id, &body).await?;
            }

            super::sync::commit_remote(tx).await?;
            return Ok(TagReconcileOutcome::Deleted {
                id: delete.id.clone(),
            });
        }

        // Tag is not currently live; check existing tombstone and clean any alias.
        let existing_tombstone: Option<(String, String)> = sqlx::query_as(
            "SELECT deleted_at, deleted_by_device_id
             FROM sync_tombstones
             WHERE entity_type = 'text_context' AND entity_id = ?",
        )
        .bind(&delete.id)
        .fetch_optional(&mut *tx)
        .await?;

        if let Some((tomb_at, tomb_dev)) = existing_tombstone
            && cmp_tag_revision((&delete.deleted_at, &delete.device_id), (&tomb_at, &tomb_dev))
                != std::cmp::Ordering::Greater
        {
            super::sync::commit_remote(tx).await?;
            return Ok(TagReconcileOutcome::Ignored);
        }

        sqlx::query("DELETE FROM text_context_aliases WHERE alias_id = ?")
            .bind(&delete.id)
            .execute(&mut *tx)
            .await?;

        sqlx::query(
            "INSERT OR REPLACE INTO sync_tombstones
                (entity_type, entity_id, deleted_at, deleted_by_device_id)
             VALUES ('text_context', ?, ?, ?)",
        )
        .bind(&delete.id)
        .bind(&delete.deleted_at)
        .bind(&delete.device_id)
        .execute(&mut *tx)
        .await?;

        super::sync::commit_remote(tx).await?;
        Ok(TagReconcileOutcome::Deleted {
            id: delete.id.clone(),
        })
    }

    pub async fn refresh_failed_url_titles(&self) -> CoreResult<()> {
        self.enqueue_url_title_refresh(UrlTitleRefreshScope::Failed)
            .await
    }

    pub async fn refresh_all_url_titles(&self) -> CoreResult<()> {
        self.enqueue_url_title_refresh(UrlTitleRefreshScope::All)
            .await
    }

    /// Picks and processes the oldest pending URL title job.
    /// Returns `Ok(Some(ProcessedUrlTitleJob))` when a job was processed, or `Ok(None)` when idle.
    pub async fn process_next_url_title_job(&self) -> CoreResult<Option<ProcessedUrlTitleJob>> {
        let Some(fetcher) = self.url_title_fetcher.as_deref() else {
            return Ok(None);
        };
        let mut tx = self.begin_immediate().await?;
        let job_url: Option<String> = sqlx::query_scalar(
            "SELECT url
             FROM url_title_jobs
             WHERE status = 'pending'
             ORDER BY scheduled_at ASC, url ASC
             LIMIT 1",
        )
        .fetch_optional(&mut *tx)
        .await?;

        let Some(url) = job_url else {
            tx.rollback().await?;
            return Ok(None);
        };

        let now = now_timestamp();
        sqlx::query(
            "UPDATE url_title_jobs
             SET status = ?,
                 started_at = ?,
                 attempt_count = attempt_count + 1,
                 updated_at = ?
             WHERE url = ?",
        )
        .bind(UrlTitleJobStatus::InProgress.as_str())
        .bind(&now)
        .bind(&now)
        .bind(&url)
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;

        let metadata = fetch_url_metadata(fetcher, &url).await;
        let mut tx = self.begin_immediate().await?;
        apply_url_metadata_to_existing_contexts(&mut tx, &url, &metadata).await?;
        let job_status = if metadata.status == UrlTitleStatus::Failed {
            UrlTitleJobStatus::Failed
        } else {
            UrlTitleJobStatus::Completed
        };
        finalize_url_title_job(&mut tx, &url, job_status, metadata.error.as_deref()).await?;

        let affected_notes: Vec<(String, String)> = sqlx::query_as(
            "SELECT notes.id, notes.body
             FROM live_notes AS notes
             JOIN capture_contexts ON capture_contexts.note_id = notes.id
             WHERE capture_contexts.context_type = 'url'
               AND capture_contexts.url_value = ?
             GROUP BY notes.id, notes.body",
        )
        .bind(&url)
        .fetch_all(&mut *tx)
        .await?;

        for (note_id, body) in affected_notes {
            upsert_note_search_index(&mut tx, &note_id, &body).await?;
        }

        tx.commit().await?;

        Ok(Some(ProcessedUrlTitleJob {
            url,
            display_label: metadata.display_label,
            status: metadata.status.as_str().to_string(),
        }))
    }

    pub async fn lookup_url_labels(&self, urls: &[String]) -> CoreResult<Vec<UrlLabelLookup>> {
        let mut results = Vec::new();

        for url in urls {
            let row: Option<(Option<String>, Option<String>)> = sqlx::query_as(
                "SELECT url_label, url_title_status
                 FROM capture_contexts
                 WHERE context_type = 'url'
                   AND url_value = ?
                 ORDER BY COALESCE(url_title_fetched_at, updated_at) DESC, id DESC
                 LIMIT 1",
            )
            .bind(url)
            .fetch_optional(&self.pool)
            .await?;

            if let Some((display_label, status)) = row {
                results.push(UrlLabelLookup {
                    url: url.clone(),
                    display_label,
                    status: status.unwrap_or_else(|| "pending".into()),
                });
            }
        }

        Ok(results)
    }

    pub async fn export_notes_markdown(&self, note_ids: &[String]) -> CoreResult<String> {
        if note_ids.is_empty() {
            return Err(CoreError::Invalid(
                "at least one note must be selected".into(),
            ));
        }

        let mut query =
            QueryBuilder::<Sqlite>::new("SELECT id, body FROM live_notes AS notes WHERE id IN (");
        let mut separated = query.separated(", ");

        for note_id in note_ids {
            separated.push_bind(note_id);
        }

        separated.push_unseparated(") ORDER BY created_at ASC, id ASC");

        let rows: Vec<ExportNoteRow> = query.build_query_as().fetch_all(&self.pool).await?;

        let mut rendered_notes = Vec::with_capacity(rows.len());

        for row in rows {
            let capture_contexts = sqlx::query_as::<_, CaptureContextRow>(
                "SELECT
                    capture_contexts.id,
                    capture_contexts.note_id,
                    capture_contexts.context_type,
                    capture_contexts.text_context_id,
                    COALESCE(text_contexts.label, capture_contexts.text_value) AS text_value,
                    capture_contexts.url_value,
                    capture_contexts.url_label,
                    capture_contexts.url_title_status,
                    capture_contexts.url_title_error,
                    capture_contexts.url_title_fetched_at,
                    capture_contexts.source_path,
                    capture_contexts.managed_path,
                    capture_contexts.image_sha256,
                    capture_contexts.quote,
                    capture_contexts.source_label, capture_contexts.source_uri, capture_contexts.media_artist, capture_contexts.media_position_ms,
                    capture_contexts.created_at,
                    capture_contexts.updated_at
                 FROM capture_contexts
                 LEFT JOIN text_contexts ON text_contexts.id = capture_contexts.text_context_id
                 WHERE note_id = ?
                 ORDER BY capture_contexts.sort_order NULLS LAST, capture_contexts.created_at ASC, capture_contexts.id ASC",
            )
            .bind(&row.id)
            .fetch_all(&self.pool)
            .await?;

            rendered_notes.push(render_export_note(row.body, capture_contexts));
        }

        Ok(rendered_notes.join("\n\n---\n\n"))
    }

    async fn load_text_context_rows(&self) -> CoreResult<Vec<TextContextRow>> {
        Ok(sqlx::query_as::<_, TextContextRow>(
            "SELECT
                capture_contexts.note_id,
                COALESCE(text_contexts.label, capture_contexts.text_value) AS text_value
             FROM capture_contexts
             LEFT JOIN text_contexts ON text_contexts.id = capture_contexts.text_context_id
             WHERE context_type = 'text'
             ORDER BY capture_contexts.sort_order NULLS LAST, capture_contexts.created_at ASC, capture_contexts.id ASC",
        )
        .fetch_all(&self.pool)
        .await?)
    }

    async fn enqueue_url_title_refresh(&self, scope: UrlTitleRefreshScope) -> CoreResult<()> {
        let mut tx = self.begin_immediate().await?;
        let rows: Vec<(String,)> = sqlx::query_as(match scope {
            UrlTitleRefreshScope::Failed => {
                "SELECT DISTINCT url_value
                 FROM capture_contexts
                 WHERE context_type = 'url'
                   AND url_value IS NOT NULL
                   AND COALESCE(url_title_status, '') = 'failed'"
            }
            UrlTitleRefreshScope::All => {
                "SELECT DISTINCT url_value
                 FROM capture_contexts
                 WHERE context_type = 'url'
                   AND url_value IS NOT NULL"
            }
        })
        .fetch_all(&mut *tx)
        .await?;

        for (url,) in rows {
            enqueue_url_title_job(&mut tx, &url, UrlTitleJobStatus::Pending).await?;
            sqlx::query(
                "UPDATE capture_contexts
                 SET url_title_status = 'pending',
                     url_title_error = NULL,
                     updated_at = ?
                 WHERE context_type = 'url' AND url_value = ?",
            )
            .bind(now_timestamp())
            .bind(&url)
            .execute(&mut *tx)
            .await?;
        }

        tx.commit().await?;
        Ok(())
    }
}

#[derive(Clone, Copy)]
enum UrlTitleRefreshScope {
    Failed,
    All,
}

#[derive(sqlx::FromRow)]
struct NoteRow {
    id: String,
    body: String,
    content_hash: String,
    reviewed_at: Option<String>,
    last_opened_at: Option<String>,
    created_at: String,
    updated_at: String,
}

#[derive(sqlx::FromRow)]
struct CaptureContextRow {
    id: String,
    note_id: String,
    context_type: String,
    text_context_id: Option<String>,
    text_value: Option<String>,
    url_value: Option<String>,
    url_label: Option<String>,
    url_title_status: Option<String>,
    url_title_error: Option<String>,
    url_title_fetched_at: Option<String>,
    source_path: Option<String>,
    managed_path: Option<String>,
    image_sha256: Option<String>,
    quote: Option<String>,
    source_label: Option<String>,
    source_uri: Option<String>,
    media_artist: Option<String>,
    media_position_ms: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl CaptureContextRow {
    fn into_domain(self) -> CoreResult<CaptureContext> {
        Ok(CaptureContext {
            id: self.id,
            note_id: self.note_id,
            kind: parse_context_kind(&self.context_type)?,
            text_context_id: self.text_context_id,
            text_value: self.text_value,
            url_value: self.url_value,
            display_label: self.source_label.or(self.url_label),
            source_uri: self.source_uri,
            media_artist: self.media_artist,
            media_position_ms: self.media_position_ms,

            url_title_status: self.url_title_status,
            url_title_error: self.url_title_error,
            url_title_fetched_at: self.url_title_fetched_at,
            source_path: self.source_path,
            managed_path: self.managed_path,
            image_sha256: self.image_sha256,
            quote: self.quote,
            created_at: self.created_at,
            updated_at: self.updated_at,
        })
    }
}

#[derive(sqlx::FromRow)]
struct RecentNoteRow {
    id: String,
    body: String,
    last_opened_at: Option<String>,
    created_at: String,
    updated_at: String,
    reviewed_at: Option<String>,
}

/// Computes a half-open UTC epoch window `[start, end)` padded by ±1 UTC day
/// around `[from, to]`. Because every real timezone offset is strictly within
/// ±24 hours, every instant that maps to a local date in `[from, to]` falls
/// inside this window without needing to resolve local midnight across DST.
fn padded_utc_epoch_bounds(from: NaiveDate, to: NaiveDate) -> CoreResult<(i64, i64)> {
    if from > to {
        return Err(CoreError::Invalid(format!(
            "calendar date range is inverted: {from} > {to}"
        )));
    }

    let padded_start = from
        .checked_sub_days(Days::new(1))
        .ok_or_else(|| CoreError::Invalid(format!("calendar start date out of bounds: {from}")))?;
    let padded_end_exclusive = to
        .checked_add_days(Days::new(2))
        .ok_or_else(|| CoreError::Invalid(format!("calendar end date out of bounds: {to}")))?;

    let start_epoch = padded_start
        .and_hms_opt(0, 0, 0)
        .expect("00:00:00 is always valid")
        .and_utc()
        .timestamp();
    let end_epoch = padded_end_exclusive
        .and_hms_opt(0, 0, 0)
        .expect("00:00:00 is always valid")
        .and_utc()
        .timestamp();

    Ok((start_epoch, end_epoch))
}

#[derive(sqlx::FromRow)]
struct ExportNoteRow {
    id: String,
    body: String,
}

#[derive(sqlx::FromRow)]
struct TextContextRow {
    note_id: String,
    text_value: Option<String>,
}

#[derive(sqlx::FromRow)]
struct EditableTextContextRow {
    id: String,
    label: String,
    normalized_label: String,
    use_count: i64,
}

struct KnownTextContextSummary {
    label: String,
    normalized_label: String,
    use_count: i64,
}

#[derive(sqlx::FromRow)]
struct NoteSearchRow {
    id: String,
    body: String,
    preview: String,
    last_opened_at: Option<String>,
    updated_at: String,
    reviewed_at: Option<String>,
    highlighted_tags: String,
}

impl NoteSearchRow {
    fn into_domain(self, text_context_labels: Vec<String>) -> NoteSearchResult {
        let preview = if self.preview.trim().is_empty() {
            HighlightedText::plain(preview_text(&self.body))
        } else {
            parse_highlighted_text(&self.preview)
        };

        NoteSearchResult {
            id: self.id,
            preview,
            last_opened_at: self.last_opened_at,
            updated_at: self.updated_at,
            matched_tags: parse_highlighted_tags(&self.highlighted_tags),
            text_context_labels,
            reviewed: self.reviewed_at.is_some(),
        }
    }
}

async fn load_note_capture_contexts_with<'e, E>(
    executor: E,
    note_id: &str,
) -> CoreResult<Vec<CaptureContext>>
where
    E: sqlx::Executor<'e, Database = Sqlite>,
{
    sqlx::query_as::<_, CaptureContextRow>(
        "SELECT
            capture_contexts.id,
            capture_contexts.note_id,
            capture_contexts.context_type,
            capture_contexts.text_context_id,
            COALESCE(text_contexts.label, capture_contexts.text_value) AS text_value,
            capture_contexts.url_value,
            capture_contexts.url_label,
            capture_contexts.url_title_status,
            capture_contexts.url_title_error,
            capture_contexts.url_title_fetched_at,
            capture_contexts.source_path,
            capture_contexts.managed_path,
            capture_contexts.image_sha256,
            capture_contexts.quote,
            capture_contexts.source_label, capture_contexts.source_uri, capture_contexts.media_artist, capture_contexts.media_position_ms,
            capture_contexts.created_at,
            capture_contexts.updated_at
         FROM capture_contexts
         LEFT JOIN text_contexts ON text_contexts.id = capture_contexts.text_context_id
         WHERE note_id = ?
         ORDER BY capture_contexts.sort_order NULLS LAST, capture_contexts.created_at ASC, capture_contexts.id ASC",
    )
    .bind(note_id)
    .fetch_all(executor)
    .await?
    .into_iter()
    .map(CaptureContextRow::into_domain)
    .collect()
}

#[derive(Debug, PartialEq, Eq)]
struct NonTextContentSignature {
    sources: Vec<SourceCapture>,
    urls: Vec<(String, Option<String>)>,
    images: Vec<String>,
}

fn canonical_or_raw_path(path: &str) -> String {
    std::fs::canonicalize(path)
        .map(|p| p.display().to_string())
        .unwrap_or_else(|_| path.to_string())
}

fn non_text_content_signature(contexts: &[CaptureContext]) -> NonTextContentSignature {
    let mut sources = Vec::new();
    let mut urls = Vec::new();
    let mut images = Vec::new();

    for ctx in contexts {
        match ctx.kind {
            CaptureContextKind::Source => sources.extend(ctx.source()),
            CaptureContextKind::Text => {}
            CaptureContextKind::Url => {
                let url = ctx.url_value.as_deref().unwrap_or("").trim().to_string();
                let quote = ctx
                    .quote
                    .as_deref()
                    .map(str::trim)
                    .filter(|q| !q.is_empty())
                    .map(str::to_string);
                urls.push((url, quote));
            }
            CaptureContextKind::Image => {
                let path = ctx
                    .managed_path
                    .as_deref()
                    .or(ctx.source_path.as_deref())
                    .map(canonical_or_raw_path)
                    .unwrap_or_default();
                images.push(path);
            }
        }
    }

    urls.sort();
    images.sort();
    sources.sort();
    NonTextContentSignature {
        sources,
        urls,
        images,
    }
}

fn domain_context_to_hash_input(ctx: &CaptureContext) -> Option<CaptureContextInput> {
    match ctx.kind {
        CaptureContextKind::Source => ctx.source().map(CaptureContextInput::Source),
        CaptureContextKind::Text => {
            let text = ctx.text_value.as_deref()?.trim();
            if text.is_empty() {
                return None;
            }
            Some(CaptureContextInput::Text {
                text: text.to_string(),
            })
        }
        CaptureContextKind::Url => {
            let url = ctx.url_value.as_deref()?.trim();
            if url.is_empty() {
                return None;
            }
            Some(CaptureContextInput::Url {
                url: url.to_string(),
                display_label: ctx
                    .display_label
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string),
                quote: ctx
                    .quote
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string),
            })
        }
        CaptureContextKind::Image => {
            if let Some(managed_path) = ctx.managed_path.as_ref() {
                Some(CaptureContextInput::ImageManaged {
                    managed_path: managed_path.clone(),
                })
            } else {
                ctx.source_path
                    .as_ref()
                    .map(|source_path| CaptureContextInput::ImageFile {
                        source_path: source_path.clone(),
                    })
            }
        }
    }
}

fn render_export_note(body: String, capture_contexts: Vec<CaptureContextRow>) -> String {
    if capture_contexts.is_empty() {
        return body;
    }

    let context_lines = capture_contexts
        .into_iter()
        .map(export_context_label)
        .collect::<Vec<_>>()
        .join("\n");

    format!("Context:\n{context_lines}\n\n{body}")
}

fn export_context_label(context: CaptureContextRow) -> String {
    match context.context_type.as_str() {
        "text" => format!("- {}", context.text_value.unwrap_or_default()),
        "source" => {
            let label = [
                context.source_label,
                context.media_artist,
                context.source_uri,
                context.media_position_ms.map(|ms| format!("{ms} ms")),
            ]
            .into_iter()
            .flatten()
            .collect::<Vec<_>>()
            .join(" · ");
            match context.quote {
                Some(quote) => format!("- {label}\n  > {quote}"),
                None => format!("- {label}"),
            }
        }
        "url" => match context.quote {
            Some(quote) => format!(
                "- [{}]({})\n  > {quote}",
                context.url_label.as_deref().unwrap_or("source"),
                context.url_value.unwrap_or_default()
            ),
            None => format!(
                "- {}",
                context
                    .url_label
                    .unwrap_or_else(|| context.url_value.unwrap_or_default())
            ),
        },
        "image" => format!(
            "- image: {}",
            context
                .managed_path
                .or(context.source_path)
                .and_then(|path| Path::new(&path)
                    .file_name()
                    .and_then(OsStr::to_str)
                    .map(str::to_string))
                .unwrap_or_else(|| "image".to_string())
        ),
        _ => "- context".to_string(),
    }
}

fn normalized_text_label(value: Option<&str>) -> Option<(String, String)> {
    let trimmed = value?.trim();
    if trimmed.is_empty() {
        return None;
    }

    Some((trimmed.to_string(), trimmed.to_lowercase()))
}

pub(super) async fn upsert_note_search_index(
    connection: &mut sqlx::SqliteConnection,
    note_id: &str,
    body: &str,
) -> CoreResult<()> {
    let tags = strip_highlight_sentinels(&searchable_tag_text(connection, note_id).await?);
    let clean_body = strip_highlight_sentinels(body);

    sqlx::query("DELETE FROM note_search WHERE note_id = ?")
        .bind(note_id)
        .execute(&mut *connection)
        .await?;

    sqlx::query("INSERT INTO note_search (note_id, body, tags) VALUES (?, ?, ?)")
        .bind(note_id)
        .bind(&clean_body)
        .bind(&tags)
        .execute(&mut *connection)
        .await?;

    Ok(())
}

async fn searchable_tag_text(
    connection: &mut sqlx::SqliteConnection,
    note_id: &str,
) -> CoreResult<String> {
    let rows: Vec<(String,)> = sqlx::query_as(
        "SELECT
            CASE
                WHEN capture_contexts.context_type = 'text' THEN trim(COALESCE(text_contexts.label, capture_contexts.text_value, ''))
                WHEN capture_contexts.context_type = 'source' THEN rtrim(
                    COALESCE(source_label, '') || ' ' || COALESCE(media_artist, '') || ' ' ||
                    COALESCE(source_uri, '') || COALESCE(' ||| ❝ ' || REPLACE(quote, '|||', '|'), ''))
                WHEN capture_contexts.context_type = 'url' THEN trim(COALESCE(capture_contexts.url_label, capture_contexts.url_value, '') || COALESCE(' ||| ❝ ' || REPLACE(capture_contexts.quote, '|||', '|'), ''))
                ELSE ''
            END AS value
         FROM capture_contexts
         LEFT JOIN text_contexts ON text_contexts.id = capture_contexts.text_context_id
         WHERE capture_contexts.note_id = ?
           AND capture_contexts.context_type IN ('text', 'url', 'source')
         ORDER BY capture_contexts.sort_order NULLS LAST, capture_contexts.created_at ASC, capture_contexts.id ASC",
    )
    .bind(note_id)
    .fetch_all(&mut *connection)
    .await?;

    Ok(rows
        .into_iter()
        .map(|(value,)| value)
        .filter(|value| !value.is_empty())
        .collect::<Vec<_>>()
        .join(" ||| "))
}

fn truncate_excerpt(body: &str, max_chars: usize) -> String {
    let trimmed = body.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_string();
    }
    let prefix: String = trimmed.chars().take(max_chars).collect();
    format!("{}…", prefix.trim_end())
}

fn build_fts_match_query(query: &str) -> Option<String> {
    let tokens: Vec<String> = query
        .split(|character: char| !character.is_alphanumeric())
        .filter(|token| !token.is_empty())
        .map(|token| format!("\"{}\"*", token.replace('"', "\"\"")))
        .collect();

    if tokens.is_empty() {
        None
    } else {
        Some(tokens.join(" "))
    }
}

fn parse_highlighted_tags(value: &str) -> Vec<MatchedTag> {
    value
        .split(" ||| ")
        .filter_map(|tag| {
            let trimmed = tag.trim();
            // Quoted passages (❝) are searchable but far too long for a chip.
            if trimmed.starts_with('❝') || !trimmed.contains(HIGHLIGHT_START) {
                return None;
            }

            Some(MatchedTag {
                text: parse_highlighted_text(trimmed),
            })
        })
        .collect()
}

fn matches_input(paths: &AppPaths, old: &CaptureContext, input: &CaptureContextInput) -> bool {
    match input {
        CaptureContextInput::Source(source) => old.source().as_ref() == Some(source),
        CaptureContextInput::Text { text } => {
            old.kind == CaptureContextKind::Text
                && old
                    .text_value
                    .as_deref()
                    .is_some_and(|label| label.trim().to_lowercase() == text.trim().to_lowercase())
        }
        CaptureContextInput::Url {
            url,
            display_label,
            quote,
        } => {
            old.url_value.as_deref() == Some(url.trim())
                && old.quote.as_deref() == quote.as_deref().map(str::trim).filter(|q| !q.is_empty())
                && display_label
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .is_none_or(|label| old.display_label.as_deref() == Some(label))
        }
        CaptureContextInput::ImageFile { source_path } => {
            old.source_path.as_ref() == Some(source_path)
                || old.managed_path.as_ref() == Some(source_path)
        }
        CaptureContextInput::ImageManaged { managed_path } => {
            validate_managed_image_path(paths, managed_path).is_ok_and(|path| {
                old.managed_path.as_deref().map(Path::new) == Some(path.as_path())
            })
        }
        CaptureContextInput::ImagePasted { bytes, .. } => {
            if let Some(existing_hash) = old.image_sha256.as_deref() {
                return existing_hash == sha256_hex(bytes.as_ref());
            }
            old.managed_path
                .as_ref()
                .and_then(|path| validate_managed_image_path(paths, path).ok())
                .is_some_and(|path| std::fs::read(path).is_ok_and(|stored| stored == bytes.as_ref()))
        }
    }
}

async fn persist_capture_context(
    paths: &AppPaths,
    connection: &mut sqlx::SqliteConnection,
    note_id: &str,
    input: &CaptureContextInput,
) -> CoreResult<CaptureContext> {
    let now = now_timestamp();
    let id = Uuid::new_v4().to_string();

    let context = match input {
        CaptureContextInput::Source(source) => CaptureContext {
            id,
            note_id: note_id.to_string(),
            kind: CaptureContextKind::Source,
            text_context_id: None,
            text_value: None,
            url_value: None,
            display_label: source.label.clone(),
            url_title_status: None,
            url_title_error: None,
            url_title_fetched_at: None,
            source_path: None,
            managed_path: None,
            image_sha256: None,
            quote: source.quote.clone(),
            source_uri: source.uri.clone(),
            media_artist: source.media_artist.clone(),
            media_position_ms: source.media_position_ms,
            created_at: now.clone(),
            updated_at: now,
        },
        CaptureContextInput::Text { text } => CaptureContext {
            id,
            note_id: note_id.to_string(),
            kind: CaptureContextKind::Text,
            text_context_id: Some(find_or_create_text_context(connection, text.trim()).await?),
            text_value: None,
            url_value: None,
            display_label: None,
            url_title_status: None,
            url_title_error: None,
            url_title_fetched_at: None,
            source_path: None,
            managed_path: None,
            image_sha256: None,
            source_uri: None,
            media_artist: None,
            media_position_ms: None,
            quote: None,
            created_at: now.clone(),
            updated_at: now,
        },
        CaptureContextInput::Url {
            url,
            display_label,
            quote,
        } => {
            let trimmed_url = url.trim().to_string();
            let pre_captured_label = display_label
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string);

            let metadata = if let Some(label) = pre_captured_label {
                UrlTitleMetadata {
                    display_label: Some(label),
                    status: UrlTitleStatus::Resolved,
                    error: None,
                    fetched_at: Some(now.clone()),
                }
            } else if !(trimmed_url.starts_with("http://") || trimmed_url.starts_with("https://")) {
                UrlTitleMetadata {
                    display_label: Some(crate::logic::contexts::url_display_host(&trimmed_url)),
                    status: UrlTitleStatus::Resolved,
                    error: None,
                    fetched_at: Some(now.clone()),
                }
            } else {
                match find_existing_url_metadata(connection, &trimmed_url).await? {
                    Some(existing)
                        if matches!(
                            existing.status,
                            UrlTitleStatus::Resolved
                                | UrlTitleStatus::EmptyTitle
                                | UrlTitleStatus::NonHtml
                        ) =>
                    {
                        existing
                    }
                    _ => pending_url_title_metadata(),
                }
            };

            CaptureContext {
                id,
                note_id: note_id.to_string(),
                kind: CaptureContextKind::Url,
                text_context_id: None,
                text_value: None,
                url_value: Some(trimmed_url),
                display_label: metadata.display_label,
                url_title_status: Some(metadata.status.as_str().to_string()),
                url_title_error: metadata.error,
                url_title_fetched_at: metadata.fetched_at,
                source_path: None,
                managed_path: None,
                image_sha256: None,
                source_uri: None,
                media_artist: None,
                media_position_ms: None,
                quote: quote
                    .as_deref()
                    .map(str::trim)
                    .filter(|q| !q.is_empty())
                    .map(str::to_string),
                created_at: now.clone(),
                updated_at: now,
            }
        }
        CaptureContextInput::ImageFile { source_path } => {
            // If `source_path` is already inside managed storage, reuse it instead of re-copying.
            let (final_managed, final_source, sha256) =
                if let Ok(existing_managed) = validate_managed_image_path(paths, source_path) {
                    let sha256 = sha256_file_hex(&existing_managed)?;
                    (existing_managed.display().to_string(), None, sha256)
                } else {
                    let source = Path::new(source_path);
                    let sha256 = sha256_file_hex(source)?;
                    let managed_path = if let Some(existing) =
                        find_existing_managed_image_by_hash(connection, paths, &sha256).await?
                    {
                        existing
                    } else {
                        let extension =
                            sanitize_image_extension(source.extension().and_then(OsStr::to_str));
                        let target = content_hashed_image_path(paths, &sha256, &extension);
                        copy_content_hashed_file(source, &target)?;
                        target
                    };
                    (
                        managed_path.display().to_string(),
                        Some(source_path.clone()),
                        sha256,
                    )
                };

            CaptureContext {
                id,
                note_id: note_id.to_string(),
                kind: CaptureContextKind::Image,
                text_context_id: None,
                text_value: None,
                url_value: None,
                display_label: None,
                url_title_status: None,
                url_title_error: None,
                url_title_fetched_at: None,
                source_path: final_source,
                managed_path: Some(final_managed),
                image_sha256: Some(sha256),
                source_uri: None,
                media_artist: None,
                media_position_ms: None,
                quote: None,
                created_at: now.clone(),
                updated_at: now,
            }
        }
        CaptureContextInput::ImageManaged { managed_path } => {
            let validated_path = validate_managed_image_path(paths, managed_path)?;
            let sha256 = sha256_file_hex(&validated_path)?;

            CaptureContext {
                id,
                note_id: note_id.to_string(),
                kind: CaptureContextKind::Image,
                text_context_id: None,
                text_value: None,
                url_value: None,
                display_label: None,
                url_title_status: None,
                url_title_error: None,
                url_title_fetched_at: None,
                source_path: None,
                managed_path: Some(validated_path.display().to_string()),
                image_sha256: Some(sha256),
                source_uri: None,
                media_artist: None,
                media_position_ms: None,
                quote: None,
                created_at: now.clone(),
                updated_at: now,
            }
        }
        CaptureContextInput::ImagePasted {
            bytes,
            mime_type,
            file_name,
        } => {
            let sha256 = sha256_hex(bytes.as_ref());
            let managed_path = if let Some(existing) =
                find_existing_managed_image_by_hash(connection, paths, &sha256).await?
            {
                existing
            } else {
                let extension =
                    sanitize_image_extension(Some(&image_extension(file_name.as_deref(), mime_type)));
                let target = content_hashed_image_path(paths, &sha256, &extension);
                write_content_hashed_bytes(&target, bytes.as_ref())?;
                target
            };

            CaptureContext {
                id,
                note_id: note_id.to_string(),
                kind: CaptureContextKind::Image,
                text_context_id: None,
                text_value: None,
                url_value: None,
                display_label: None,
                url_title_status: None,
                url_title_error: None,
                url_title_fetched_at: None,
                source_path: None,
                managed_path: Some(managed_path.display().to_string()),
                image_sha256: Some(sha256),
                source_uri: None,
                media_artist: None,
                media_position_ms: None,
                quote: None,
                created_at: now.clone(),
                updated_at: now,
            }
        }
    };

    Ok(context)
}

/// Computes the 64-character lowercase hex SHA-256 digest of raw bytes,
/// matching `plaintext_sha256` in `docs/sync-mailbox-spec.md` §2.
pub fn sha256_hex(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

/// Streams a file from disk and returns its 64-character lowercase hex SHA-256 digest.
pub fn sha256_file_hex(path: &Path) -> std::io::Result<String> {
    let mut file = std::fs::File::open(path)?;
    let mut hasher = Sha256::new();
    std::io::copy(&mut file, &mut hasher)?;
    Ok(format!("{:x}", hasher.finalize()))
}

fn sanitize_image_extension(ext: Option<&str>) -> String {
    let cleaned: String = ext
        .unwrap_or_default()
        .trim()
        .trim_start_matches('.')
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(16)
        .map(|c| c.to_ascii_lowercase())
        .collect();
    match cleaned.as_str() {
        "" => "bin".to_string(),
        "jpeg" => "jpg".to_string(),
        _ => cleaned,
    }
}

fn content_hashed_image_path(paths: &AppPaths, sha256: &str, extension: &str) -> PathBuf {
    let base = std::fs::canonicalize(&paths.images_dir).unwrap_or_else(|_| paths.images_dir.clone());
    base.join(format!("{sha256}.{extension}"))
}

fn write_content_hashed_bytes(target: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if target.is_file() {
        return Ok(());
    }
    let parent = target.parent().ok_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::InvalidInput, "missing managed image dir")
    })?;
    std::fs::create_dir_all(parent)?;
    let tmp = parent.join(format!(".tmp-{}", Uuid::new_v4()));
    std::fs::write(&tmp, bytes)?;
    if let Err(err) = std::fs::rename(&tmp, target) {
        let _ = std::fs::remove_file(&tmp);
        if !target.is_file() {
            return Err(err);
        }
    }
    Ok(())
}

fn copy_content_hashed_file(source: &Path, target: &Path) -> std::io::Result<()> {
    if target.is_file() {
        return Ok(());
    }
    let parent = target.parent().ok_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::InvalidInput, "missing managed image dir")
    })?;
    std::fs::create_dir_all(parent)?;
    let tmp = parent.join(format!(".tmp-{}", Uuid::new_v4()));
    std::fs::copy(source, &tmp)?;
    if let Err(err) = std::fs::rename(&tmp, target) {
        let _ = std::fs::remove_file(&tmp);
        if !target.is_file() {
            return Err(err);
        }
    }
    Ok(())
}

async fn find_existing_managed_image_by_hash(
    connection: &mut sqlx::SqliteConnection,
    paths: &AppPaths,
    sha256: &str,
) -> CoreResult<Option<PathBuf>> {
    let existing_paths: Vec<String> = sqlx::query_scalar(
        "SELECT managed_path FROM capture_contexts
         WHERE image_sha256 = ? AND managed_path IS NOT NULL
         ORDER BY created_at ASC, id ASC",
    )
    .bind(sha256)
    .fetch_all(&mut *connection)
    .await?;

    for path in existing_paths {
        if let Ok(validated) = validate_managed_image_path(paths, &path)
            && validated.is_file()
        {
            return Ok(Some(validated));
        }
    }
    Ok(None)
}

pub(crate) async fn migrate_legacy_managed_images_on_pool(
    pool: &SqlitePool,
    paths: &AppPaths,
) -> CoreResult<ImageMigrationReport> {
    let legacy_rows: Vec<(String, String)> = sqlx::query_as(
        "SELECT id, managed_path
         FROM capture_contexts
         WHERE context_type = 'image'
           AND managed_path IS NOT NULL
           AND image_sha256 IS NULL
         ORDER BY created_at ASC, id ASC",
    )
    .fetch_all(pool)
    .await?;

    if legacy_rows.is_empty() {
        return Ok(ImageMigrationReport::default());
    }

    let mut report = ImageMigrationReport::default();
    let mut legacy_cleanup_candidates: Vec<(String, PathBuf)> = Vec::new();

    for (context_id, raw_managed_path) in legacy_rows {
        let Ok(existing_path) = validate_managed_image_path(paths, &raw_managed_path) else {
            report.skipped_missing += 1;
            continue;
        };
        if !existing_path.is_file() {
            report.skipped_missing += 1;
            continue;
        }

        let sha256 = match sha256_file_hex(&existing_path) {
            Ok(hash) => hash,
            Err(_) => {
                report.skipped_missing += 1;
                continue;
            }
        };

        let mut tx = pool.begin_with("BEGIN IMMEDIATE").await?;

        let (target_path, deduplicated) = if let Some(existing_target) =
            find_existing_managed_image_by_hash(&mut tx, paths, &sha256).await?
        {
            (existing_target, true)
        } else {
            let ext = sanitize_image_extension(existing_path.extension().and_then(OsStr::to_str));
            let target = content_hashed_image_path(paths, &sha256, &ext);
            let already_existed = existing_path != target && target.is_file();
            if existing_path != target && !already_existed {
                copy_content_hashed_file(&existing_path, &target)?;
            }
            (target, already_existed)
        };

        let target_str = target_path.display().to_string();
        sqlx::query(
            "UPDATE capture_contexts
             SET managed_path = ?, image_sha256 = ?
             WHERE id = ?",
        )
        .bind(&target_str)
        .bind(&sha256)
        .bind(&context_id)
        .execute(&mut *tx)
        .await?;

        tx.commit().await?;

        report.migrated += 1;
        if deduplicated {
            report.deduplicated += 1;
        }
        if existing_path != target_path {
            legacy_cleanup_candidates.push((raw_managed_path, existing_path));
        }
    }

    for (raw_path, canonical_path) in legacy_cleanup_candidates {
        let canonical_str = canonical_path.display().to_string();
        let remaining: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM capture_contexts
             WHERE managed_path = ? OR managed_path = ?",
        )
        .bind(&raw_path)
        .bind(&canonical_str)
        .fetch_one(pool)
        .await?;

        if remaining == 0
            && validate_managed_image_path(paths, &canonical_str).is_ok()
        {
            let _ = std::fs::remove_file(&canonical_path);
        }
    }

    Ok(report)
}

fn validate_managed_image_path(
    paths: &AppPaths,
    managed_path: &str,
) -> Result<PathBuf, std::io::Error> {
    let canonical_images_dir = std::fs::canonicalize(&paths.images_dir)?;
    let canonical_managed_path = std::fs::canonicalize(managed_path)?;

    if !canonical_managed_path.starts_with(&canonical_images_dir) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "managed image path must stay inside app storage",
        ));
    }

    Ok(canonical_managed_path)
}

fn image_extension(file_name: Option<&str>, mime_type: &str) -> String {
    if let Some(extension) = file_name
        .and_then(|name| Path::new(name).extension())
        .and_then(OsStr::to_str)
        .filter(|value| !value.is_empty())
    {
        return extension.to_string();
    }

    match mime_type {
        "image/png" => "png",
        "image/jpeg" => "jpg",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "image/bmp" => "bmp",
        _ => "bin",
    }
    .to_string()
}

async fn find_or_create_text_context(
    connection: &mut sqlx::SqliteConnection,
    label: &str,
) -> CoreResult<String> {
    let trimmed = label.trim();
    let normalized_label = trimmed.to_lowercase();

    if let Some(existing_id) =
        sqlx::query_scalar::<_, String>("SELECT id FROM text_contexts WHERE normalized_label = ?")
            .bind(&normalized_label)
            .fetch_optional(&mut *connection)
            .await?
    {
        return Ok(existing_id);
    }

    let id = Uuid::new_v4().to_string();
    let now = now_timestamp();

    sqlx::query(
        "INSERT INTO text_contexts (id, label, normalized_label, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?)",
    )
    .bind(&id)
    .bind(trimmed)
    .bind(&normalized_label)
    .bind(&now)
    .bind(&now)
    .execute(&mut *connection)
    .await?;

    Ok(id)
}

/// Compares two RFC 3339 timestamps by UTC instant when both parse, falling back
/// to lexicographical comparison (which also orders HLC strings).
fn cmp_timestamp(a: &str, b: &str) -> std::cmp::Ordering {
    match (
        DateTime::parse_from_rfc3339(a),
        DateTime::parse_from_rfc3339(b),
    ) {
        (Ok(ta), Ok(tb)) => ta.with_timezone(&Utc).cmp(&tb.with_timezone(&Utc)),
        _ => a.cmp(b),
    }
}

fn min_timestamp<'a>(a: &'a str, b: &'a str) -> &'a str {
    if cmp_timestamp(a, b) == std::cmp::Ordering::Greater {
        b
    } else {
        a
    }
}

/// Deterministic total order on `(timestamp, device_id)` for tag mutations.
fn cmp_tag_revision(a: (&str, &str), b: (&str, &str)) -> std::cmp::Ordering {
    cmp_timestamp(a.0, b.0).then_with(|| a.1.cmp(b.1))
}

/// Canonical tag ID winner on concurrent creation/merge: earliest `(created_at, id)` wins.
fn pick_canonical_tag<'a>(a: &'a SyncTag, b: &'a SyncTag) -> (&'a SyncTag, &'a SyncTag) {
    let ord = cmp_timestamp(&a.created_at, &b.created_at).then_with(|| a.id.cmp(&b.id));
    if ord == std::cmp::Ordering::Greater {
        (b, a)
    } else {
        (a, b)
    }
}

/// Deterministic LWW label winner between two tags sharing the same `normalized_label`:
/// greatest `(updated_at, updated_by_device_id, label, id)` wins.
fn pick_lww_tag_label<'a>(a: &'a SyncTag, b: &'a SyncTag) -> (&'a str, &'a str, &'a str) {
    let ord = cmp_tag_revision(
        (&a.updated_at, &a.updated_by_device_id),
        (&b.updated_at, &b.updated_by_device_id),
    )
    .then_with(|| a.label.cmp(&b.label))
    .then_with(|| a.id.cmp(&b.id));
    if ord == std::cmp::Ordering::Less {
        (&b.label, &b.updated_at, &b.updated_by_device_id)
    } else {
        (&a.label, &a.updated_at, &a.updated_by_device_id)
    }
}

async fn rebuild_search_for_tag(
    tx: &mut sqlx::Transaction<'static, Sqlite>,
    tag_id: &str,
) -> CoreResult<()> {
    let affected_notes: Vec<(String, String)> = sqlx::query_as(
        "SELECT DISTINCT notes.id, notes.body
         FROM live_notes AS notes
         JOIN capture_contexts ON capture_contexts.note_id = notes.id
         WHERE capture_contexts.text_context_id = ?",
    )
    .bind(tag_id)
    .fetch_all(&mut **tx)
    .await?;

    for (note_id, body) in affected_notes {
        upsert_note_search_index(tx, &note_id, &body).await?;
    }
    Ok(())
}

async fn remap_tag_capture_contexts(
    tx: &mut sqlx::Transaction<'static, Sqlite>,
    from_id: &str,
    to_id: &str,
) -> CoreResult<()> {
    // Drop duplicate note-tag links on notes that already carry `to_id`.
    sqlx::query(
        "DELETE FROM capture_contexts
         WHERE text_context_id = ?
           AND note_id IN (
               SELECT note_id FROM capture_contexts WHERE text_context_id = ?
           )",
    )
    .bind(from_id)
    .bind(to_id)
    .execute(&mut **tx)
    .await?;

    // Remap remaining links onto `to_id` (clearing legacy text_value so the joined
    // canonical `text_contexts.label` is always authoritative).
    sqlx::query(
        "UPDATE capture_contexts
         SET text_context_id = ?, text_value = NULL
         WHERE text_context_id = ?",
    )
    .bind(to_id)
    .bind(from_id)
    .execute(&mut **tx)
    .await?;

    Ok(())
}

/// Merges two live `text_contexts` rows that now share the same `normalized_label`
/// (e.g. a rename colliding with another live tag).
async fn merge_two_live_tags(
    tx: &mut sqlx::Transaction<'static, Sqlite>,
    a: &SyncTag,
    b: &SyncTag,
) -> CoreResult<TagReconcileOutcome> {
    let (winner, loser) = pick_canonical_tag(a, b);
    let min_created = min_timestamp(&a.created_at, &b.created_at).to_string();
    let (win_label, win_updated_at, win_dev) = pick_lww_tag_label(a, b);
    let win_label = win_label.to_string();
    let win_updated_at = win_updated_at.to_string();
    let win_dev = win_dev.to_string();
    let normalized_label = win_label.to_lowercase();

    let affected_notes: Vec<(String, String)> = sqlx::query_as(
        "SELECT DISTINCT notes.id, notes.body
         FROM live_notes AS notes
         JOIN capture_contexts ON capture_contexts.note_id = notes.id
         WHERE capture_contexts.text_context_id IN (?, ?)",
    )
    .bind(&winner.id)
    .bind(&loser.id)
    .fetch_all(&mut **tx)
    .await?;

    remap_tag_capture_contexts(tx, &loser.id, &winner.id).await?;

    sqlx::query("UPDATE text_context_aliases SET canonical_id = ? WHERE canonical_id = ?")
        .bind(&winner.id)
        .bind(&loser.id)
        .execute(&mut **tx)
        .await?;

    // Delete `loser` first so updating `winner.normalized_label` cannot hit the unique index.
    sqlx::query("DELETE FROM text_contexts WHERE id = ?")
        .bind(&loser.id)
        .execute(&mut **tx)
        .await?;

    // Remove the trigger-inserted tombstone because `loser` was merged, not deleted.
    sqlx::query(
        "DELETE FROM sync_tombstones
         WHERE entity_type = 'text_context' AND entity_id = ?",
    )
    .bind(&loser.id)
    .execute(&mut **tx)
    .await?;

    sqlx::query(
        "UPDATE text_contexts
         SET label = ?, normalized_label = ?, created_at = ?, updated_at = ?, updated_by_device_id = ?
         WHERE id = ?",
    )
    .bind(&win_label)
    .bind(&normalized_label)
    .bind(&min_created)
    .bind(&win_updated_at)
    .bind(&win_dev)
    .bind(&winner.id)
    .execute(&mut **tx)
    .await?;

    sqlx::query(
        "INSERT OR REPLACE INTO text_context_aliases (alias_id, canonical_id, merged_at)
         VALUES (?, ?, ?)",
    )
    .bind(&loser.id)
    .bind(&winner.id)
    .bind(&win_updated_at)
    .execute(&mut **tx)
    .await?;

    for (note_id, body) in affected_notes {
        upsert_note_search_index(tx, &note_id, &body).await?;
    }

    Ok(TagReconcileOutcome::Merged {
        canonical_id: winner.id.clone(),
        merged_from_id: loser.id.clone(),
        label: win_label,
    })
}

/// Merges a not-yet-inserted remote tag `incoming` with an already-live tag `existing`
/// that has the same `normalized_label` (concurrent tag creation).
async fn merge_incoming_into_existing(
    tx: &mut sqlx::Transaction<'static, Sqlite>,
    incoming: &SyncTag,
    existing: &SyncTag,
) -> CoreResult<TagReconcileOutcome> {
    let (winner, loser) = pick_canonical_tag(incoming, existing);
    let min_created = min_timestamp(&incoming.created_at, &existing.created_at).to_string();
    let (win_label, win_updated_at, win_dev) = pick_lww_tag_label(incoming, existing);
    let win_label = win_label.to_string();
    let win_updated_at = win_updated_at.to_string();
    let win_dev = win_dev.to_string();
    let normalized_label = win_label.to_lowercase();

    if winner.id == existing.id {
        // Local `existing` keeps its ID; `incoming` becomes an alias of `existing`.
        sqlx::query(
            "UPDATE text_contexts
             SET label = ?, created_at = ?, updated_at = ?, updated_by_device_id = ?
             WHERE id = ?",
        )
        .bind(&win_label)
        .bind(&min_created)
        .bind(&win_updated_at)
        .bind(&win_dev)
        .bind(&existing.id)
        .execute(&mut **tx)
        .await?;

        remap_tag_capture_contexts(tx, &incoming.id, &existing.id).await?;

        sqlx::query("UPDATE text_context_aliases SET canonical_id = ? WHERE canonical_id = ?")
            .bind(&existing.id)
            .bind(&incoming.id)
            .execute(&mut **tx)
            .await?;

        sqlx::query(
            "INSERT OR REPLACE INTO text_context_aliases (alias_id, canonical_id, merged_at)
             VALUES (?, ?, ?)",
        )
        .bind(&incoming.id)
        .bind(&existing.id)
        .bind(&win_updated_at)
        .execute(&mut **tx)
        .await?;

        rebuild_search_for_tag(tx, &existing.id).await?;

        return Ok(TagReconcileOutcome::Merged {
            canonical_id: existing.id.clone(),
            merged_from_id: incoming.id.clone(),
            label: win_label,
        });
    }

    // Remote `incoming` wins canonical ID; replace `existing` without violating the
    // unique index on `normalized_label` or triggering ON DELETE SET NULL.
    let affected_notes: Vec<(String, String)> = sqlx::query_as(
        "SELECT DISTINCT notes.id, notes.body
         FROM live_notes AS notes
         JOIN capture_contexts ON capture_contexts.note_id = notes.id
         WHERE capture_contexts.text_context_id IN (?, ?)",
    )
    .bind(&existing.id)
    .bind(&incoming.id)
    .fetch_all(&mut **tx)
    .await?;

    let temp_norm = format!("__merging__:{}:{}", existing.id, Uuid::new_v4());
    sqlx::query("UPDATE text_contexts SET normalized_label = ? WHERE id = ?")
        .bind(&temp_norm)
        .bind(&existing.id)
        .execute(&mut **tx)
        .await?;

    sqlx::query(
        "INSERT INTO text_contexts
            (id, label, normalized_label, created_at, updated_at, updated_by_device_id)
         VALUES (?, ?, ?, ?, ?, ?)",
    )
    .bind(&incoming.id)
    .bind(&win_label)
    .bind(&normalized_label)
    .bind(&min_created)
    .bind(&win_updated_at)
    .bind(&win_dev)
    .execute(&mut **tx)
    .await?;

    remap_tag_capture_contexts(tx, &existing.id, &incoming.id).await?;

    sqlx::query("UPDATE text_context_aliases SET canonical_id = ? WHERE canonical_id = ?")
        .bind(&incoming.id)
        .bind(&existing.id)
        .execute(&mut **tx)
        .await?;

    sqlx::query("DELETE FROM text_contexts WHERE id = ?")
        .bind(&existing.id)
        .execute(&mut **tx)
        .await?;

    sqlx::query(
        "DELETE FROM sync_tombstones
         WHERE entity_type = 'text_context' AND entity_id = ?",
    )
    .bind(&existing.id)
    .execute(&mut **tx)
    .await?;

    sqlx::query(
        "INSERT OR REPLACE INTO text_context_aliases (alias_id, canonical_id, merged_at)
         VALUES (?, ?, ?)",
    )
    .bind(&existing.id)
    .bind(&incoming.id)
    .bind(&win_updated_at)
    .execute(&mut **tx)
    .await?;

    for (note_id, body) in affected_notes {
        upsert_note_search_index(tx, &note_id, &body).await?;
    }

    Ok(TagReconcileOutcome::Merged {
        canonical_id: winner.id.clone(),
        merged_from_id: loser.id.clone(),
        label: win_label,
    })
}

fn pending_url_title_metadata() -> UrlTitleMetadata {
    UrlTitleMetadata {
        display_label: None,
        status: UrlTitleStatus::Pending,
        error: None,
        fetched_at: None,
    }
}

type UrlMetadataRow = (
    Option<String>,
    Option<String>,
    Option<String>,
    Option<String>,
);

async fn find_existing_url_metadata(
    connection: &mut sqlx::SqliteConnection,
    url: &str,
) -> CoreResult<Option<UrlTitleMetadata>> {
    let row: Option<UrlMetadataRow> = sqlx::query_as(
        "SELECT url_label, url_title_status, url_title_error, url_title_fetched_at
             FROM capture_contexts
             WHERE context_type = 'url'
               AND url_value = ?
               AND url_title_status IS NOT NULL
             ORDER BY COALESCE(url_title_fetched_at, updated_at) DESC, id DESC
             LIMIT 1",
    )
    .bind(url)
    .fetch_optional(&mut *connection)
    .await?;

    Ok(row.and_then(|(display_label, status, error, fetched_at)| {
        Some(UrlTitleMetadata {
            display_label,
            status: UrlTitleStatus::from_db(status.as_deref()?)?,
            error,
            fetched_at,
        })
    }))
}

async fn apply_url_metadata_to_existing_contexts(
    connection: &mut sqlx::SqliteConnection,
    url: &str,
    metadata: &UrlTitleMetadata,
) -> CoreResult<()> {
    sqlx::query(
        "UPDATE capture_contexts
         SET url_label = ?, url_title_status = ?, url_title_error = ?, url_title_fetched_at = ?, updated_at = ?
         WHERE context_type = 'url' AND url_value = ?",
    )
    .bind(metadata.display_label.as_deref())
    .bind(metadata.status.as_str())
    .bind(metadata.error.as_deref())
    .bind(metadata.fetched_at.as_deref())
    .bind(now_timestamp())
    .bind(url)
    .execute(&mut *connection)
    .await?;

    Ok(())
}

async fn enqueue_url_title_job(
    connection: &mut sqlx::SqliteConnection,
    url: &str,
    status: UrlTitleJobStatus,
) -> CoreResult<()> {
    let now = now_timestamp();

    sqlx::query(
        "INSERT INTO url_title_jobs (
            url, status, attempt_count, last_error, scheduled_at, started_at, finished_at, created_at, updated_at
         ) VALUES (?, ?, 0, NULL, ?, NULL, NULL, ?, ?)
         ON CONFLICT(url) DO UPDATE SET
            status = excluded.status,
            last_error = NULL,
            scheduled_at = excluded.scheduled_at,
            started_at = NULL,
            finished_at = NULL,
            updated_at = excluded.updated_at",
    )
    .bind(url)
    .bind(status.as_str())
    .bind(&now)
    .bind(&now)
    .bind(&now)
    .execute(&mut *connection)
    .await?;

    Ok(())
}

async fn finalize_url_title_job(
    connection: &mut sqlx::SqliteConnection,
    url: &str,
    status: UrlTitleJobStatus,
    last_error: Option<&str>,
) -> CoreResult<()> {
    let now = now_timestamp();

    sqlx::query(
        "UPDATE url_title_jobs
         SET status = ?, last_error = ?, finished_at = ?, updated_at = ?
         WHERE url = ?",
    )
    .bind(status.as_str())
    .bind(last_error)
    .bind(&now)
    .bind(&now)
    .bind(url)
    .execute(&mut *connection)
    .await?;

    Ok(())
}

async fn fetch_url_metadata(fetcher: &dyn UrlTitleFetcher, url: &str) -> UrlTitleMetadata {
    let fetched_at = now_timestamp();

    match fetcher.fetch(url).await {
        UrlTitleFetchResult::Resolved(title) => UrlTitleMetadata {
            display_label: Some(title),
            status: UrlTitleStatus::Resolved,
            error: None,
            fetched_at: Some(fetched_at),
        },
        UrlTitleFetchResult::EmptyTitle => UrlTitleMetadata {
            display_label: None,
            status: UrlTitleStatus::EmptyTitle,
            error: None,
            fetched_at: Some(fetched_at),
        },
        UrlTitleFetchResult::NonHtml => UrlTitleMetadata {
            display_label: None,
            status: UrlTitleStatus::NonHtml,
            error: None,
            fetched_at: Some(fetched_at),
        },
        UrlTitleFetchResult::Failed(error) => UrlTitleMetadata {
            display_label: None,
            status: UrlTitleStatus::Failed,
            error: Some(error),
            fetched_at: Some(fetched_at),
        },
    }
}

#[derive(Clone)]
struct UrlTitleMetadata {
    display_label: Option<String>,
    status: UrlTitleStatus,
    error: Option<String>,
    fetched_at: Option<String>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum UrlTitleStatus {
    Pending,
    Resolved,
    EmptyTitle,
    NonHtml,
    Failed,
}

impl UrlTitleStatus {
    fn as_str(&self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Resolved => "resolved",
            Self::EmptyTitle => "empty_title",
            Self::NonHtml => "non_html",
            Self::Failed => "failed",
        }
    }

    fn from_db(value: &str) -> Option<Self> {
        match value {
            "pending" => Some(Self::Pending),
            "resolved" => Some(Self::Resolved),
            "empty_title" => Some(Self::EmptyTitle),
            "non_html" => Some(Self::NonHtml),
            "failed" => Some(Self::Failed),
            _ => None,
        }
    }
}

#[derive(Clone, Copy)]
enum UrlTitleJobStatus {
    Pending,
    InProgress,
    Completed,
    Failed,
}

impl UrlTitleJobStatus {
    fn as_str(&self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::InProgress => "in_progress",
            Self::Completed => "completed",
            Self::Failed => "failed",
        }
    }
}

fn now_timestamp() -> String {
    Utc::now().to_rfc3339()
}

fn compute_content_hash(body: &str, capture_contexts: &[CaptureContextInput]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(body.as_bytes());

    for context in capture_contexts {
        match context {
            CaptureContextInput::Source(source) => {
                hasher.update(b"source:");
                hasher.update(source.key());
            }
            CaptureContextInput::Text { text } => {
                hasher.update(b"text:");
                hasher.update(text.trim().as_bytes());
            }
            CaptureContextInput::Url {
                url,
                display_label,
                quote,
            } => {
                hasher.update(b"url:");
                hasher.update(url.trim().as_bytes());
                if let Some(label) = display_label {
                    hasher.update(b":");
                    hasher.update(label.trim().as_bytes());
                }
                if let Some(quote) = quote {
                    hasher.update(b"quote:");
                    hasher.update(quote.trim().as_bytes());
                }
            }
            CaptureContextInput::ImageFile { source_path } => {
                hasher.update(b"image-file:");
                hasher.update(source_path.as_bytes());
            }
            CaptureContextInput::ImageManaged { managed_path } => {
                hasher.update(b"image-managed:");
                hasher.update(managed_path.as_bytes());
            }
            CaptureContextInput::ImagePasted {
                bytes,
                mime_type,
                file_name,
            } => {
                hasher.update(b"image-pasted:");
                hasher.update(mime_type.as_bytes());
                hasher.update(file_name.as_deref().unwrap_or("").as_bytes());
                hasher.update(bytes.as_ref());
            }
        }
    }

    format!("{:x}", hasher.finalize())
}

fn parse_context_kind(value: &str) -> CoreResult<CaptureContextKind> {
    match value {
        "source" => Ok(CaptureContextKind::Source),
        "text" => Ok(CaptureContextKind::Text),
        "url" => Ok(CaptureContextKind::Url),
        "image" => Ok(CaptureContextKind::Image),
        other => Err(CoreError::Invalid(format!(
            "unknown capture context type: {other}"
        ))),
    }
}

fn context_kind_as_str(kind: &CaptureContextKind) -> &'static str {
    match kind {
        CaptureContextKind::Source => "source",
        CaptureContextKind::Text => "text",
        CaptureContextKind::Url => "url",
        CaptureContextKind::Image => "image",
    }
}

#[cfg(test)]
mod tests {
    use std::collections::VecDeque;
    use std::fs;
    use std::path::Path;
    use std::sync::{Arc, Mutex};

    use chrono::{DateTime, NaiveDate, TimeZone, Utc};
    use tempfile::TempDir;

    use crate::db::schema::connect;
    use crate::domain::capture_context::{CaptureContextInput, CaptureContextKind, SourceCapture};
    use crate::error::CoreError;
    use crate::paths::AppPaths;
    use crate::url_titles::fetcher::{UrlTitleFetchFuture, UrlTitleFetchResult, UrlTitleFetcher};

    use super::{NoteRepository, SaveNoteInput};

    struct TestRepo {
        _temp: TempDir,
        repo: NoteRepository,
    }

    impl std::ops::Deref for TestRepo {
        type Target = NoteRepository;
        fn deref(&self) -> &Self::Target {
            &self.repo
        }
    }

    #[tokio::test]
    async fn deleted_notes_are_visible_only_to_sync() {
        let repo = test_repo().await;
        seed_note_at(&repo, "n", "needle", "2026-04-01T10:00:00Z", &["rust"]).await;
        let live = repo.get_note_for_sync("n").await.unwrap().unwrap();
        assert_eq!(repo.search_notes("needle", 5).await.unwrap().len(), 1);
        repo.delete_note("n").await.unwrap();
        let deleted = repo.get_note_for_sync("n").await.unwrap().unwrap();
        assert!(deleted.deleted_at.is_some());
        repo.delete_note("n").await.unwrap();
        assert!(matches!(
            repo.save_note(SaveNoteInput {
                note_id: Some("n".into()),
                body: "stale".into(),
                capture_contexts: vec![],
                known_tags: None
            })
            .await,
            Err(CoreError::NotFound(_))
        ));
        repo.apply_remote_note(&live).await.unwrap();
        assert_eq!(repo.get_note_for_sync("n").await.unwrap().unwrap(), deleted);
        assert!(repo.get_note("n").await.unwrap().is_none());
        assert!(repo.list_recent_notes(10).await.unwrap().is_empty());
        assert_eq!(repo.count_unreviewed_notes().await.unwrap(), 0);
        assert_eq!(
            repo.list_notes_by_review(None, 10, 0).await.unwrap().total,
            0
        );
        assert!(
            repo.list_notes_by_text_contexts(&["rust".into()], 10)
                .await
                .unwrap()
                .is_empty()
        );
        let date = NaiveDate::from_ymd_opt(2026, 4, 1).unwrap();
        assert!(
            repo.count_notes_by_day(date, date, &Utc)
                .await
                .unwrap()
                .is_empty()
        );
        assert!(repo.search_notes("needle", 5).await.unwrap().is_empty());
        let indexed: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM note_search")
            .fetch_one(repo.pool())
            .await
            .unwrap();
        assert_eq!(indexed, 0);
        let removed: String = sqlx::query_scalar(
            "SELECT deleted_at FROM sync_tombstones WHERE entity_type = 'capture_context'",
        )
        .fetch_one(repo.pool())
        .await
        .unwrap();
        assert_eq!(Some(removed), deleted.deleted_at);
    }

    #[tokio::test]
    async fn remote_note_preserves_instants_on_insert_update_and_delete() {
        let repo = test_repo().await;
        let mut note = super::SyncNote {
            id: "remote".into(),
            body: "before".into(),
            content_hash: "original".into(),
            reviewed_at: None,
            created_at: "2020-01-01T09:00:00+03:00".into(),
            updated_at: "2021-01-01T06:00:00.123456Z".into(),
            deleted_at: None,
        };
        repo.apply_remote_note(&note).await.unwrap();
        assert_eq!(
            repo.get_note_for_sync("remote").await.unwrap().unwrap(),
            note
        );
        note.body = "after".into();
        note.content_hash = "changed".into();
        note.updated_at = "2022-01-01T06:00:00Z".into();
        repo.apply_remote_note(&note).await.unwrap();
        assert_eq!(
            repo.get_note_for_sync("remote").await.unwrap().unwrap(),
            note
        );
        assert!(repo.search_notes("before", 5).await.unwrap().is_empty());
        assert_eq!(repo.search_notes("after", 5).await.unwrap().len(), 1);
        note.deleted_at = Some("2023-01-01T06:00:00Z".into());
        repo.apply_remote_note(&note).await.unwrap();
        assert_eq!(
            repo.get_note_for_sync("remote").await.unwrap().unwrap(),
            note
        );
        assert!(repo.search_notes("after", 5).await.unwrap().is_empty());
    }

    #[tokio::test]
    async fn empty_body_requires_a_capture_beyond_tags() {
        let repo = test_repo().await;
        let save = |capture_contexts| SaveNoteInput {
            note_id: None,
            body: "  ".into(),
            capture_contexts,
            known_tags: None,
        };
        for contexts in [
            vec![],
            vec![CaptureContextInput::Text { text: "tag".into() }],
            vec![CaptureContextInput::Source(SourceCapture {
                quote: Some(" ".into()),
                ..Default::default()
            })],
            vec![CaptureContextInput::Source(SourceCapture {
                label: Some("Track".into()),
                media_position_ms: Some(-1),
                ..Default::default()
            })],
        ] {
            assert!(matches!(
                repo.save_note(save(contexts)).await,
                Err(CoreError::Invalid(_))
            ));
        }
        for context in [
            CaptureContextInput::Url {
                url: "https://example.org".into(),
                display_label: None,
                quote: None,
            },
            CaptureContextInput::ImagePasted {
                bytes: Arc::from(&b"image"[..]),
                mime_type: "image/png".into(),
                file_name: None,
            },
        ] {
            let note = repo.save_note(save(vec![context])).await.unwrap();
            assert!(note.body.is_empty());
            assert_eq!(note.capture_contexts.len(), 1);
        }
    }

    #[tokio::test]
    async fn sources_round_trip_through_edits_and_full_text_search() {
        let repo = test_repo().await;
        for (source, terms) in [
            (
                SourceCapture {
                    quote: Some("  verbatim\n excerpt  ".into()),
                    ..Default::default()
                },
                vec!["verbatim"],
            ),
            (
                SourceCapture {
                    label: Some("Almanac".into()),
                    ..Default::default()
                },
                vec!["almanac"],
            ),
            (
                SourceCapture {
                    label: Some("Botany".into()),
                    quote: Some("Heliotropic plants".into()),
                    ..Default::default()
                },
                vec!["botany", "heliotropic"],
            ),
            (
                SourceCapture {
                    uri: Some("content://documents/minerals.pdf".into()),
                    quote: Some("Quartz".into()),
                    ..Default::default()
                },
                vec!["minerals", "quartz"],
            ),
            (
                SourceCapture {
                    label: Some("Nocturne".into()),
                    media_artist: Some("Chopin".into()),
                    media_position_ms: Some(123_456),
                    ..Default::default()
                },
                vec!["nocturne", "chopin"],
            ),
        ] {
            let saved = repo
                .save_note(SaveNoteInput {
                    note_id: None,
                    body: String::new(),
                    capture_contexts: vec![CaptureContextInput::Source(source.clone())],
                    known_tags: None,
                })
                .await
                .unwrap();
            let ctx = &saved.capture_contexts[0];
            assert_eq!(ctx.source().as_ref(), Some(&source));
            assert!(ctx.url_value.is_none() && ctx.url_title_status.is_none());
            let mut remote = repo.get_note_for_sync(&saved.id).await.unwrap().unwrap();
            remote.updated_at = "2030-01-01T00:00:00Z".into();
            repo.apply_remote_note(&remote).await.unwrap();
            let hits = repo.search_notes(terms[0], 5).await.unwrap();
            assert_eq!(hits[0].id, saved.id);
            assert_eq!(hits[0].updated_at, remote.updated_at);
            if source.label.is_none() && source.uri.is_none() {
                assert!(hits[0].matched_tags.is_empty());
            }
            let draft = crate::logic::contexts::DraftCaptureContext::from_domain(ctx).unwrap();
            let edited = repo
                .save_note(SaveNoteInput {
                    note_id: Some(saved.id.clone()),
                    body: "edited".into(),
                    capture_contexts: vec![draft.to_save_input()],
                    known_tags: None,
                })
                .await
                .unwrap();
            assert_eq!(edited.capture_contexts, saved.capture_contexts);
            for term in terms {
                let hits = repo.search_notes(term, 5).await.unwrap();
                assert_eq!(hits.len(), 1, "{term}");
                assert_eq!(hits[0].id, saved.id);
            }
            repo.delete_note(&saved.id).await.unwrap();
            let count: i64 = sqlx::query_scalar(
                "SELECT COUNT(*) FROM sync_tombstones WHERE entity_type = 'capture_context' AND entity_id = ?",
            )
            .bind(&ctx.id)
            .fetch_one(&repo.pool)
            .await
            .unwrap();
            assert_eq!(count, 1);
        }
    }

    #[tokio::test]
    async fn edits_retain_matching_contexts_once_and_tombstone_only_removals() {
        let repo = test_repo().await;
        let link = CaptureContextInput::Url {
            url: "https://example.org".into(),
            display_label: Some("Source".into()),
            quote: Some("A passage".into()),
        };
        let mut input = SaveNoteInput {
            note_id: Some("edit".into()),
            body: "first".into(),
            capture_contexts: vec![
                CaptureContextInput::Text {
                    text: "remove".into(),
                },
                CaptureContextInput::Text {
                    text: "Keep".into(),
                },
                link.clone(),
                link,
                CaptureContextInput::ImagePasted {
                    bytes: Arc::from(&b"image"[..]),
                    mime_type: "image/png".into(),
                    file_name: None,
                },
            ],
            known_tags: None,
        };
        let before = repo.save_note(input.clone()).await.unwrap();
        input.body = "second".into();
        input.capture_contexts.remove(0);
        input.capture_contexts.reverse();
        let after = repo.save_note(input).await.unwrap();
        assert_eq!(after.capture_contexts.len(), 4);
        for ctx in &after.capture_contexts {
            assert!(uuid::Uuid::parse_str(&ctx.id).is_ok());
            assert!(before.capture_contexts.contains(ctx));
        }
        let removed: Vec<String> = sqlx::query_scalar("SELECT entity_id FROM sync_tombstones")
            .fetch_all(repo.pool())
            .await
            .unwrap();
        assert_eq!(
            removed,
            vec![
                before
                    .capture_contexts
                    .iter()
                    .find(|c| c.text_value.as_deref() == Some("remove"))
                    .unwrap()
                    .id
                    .clone()
            ]
        );
    }

    #[tokio::test]
    async fn saves_note_with_text_and_url_contexts() {
        let repo = test_repo().await;
        let saved = repo
            .save_note(SaveNoteInput {
                note_id: None,
                body: "A durable note".into(),
                capture_contexts: vec![
                    CaptureContextInput::Text {
                        text: "crypto 2nd homework".into(),
                    },
                    CaptureContextInput::Url {
                        url: "https://example.com".into(),
                        display_label: None,
                        quote: None,
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();

        let reopened = repo.get_note(&saved.id).await.unwrap().unwrap();
        assert_eq!(reopened.body, "A durable note");
        assert_eq!(reopened.capture_contexts.len(), 2);
        assert!(reopened.reviewed_at.is_none());
        assert!(!reopened.is_reviewed());
    }

    #[tokio::test]
    async fn save_note_enqueues_pending_url_title_jobs_without_fetching_inline() {
        let repo = test_repo_with_url_fetcher(vec![]).await;
        let saved = repo
            .save_note(SaveNoteInput {
                note_id: None,
                body: "URL note".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/article".into(),
                    display_label: None,
                    quote: None,
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let row: (Option<String>, String) = sqlx::query_as(
            "SELECT url_label, url_title_status FROM capture_contexts WHERE note_id = ?",
        )
        .bind(&saved.id)
        .fetch_one(repo.pool())
        .await
        .unwrap();

        assert_eq!(row.0, None);
        assert_eq!(row.1, "pending");

        let job_row: (String, i64) =
            sqlx::query_as("SELECT status, attempt_count FROM url_title_jobs WHERE url = ?")
                .bind("https://example.com/article")
                .fetch_one(repo.pool())
                .await
                .unwrap();

        assert_eq!(job_row.0, "pending");
        assert_eq!(job_row.1, 0);
    }

    #[tokio::test]
    async fn recovers_stuck_in_progress_url_jobs_on_startup() {
        let repo =
            test_repo_with_url_fetcher(vec![UrlTitleFetchResult::Resolved("Recovered".into())])
                .await;
        repo.save_note(SaveNoteInput {
            note_id: None,
            body: "Stuck URL".into(),
            capture_contexts: vec![CaptureContextInput::Url {
                url: "https://example.com/stuck".into(),
                display_label: None,
                quote: None,
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        sqlx::query("UPDATE url_title_jobs SET status = 'in_progress' WHERE url = ?")
            .bind("https://example.com/stuck")
            .execute(repo.pool())
            .await
            .unwrap();

        let recovered = repo.recover_stuck_url_title_jobs().await.unwrap();
        assert_eq!(recovered, 1);

        let processed = repo.process_next_url_title_job().await.unwrap().unwrap();
        assert_eq!(processed.display_label.as_deref(), Some("Recovered"));
    }

    #[tokio::test]
    async fn keeps_searches_and_exports_the_highlighted_passage() {
        let repo = test_repo_with_url_fetcher(vec![]).await;
        let saved = repo
            .save_note(SaveNoteInput {
                note_id: None,
                body: "My thought".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/#:~:text=heliotropic".into(),
                    display_label: Some("Botany".into()),
                    quote: Some(" heliotropic plants ".into()),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(
            saved.capture_contexts[0].quote.as_deref(),
            Some("heliotropic plants")
        );

        let hits = repo.search_notes("heliotropic", 5).await.unwrap();
        assert_eq!(hits.len(), 1);
        assert!(hits[0].matched_tags.is_empty());

        let exported = repo
            .export_notes_markdown(std::slice::from_ref(&saved.id))
            .await
            .unwrap();
        assert!(exported.contains(
            "- [Botany](https://example.com/#:~:text=heliotropic)\n  > heliotropic plants"
        ));
    }

    #[tokio::test]
    async fn reuses_existing_url_title_metadata_for_duplicate_urls() {
        let repo = test_repo_with_url_fetcher(vec![UrlTitleFetchResult::Resolved(
            "Example Article".into(),
        )])
        .await;
        repo.save_note(SaveNoteInput {
            note_id: Some("first-note".into()),
            body: "First".into(),
            capture_contexts: vec![CaptureContextInput::Url {
                url: "https://example.com/article".into(),
                display_label: None,
                quote: None,
            }],
            known_tags: None,
        })
        .await
        .unwrap();
        repo.process_next_url_title_job().await.unwrap();

        let saved = repo
            .save_note(SaveNoteInput {
                note_id: Some("second-note".into()),
                body: "Second".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/article".into(),
                    display_label: None,
                    quote: None,
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let url_context = saved
            .capture_contexts
            .into_iter()
            .find(|context| matches!(context.kind, CaptureContextKind::Url))
            .unwrap();

        assert_eq!(
            url_context.display_label.as_deref(),
            Some("Example Article")
        );
    }

    #[tokio::test]
    async fn refresh_failed_url_titles_only_updates_failed_urls() {
        let repo = test_repo_with_url_fetcher(vec![
            UrlTitleFetchResult::Failed("timeout".into()),
            UrlTitleFetchResult::Resolved("Recovered Title".into()),
        ])
        .await;

        repo.save_note(SaveNoteInput {
            note_id: Some("failed-note".into()),
            body: "Failed".into(),
            capture_contexts: vec![CaptureContextInput::Url {
                url: "https://example.com/failed".into(),
                display_label: None,
                quote: None,
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        repo.process_next_url_title_job().await.unwrap();
        repo.refresh_failed_url_titles().await.unwrap();
        repo.process_next_url_title_job().await.unwrap();

        let row: (Option<String>, String) = sqlx::query_as(
            "SELECT url_label, url_title_status FROM capture_contexts WHERE note_id = ?",
        )
        .bind("failed-note")
        .fetch_one(repo.pool())
        .await
        .unwrap();

        assert_eq!(row.0.as_deref(), Some("Recovered Title"));
        assert_eq!(row.1, "resolved");
    }

    #[tokio::test]
    async fn refresh_all_url_titles_replaces_existing_labels() {
        let repo = test_repo_with_url_fetcher(vec![
            UrlTitleFetchResult::Resolved("Old Title".into()),
            UrlTitleFetchResult::Resolved("New Title".into()),
        ])
        .await;

        repo.save_note(SaveNoteInput {
            note_id: Some("refresh-note".into()),
            body: "Refresh".into(),
            capture_contexts: vec![CaptureContextInput::Url {
                url: "https://example.com/refresh".into(),
                display_label: None,
                quote: None,
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        repo.process_next_url_title_job().await.unwrap();
        repo.refresh_all_url_titles().await.unwrap();
        repo.process_next_url_title_job().await.unwrap();

        let row: (Option<String>, String) = sqlx::query_as(
            "SELECT url_label, url_title_status FROM capture_contexts WHERE note_id = ?",
        )
        .bind("refresh-note")
        .fetch_one(repo.pool())
        .await
        .unwrap();

        assert_eq!(row.0.as_deref(), Some("New Title"));
        assert_eq!(row.1, "resolved");
    }

    #[tokio::test]
    async fn copies_image_and_refuses_recopy_when_already_managed() {
        let repo = test_repo().await;
        let (_img_dir, png_path) = fixture_png_path();

        let first = repo
            .save_note(SaveNoteInput {
                note_id: Some("img-note".into()),
                body: "First".into(),
                capture_contexts: vec![CaptureContextInput::ImageFile {
                    source_path: png_path,
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let managed = first.capture_contexts[0]
            .managed_path()
            .unwrap()
            .to_string();
        assert!(Path::new(&managed).exists());

        // Passing the managed path back even as ImageFile must NOT create a duplicate copy
        let second = repo
            .save_note(SaveNoteInput {
                note_id: Some("img-note".into()),
                body: "Second".into(),
                capture_contexts: vec![CaptureContextInput::ImageFile {
                    source_path: managed.clone(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        assert_eq!(first.capture_contexts[0].id, second.capture_contexts[0].id);
        assert_eq!(
            second.capture_contexts[0].managed_path(),
            Some(managed.as_str())
        );
    }

    #[tokio::test]
    async fn saves_pasted_image_contexts_into_managed_storage() {
        let repo = test_repo().await;
        let (_img_dir, png_path) = fixture_png_path();
        let saved = repo
            .save_note(SaveNoteInput {
                note_id: None,
                body: "Pasted image note".into(),
                capture_contexts: vec![CaptureContextInput::ImagePasted {
                    bytes: fs::read(&png_path).unwrap().into(),
                    mime_type: "image/png".into(),
                    file_name: Some("pasted-image.png".into()),
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let image = saved
            .capture_contexts
            .into_iter()
            .find(|item| item.is_image())
            .unwrap();
        assert!(image.source_path.is_none());
        assert!(std::path::Path::new(image.managed_path().unwrap()).exists());
    }

    #[tokio::test]
    async fn exports_selected_notes_in_created_order() {
        let repo = test_repo().await;
        let newer = repo
            .save_note(SaveNoteInput {
                note_id: None,
                body: "Newer note".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/newer".into(),
                    display_label: None,
                    quote: None,
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        let older = repo
            .save_note(SaveNoteInput {
                note_id: None,
                body: "Older note".into(),
                capture_contexts: vec![
                    CaptureContextInput::Text {
                        text: "crypto 2nd homework".into(),
                    },
                    CaptureContextInput::Url {
                        url: "https://example.com/older".into(),
                        display_label: None,
                        quote: None,
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();

        sqlx::query("UPDATE notes SET created_at = ? WHERE id = ?")
            .bind("2026-03-20T09:00:00Z")
            .bind(&older.id)
            .execute(repo.pool())
            .await
            .unwrap();
        sqlx::query("UPDATE notes SET created_at = ? WHERE id = ?")
            .bind("2026-03-21T09:00:00Z")
            .bind(&newer.id)
            .execute(repo.pool())
            .await
            .unwrap();

        let markdown = repo
            .export_notes_markdown(&[newer.id, older.id])
            .await
            .unwrap();

        assert_eq!(
            markdown,
            "Context:\n- crypto 2nd homework\n- https://example.com/older\n\nOlder note\n\n---\n\nContext:\n- https://example.com/newer\n\nNewer note"
        );
    }

    #[tokio::test]
    async fn rename_text_context_updates_all_references_and_search_data() {
        let repo = test_repo().await;

        repo.save_note(SaveNoteInput {
            note_id: Some("note-one".into()),
            body: "Shared note one".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "Cryptography".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();
        repo.save_note(SaveNoteInput {
            note_id: Some("note-two".into()),
            body: "Shared note two".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "cryptography".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        let context_id: String = sqlx::query_scalar(
            "SELECT id FROM text_contexts WHERE normalized_label = 'cryptography'",
        )
        .fetch_one(repo.pool())
        .await
        .unwrap();

        repo.rename_text_context(&context_id, "Applied cryptography")
            .await
            .unwrap();

        let data = repo.list_text_context_suggestion_data().await.unwrap();
        assert_eq!(data.known_text_contexts.len(), 1);
        assert_eq!(data.known_text_contexts[0].label, "Applied cryptography");
        assert_eq!(data.known_text_contexts[0].use_count, 2);

        let results = repo.search_notes("applied", 10).await.unwrap();
        assert_eq!(results.len(), 2);
        assert!(results.iter().all(|item| {
            item.matched_tags
                .iter()
                .any(|tag| tag.text.text.contains("Applied") && !tag.text.highlights.is_empty())
        }));
    }

    #[tokio::test]
    async fn search_notes_returns_structured_highlights_without_html_injection() {
        let repo = test_repo().await;
        repo.save_note(SaveNoteInput {
            note_id: Some("note-html".into()),
            body: "Practical <script>cipher</script> notes".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "classical cipher".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        let results = repo.search_notes("cipher", 10).await.unwrap();
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].id, "note-html");
        assert!(!results[0].preview.text.contains("<mark>"));
        assert!(results[0].preview.text.contains("<script>cipher</script>"));
        assert_eq!(results[0].preview.highlights.len(), 1);
        assert_eq!(
            &results[0].preview.text[results[0].preview.highlights[0].clone()],
            "cipher"
        );
    }

    #[tokio::test]
    async fn search_notes_excludes_deleted_notes() {
        let repo = test_repo().await;
        let note = repo
            .save_note(SaveNoteInput {
                note_id: Some("note-delete".into()),
                body: "Seed search note".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "seed".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        repo.delete_note(&note.id).await.unwrap();

        let results = repo.search_notes("seed", 10).await.unwrap();
        assert!(results.is_empty());
    }

    #[tokio::test]
    async fn filters_notes_by_all_selected_text_contexts() {
        let repo = test_repo().await;
        repo.save_note(SaveNoteInput {
            note_id: Some("both".into()),
            body: "Has both".into(),
            capture_contexts: vec![
                CaptureContextInput::Text {
                    text: "Rust".into(),
                },
                CaptureContextInput::Text {
                    text: "GPUI".into(),
                },
            ],
            known_tags: None,
        })
        .await
        .unwrap();
        repo.save_note(SaveNoteInput {
            note_id: Some("only-rust".into()),
            body: "Only rust".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "Rust".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        let filtered = repo
            .list_notes_by_text_contexts(&["rust".into(), "gpui".into()], 48)
            .await
            .unwrap();
        assert_eq!(filtered.len(), 1);
        assert_eq!(filtered[0].id, "both");
        assert!(!filtered[0].created_at.is_empty());
    }

    async fn seed_note_at(
        repo: &NoteRepository,
        id: &str,
        body: &str,
        created_at: &str,
        tags: &[&str],
    ) {
        repo.save_note(SaveNoteInput {
            note_id: Some(id.to_string()),
            body: body.to_string(),
            capture_contexts: tags
                .iter()
                .map(|tag| CaptureContextInput::Text {
                    text: (*tag).to_string(),
                })
                .collect(),
            known_tags: None,
        })
        .await
        .unwrap();

        sqlx::query("UPDATE notes SET created_at = ? WHERE id = ?")
            .bind(created_at)
            .bind(id)
            .execute(repo.pool())
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn calendar_counts_and_day_list_handle_mixed_rfc3339_formats_and_subsecond_order() {
        let repo = test_repo().await;
        let d = |y, m, day| NaiveDate::from_ymd_opt(y, m, day).unwrap();

        // Day 2026-03-14 UTC: late boundary
        seed_note_at(
            &repo,
            "prev-last",
            "End of March 14",
            "2026-03-14T23:59:59.999999999+00:00",
            &[],
        )
        .await;
        // Day 2026-03-15 UTC: mixed Z, +00:00, subseconds, and +02:00 offset
        seed_note_at(
            &repo,
            "d15-midnight-z",
            "Midnight Z",
            "2026-03-15T00:00:00Z",
            &["alpha"],
        )
        .await;
        // Reverse IDs relative to fractional seconds so `id DESC` alone would fail.
        seed_note_at(
            &repo,
            "d15-subsec-z",
            "Same second .100",
            "2026-03-15T12:00:00.100+00:00",
            &[],
        )
        .await;
        seed_note_at(
            &repo,
            "d15-subsec-a",
            "Same second .900",
            "2026-03-15T12:00:00.900000000+00:00",
            &["beta"],
        )
        .await;
        // Lowercase 't'/'z' RFC3339 separators
        seed_note_at(
            &repo,
            "d15-lower-tz",
            "Lowercase t and z",
            "2026-03-15t14:00:00z",
            &[],
        )
        .await;
        // 2026-03-16T01:30:00+02:00 == 2026-03-15T23:30:00Z
        seed_note_at(
            &repo,
            "d15-plus2",
            "Offset +02:00 still March 15 UTC",
            "2026-03-16T01:30:00+02:00",
            &[],
        )
        .await;
        // Exact tie on instant: tie-broken by id DESC ("tie-b" before "tie-a")
        seed_note_at(&repo, "tie-a", "Tie A", "2026-03-15T15:00:00+00:00", &[]).await;
        seed_note_at(&repo, "tie-b", "Tie B", "2026-03-15T15:00:00Z", &[]).await;
        // Day 2026-03-16 UTC
        seed_note_at(
            &repo,
            "next-first",
            "Start of March 16",
            "2026-03-16T00:00:00+00:00",
            &[],
        )
        .await;

        let counts = repo
            .count_notes_by_day(d(2026, 3, 14), d(2026, 3, 16), &Utc)
            .await
            .unwrap();
        assert_eq!(counts.get(&d(2026, 3, 14)), Some(&1));
        assert_eq!(counts.get(&d(2026, 3, 15)), Some(&7));
        assert_eq!(counts.get(&d(2026, 3, 16)), Some(&1));

        let day15 = repo
            .list_notes_on_day(d(2026, 3, 15), &Utc, 200)
            .await
            .unwrap();
        assert_eq!(day15.date, d(2026, 3, 15));
        assert_eq!(day15.total, 7);
        let ids: Vec<&str> = day15.notes.iter().map(|n| n.id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "d15-plus2",
                "tie-b",
                "tie-a",
                "d15-lower-tz",
                "d15-subsec-a",
                "d15-subsec-z",
                "d15-midnight-z",
            ]
        );
        assert_eq!(day15.notes[4].text_context_labels, vec!["beta".to_string()]);
        assert_eq!(day15.notes[6].created_at, "2026-03-15T00:00:00Z");
    }

    #[derive(Clone, Copy)]
    struct SwitchingDstZone {
        switch_utc_epoch: i64,
        before_offset_secs: i32,
        after_offset_secs: i32,
    }

    impl TimeZone for SwitchingDstZone {
        type Offset = chrono::FixedOffset;

        fn from_offset(offset: &Self::Offset) -> Self {
            Self {
                switch_utc_epoch: 0,
                before_offset_secs: offset.local_minus_utc(),
                after_offset_secs: offset.local_minus_utc(),
            }
        }

        fn offset_from_local_date(
            &self,
            _local: &NaiveDate,
        ) -> chrono::MappedLocalTime<Self::Offset> {
            unreachable!("calendar logic must never resolve local midnight")
        }

        fn offset_from_local_datetime(
            &self,
            _local: &chrono::NaiveDateTime,
        ) -> chrono::MappedLocalTime<Self::Offset> {
            unreachable!("calendar logic must never resolve local midnight")
        }

        fn offset_from_utc_date(&self, utc: &NaiveDate) -> Self::Offset {
            self.offset_from_utc_datetime(&utc.and_hms_opt(0, 0, 0).unwrap())
        }

        fn offset_from_utc_datetime(&self, utc: &chrono::NaiveDateTime) -> Self::Offset {
            let secs = if utc.and_utc().timestamp() < self.switch_utc_epoch {
                self.before_offset_secs
            } else {
                self.after_offset_secs
            };
            chrono::FixedOffset::east_opt(secs).unwrap()
        }
    }

    #[tokio::test]
    async fn calendar_queries_respect_timezones_and_dst_transitions() {
        let repo = test_repo().await;
        let d = |y, m, day| NaiveDate::from_ymd_opt(y, m, day).unwrap();

        // 2026-03-15T22:30:00Z:
        // - In UTC+9 -> 2026-03-16 07:30 (March 16)
        // - In UTC-5 -> 2026-03-15 17:30 (March 15)
        seed_note_at(&repo, "tz-note", "TZ check", "2026-03-15T22:30:00Z", &[]).await;

        let plus_9 = chrono::FixedOffset::east_opt(9 * 3600).unwrap();
        let minus_5 = chrono::FixedOffset::west_opt(5 * 3600).unwrap();

        let counts_p9 = repo
            .count_notes_by_day(d(2026, 3, 15), d(2026, 3, 16), &plus_9)
            .await
            .unwrap();
        assert_eq!(counts_p9.get(&d(2026, 3, 15)), None);
        assert_eq!(counts_p9.get(&d(2026, 3, 16)), Some(&1));

        let counts_m5 = repo
            .count_notes_by_day(d(2026, 3, 15), d(2026, 3, 16), &minus_5)
            .await
            .unwrap();
        assert_eq!(counts_m5.get(&d(2026, 3, 15)), Some(&1));
        assert_eq!(counts_m5.get(&d(2026, 3, 16)), None);

        // Nonexistent local midnight (like Sao Paulo spring-forward: -03:00 -> -02:00 at 03:00 UTC).
        // 2026-11-01T02:59:59Z -> 2026-10-31 23:59:59 (-03:00)
        // 2026-11-01T03:00:00Z -> 2026-11-01 01:00:00 (-02:00) — 00:00..00:59 never existed!
        let spring_switch = DateTime::parse_from_rfc3339("2026-11-01T03:00:00Z")
            .unwrap()
            .timestamp();
        let spring_tz = SwitchingDstZone {
            switch_utc_epoch: spring_switch,
            before_offset_secs: -3 * 3600,
            after_offset_secs: -2 * 3600,
        };
        seed_note_at(&repo, "pre-gap", "Before gap", "2026-11-01T02:59:59Z", &[]).await;
        seed_note_at(&repo, "post-gap", "After gap", "2026-11-01T03:00:00Z", &[]).await;

        let spring_counts = repo
            .count_notes_by_day(d(2026, 10, 31), d(2026, 11, 1), &spring_tz)
            .await
            .unwrap();
        assert_eq!(spring_counts.get(&d(2026, 10, 31)), Some(&1));
        assert_eq!(spring_counts.get(&d(2026, 11, 1)), Some(&1));

        let nov1 = repo
            .list_notes_on_day(d(2026, 11, 1), &spring_tz, 200)
            .await
            .unwrap();
        assert_eq!(nov1.total, 1);
        assert_eq!(nov1.notes[0].id, "post-gap");

        // Fall-back 25-hour day (+02:00 -> +01:00 at 2026-10-25T01:00:00Z).
        // Repeated local 02:30 happens at 00:30Z (+02:00) and 01:30Z (+01:00); both belong to Oct 25.
        let fall_switch = DateTime::parse_from_rfc3339("2026-10-25T01:00:00Z")
            .unwrap()
            .timestamp();
        let fall_tz = SwitchingDstZone {
            switch_utc_epoch: fall_switch,
            before_offset_secs: 2 * 3600,
            after_offset_secs: 3600,
        };
        seed_note_at(&repo, "fall-1", "First 02:30", "2026-10-25T00:30:00Z", &[]).await;
        seed_note_at(&repo, "fall-2", "Second 02:30", "2026-10-25T01:30:00Z", &[]).await;

        let oct25 = repo
            .list_notes_on_day(d(2026, 10, 25), &fall_tz, 200)
            .await
            .unwrap();
        assert_eq!(oct25.total, 2);
        assert_eq!(oct25.notes[0].id, "fall-2");
        assert_eq!(oct25.notes[1].id, "fall-1");
    }

    #[tokio::test]
    async fn calendar_ignores_malformed_timestamps_and_preserves_creation_day_on_edit() {
        let repo = test_repo().await;
        let d = |y, m, day| NaiveDate::from_ymd_opt(y, m, day).unwrap();

        seed_note_at(&repo, "bad-ts", "Bad timestamp", "not-a-timestamp", &[]).await;
        seed_note_at(&repo, "now-ts", "Literal now", "now", &[]).await;
        seed_note_at(
            &repo,
            "good",
            "Original body",
            "2026-04-10T10:00:00+00:00",
            &[],
        )
        .await;

        // Edit and reopen the note; created_at must remain 2026-04-10.
        repo.save_note(SaveNoteInput {
            note_id: Some("good".into()),
            body: "Edited body".into(),
            capture_contexts: vec![],
            known_tags: None,
        })
        .await
        .unwrap();
        repo.open_note("good").await.unwrap();

        let counts = repo
            .count_notes_by_day(d(2026, 4, 1), d(2026, 4, 30), &Utc)
            .await
            .unwrap();
        assert_eq!(counts.len(), 1);
        assert_eq!(counts.get(&d(2026, 4, 10)), Some(&1));

        let day = repo
            .list_notes_on_day(d(2026, 4, 10), &Utc, 200)
            .await
            .unwrap();
        assert_eq!(day.total, 1);
        assert_eq!(day.notes[0].id, "good");
        assert_eq!(day.notes[0].preview, "Edited body");
    }

    #[tokio::test]
    async fn calendar_day_list_handles_large_day_and_reports_exact_total() {
        let repo = test_repo().await;
        let date = NaiveDate::from_ymd_opt(2026, 5, 20).unwrap();

        for i in 0..250u32 {
            let mins = i / 60;
            let secs = i % 60;
            let ts = format!("2026-05-20T10:{mins:02}:{secs:02}+00:00");
            seed_note_at(&repo, &format!("n-{i:03}"), &format!("Note {i}"), &ts, &[]).await;
        }

        let counts = repo.count_notes_by_day(date, date, &Utc).await.unwrap();
        assert_eq!(counts.get(&date), Some(&250));

        let day = repo.list_notes_on_day(date, &Utc, 200).await.unwrap();
        assert_eq!(day.total, 250);
        assert_eq!(day.notes.len(), 200);
        assert_eq!(day.notes[0].id, "n-249");
        assert_eq!(day.notes[199].id, "n-050");
    }

    #[tokio::test]
    async fn calendar_rejects_inverted_date_range() {
        let repo = test_repo().await;
        let from = NaiveDate::from_ymd_opt(2026, 6, 10).unwrap();
        let to = NaiveDate::from_ymd_opt(2026, 6, 5).unwrap();

        let err = repo.count_notes_by_day(from, to, &Utc).await.unwrap_err();
        assert!(matches!(err, CoreError::Invalid(_)));
    }

    #[tokio::test]
    async fn calendar_queries_use_covering_index() {
        let repo = test_repo().await;
        seed_note_at(&repo, "a", "Body", "2026-03-15T12:00:00+00:00", &[]).await;

        let count_explain = format!(
            "EXPLAIN QUERY PLAN {}",
            super::CALENDAR_COUNT_CANDIDATES_SQL
        );
        let count_plan: Vec<(i64, i64, i64, String)> = sqlx::query_as(&count_explain)
            .bind(1_773_446_400_i64)
            .bind(1_773_705_600_i64)
            .fetch_all(repo.pool())
            .await
            .unwrap();
        let count_detail = count_plan
            .iter()
            .map(|r| r.3.as_str())
            .collect::<Vec<_>>()
            .join(" | ");
        assert!(
            count_detail.contains("notes_created_epoch_idx"),
            "expected notes_created_epoch_idx in count plan, got: {count_detail}"
        );
        assert!(
            count_detail.contains("COVERING INDEX"),
            "expected covering index in count plan, got: {count_detail}"
        );

        let day_explain = format!("EXPLAIN QUERY PLAN {}", super::CALENDAR_DAY_CANDIDATES_SQL);
        let day_plan: Vec<(i64, i64, i64, String)> = sqlx::query_as(&day_explain)
            .bind(1_773_446_400_i64)
            .bind(1_773_705_600_i64)
            .fetch_all(repo.pool())
            .await
            .unwrap();
        let day_detail = day_plan
            .iter()
            .map(|r| r.3.as_str())
            .collect::<Vec<_>>()
            .join(" | ");
        assert!(
            day_detail.contains("notes_created_epoch_idx"),
            "expected notes_created_epoch_idx in day plan, got: {day_detail}"
        );
        assert!(
            day_detail.contains("COVERING INDEX"),
            "expected covering index in day plan, got: {day_detail}"
        );
    }

    #[tokio::test]
    async fn migration_0006_upgrades_vault_with_literal_now_created_at() {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        paths.ensure_dirs().unwrap();

        let options = sqlx::sqlite::SqliteConnectOptions::new()
            .filename(&paths.db_path)
            .create_if_missing(true)
            .foreign_keys(true);
        let pre_pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(options)
            .await
            .unwrap();

        // Simulate an existing schema-0005 database with a literal `'now'` timestamp row.
        sqlx::raw_sql(include_str!("../../migrations/0001_initial.sql"))
            .execute(&pre_pool)
            .await
            .unwrap();
        sqlx::query(
            "INSERT INTO notes (id, body, content_hash, analysis_status, created_at, updated_at)
             VALUES ('legacy-now', 'Legacy', 'h1', 'not_requested', 'now', 'now')",
        )
        .execute(&pre_pool)
        .await
        .unwrap();
        sqlx::raw_sql(include_str!("../../migrations/0006_calendar_indexes.sql"))
            .execute(&pre_pool)
            .await
            .unwrap();
        pre_pool.close().await;
    }

    #[tokio::test]
    async fn migration_0009_backfills_only_notes_with_text_tags() {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        paths.ensure_dirs().unwrap();

        let options = sqlx::sqlite::SqliteConnectOptions::new()
            .filename(&paths.db_path)
            .create_if_missing(true)
            .foreign_keys(true);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(options)
            .await
            .unwrap();

        // Bring the database up to migration 0008.
        for migration in [
            include_str!("../../migrations/0001_initial.sql"),
            include_str!("../../migrations/0002_note_search_fts.sql"),
            include_str!("../../migrations/0003_shared_text_contexts.sql"),
            include_str!("../../migrations/0004_url_title_metadata.sql"),
            include_str!("../../migrations/0005_url_title_jobs.sql"),
            include_str!("../../migrations/0006_calendar_indexes.sql"),
            include_str!("../../migrations/0007_note_memory_and_links.sql"),
            include_str!("../../migrations/0008_capture_context_quote.sql"),
        ] {
            sqlx::raw_sql(migration).execute(&pool).await.unwrap();
        }

        sqlx::query(
            "INSERT INTO notes (id, body, content_hash, analysis_status, created_at, updated_at)
             VALUES
               ('tagged', 'Has a tag', 'h1', 'not_requested', '2026-04-01T08:00:00Z', '2026-04-01T10:00:00Z'),
               ('url-only', 'Only a URL', 'h2', 'not_requested', '2026-04-02T08:00:00Z', '2026-04-02T10:00:00Z'),
               ('plain', 'No contexts', 'h3', 'not_requested', '2026-04-03T08:00:00Z', '2026-04-03T10:00:00Z'),
               ('both', 'Tag and URL', 'h4', 'not_requested', '2026-04-04T08:00:00Z', '2026-04-04T12:00:00Z')",
        )
        .execute(&pool)
        .await
        .unwrap();

        sqlx::query(
            "INSERT INTO text_contexts (id, label, normalized_label, created_at, updated_at)
             VALUES ('tc1', 'Rust', 'rust', '2026-04-01T08:00:00Z', '2026-04-01T08:00:00Z')",
        )
        .execute(&pool)
        .await
        .unwrap();

        sqlx::query(
            "INSERT INTO capture_contexts (id, note_id, context_type, text_context_id, url_value, created_at, updated_at)
             VALUES
               ('cc1', 'tagged', 'text', 'tc1', NULL, '2026-04-01T08:00:00Z', '2026-04-01T08:00:00Z'),
               ('cc2', 'url-only', 'url', NULL, 'https://example.com', '2026-04-02T08:00:00Z', '2026-04-02T08:00:00Z'),
               ('cc3', 'both', 'text', 'tc1', NULL, '2026-04-04T08:00:00Z', '2026-04-04T08:00:00Z'),
               ('cc4', 'both', 'url', NULL, 'https://example.org', '2026-04-04T08:00:00Z', '2026-04-04T08:00:00Z')",
        )
        .execute(&pool)
        .await
        .unwrap();

        sqlx::raw_sql(include_str!("../../migrations/0009_note_review_status.sql"))
            .execute(&pool)
            .await
            .unwrap();

        sqlx::raw_sql(include_str!("../../migrations/0010_sync_tombstones.sql"))
            .execute(&pool)
            .await
            .unwrap();
        sqlx::raw_sql(include_str!("../../migrations/0011_capture_sources.sql"))
            .execute(&pool)
            .await
            .unwrap();
        let ids: Vec<String> = sqlx::query_scalar(
            "SELECT capture_contexts.id FROM capture_contexts JOIN live_notes ON live_notes.id = capture_contexts.note_id ORDER BY capture_contexts.id"
        ).fetch_all(&pool).await.unwrap();
        assert_eq!(ids, ["cc1", "cc2", "cc3", "cc4"]);

        let rows: Vec<(String, Option<String>)> =
            sqlx::query_as("SELECT id, reviewed_at FROM notes ORDER BY id ASC")
                .fetch_all(&pool)
                .await
                .unwrap();

        assert_eq!(
            rows,
            vec![
                ("both".into(), Some("2026-04-04T12:00:00Z".into())),
                ("plain".into(), None),
                ("tagged".into(), Some("2026-04-01T10:00:00Z".into())),
                ("url-only".into(), None),
            ]
        );
        pool.close().await;
    }

    #[tokio::test]
    async fn review_status_lifecycle_across_saves_and_content_edits() {
        let repo =
            test_repo_with_url_fetcher(vec![UrlTitleFetchResult::Resolved("Fetched Title".into())])
                .await;
        let (_img_dir, png_path) = fixture_png_path();

        // 1. New note starts unreviewed even when created with tags.
        let note = repo
            .save_note(SaveNoteInput {
                note_id: Some("rev-1".into()),
                body: "Initial body".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "initial".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert!(!note.is_reviewed());
        assert!(note.reviewed_at.is_none());

        // Mark reviewed.
        let reviewed = repo.set_note_reviewed(&note.id, true).await.unwrap();
        assert!(reviewed.is_reviewed());
        let reviewed_ts = reviewed.reviewed_at.clone().unwrap();

        // 2. Tag-only save keeps review status.
        let tag_only = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Initial body".into(),
                capture_contexts: vec![
                    CaptureContextInput::Text {
                        text: "initial".into(),
                    },
                    CaptureContextInput::Text {
                        text: "extra".into(),
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(tag_only.reviewed_at.as_deref(), Some(reviewed_ts.as_str()));

        // 3. No-op save keeps review status.
        let no_op = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Initial body".into(),
                capture_contexts: vec![
                    CaptureContextInput::Text {
                        text: "initial".into(),
                    },
                    CaptureContextInput::Text {
                        text: "extra".into(),
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(no_op.reviewed_at.as_deref(), Some(reviewed_ts.as_str()));

        // 4. Body edit resets to unreviewed.
        let body_edited = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "initial".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert!(!body_edited.is_reviewed());

        // 5. Adding a link resets to unreviewed.
        repo.set_note_reviewed(&note.id, true).await.unwrap();
        let with_url = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/page".into(),
                    display_label: None,
                    quote: None,
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert!(!with_url.is_reviewed());

        // 6. Background URL title resolution + re-saving with/without title is NOT a content change.
        let reviewed_with_url = repo.set_note_reviewed(&note.id, true).await.unwrap();
        repo.process_next_url_title_job().await.unwrap();
        let after_title_job = repo.get_note(&note.id).await.unwrap().unwrap();
        assert_eq!(after_title_job.reviewed_at, reviewed_with_url.reviewed_at);

        let after_resave_with_title = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![
                    CaptureContextInput::Url {
                        url: "https://example.com/page".into(),
                        display_label: Some("Fetched Title".into()),
                        quote: None,
                    },
                    CaptureContextInput::Text {
                        text: "added-after-title".into(),
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(
            after_resave_with_title.reviewed_at,
            reviewed_with_url.reviewed_at
        );

        // 7. Quote change resets to unreviewed.
        let with_quote = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/page".into(),
                    display_label: Some("Fetched Title".into()),
                    quote: Some("Important sentence.".into()),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert!(!with_quote.is_reviewed());

        // 8. Image addition resets, keeping same managed image preserves reviewed, removing resets.
        repo.set_note_reviewed(&note.id, true).await.unwrap();
        let with_img = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![
                    CaptureContextInput::Url {
                        url: "https://example.com/page".into(),
                        display_label: Some("Fetched Title".into()),
                        quote: Some("Important sentence.".into()),
                    },
                    CaptureContextInput::ImageFile {
                        source_path: png_path,
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();
        assert!(!with_img.is_reviewed());
        let managed = with_img
            .capture_contexts
            .iter()
            .find(|c| c.is_image())
            .and_then(|c| c.managed_path())
            .unwrap()
            .to_string();

        let reviewed_with_img = repo.set_note_reviewed(&note.id, true).await.unwrap();
        let tag_only_with_img = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![
                    CaptureContextInput::Url {
                        url: "https://example.com/page".into(),
                        display_label: Some("Fetched Title".into()),
                        quote: Some("Important sentence.".into()),
                    },
                    CaptureContextInput::ImageManaged {
                        managed_path: managed,
                    },
                    CaptureContextInput::Text {
                        text: "visual".into(),
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(tag_only_with_img.reviewed_at, reviewed_with_img.reviewed_at);

        let img_removed = repo
            .save_note(SaveNoteInput {
                note_id: Some(note.id.clone()),
                body: "Edited body".into(),
                capture_contexts: vec![CaptureContextInput::Url {
                    url: "https://example.com/page".into(),
                    display_label: Some("Fetched Title".into()),
                    quote: Some("Important sentence.".into()),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert!(!img_removed.is_reviewed());
    }

    #[tokio::test]
    async fn set_note_reviewed_leaves_updated_at_and_last_opened_at_alone() {
        let repo = test_repo().await;
        let saved = repo
            .save_note(SaveNoteInput {
                note_id: Some("ts-check".into()),
                body: "Timestamp check".into(),
                capture_contexts: vec![],
                known_tags: None,
            })
            .await
            .unwrap();

        let fixed_updated = "2025-01-01T00:00:00Z";
        let fixed_opened = "2025-01-02T00:00:00Z";
        sqlx::query("UPDATE notes SET updated_at = ?, last_opened_at = ? WHERE id = ?")
            .bind(fixed_updated)
            .bind(fixed_opened)
            .bind(&saved.id)
            .execute(repo.pool())
            .await
            .unwrap();

        let reviewed = repo.set_note_reviewed(&saved.id, true).await.unwrap();
        assert!(reviewed.is_reviewed());
        assert_eq!(reviewed.updated_at, fixed_updated);
        assert_eq!(reviewed.last_opened_at.as_deref(), Some(fixed_opened));

        let unreviewed = repo.set_note_reviewed(&saved.id, false).await.unwrap();
        assert!(!unreviewed.is_reviewed());
        assert_eq!(unreviewed.updated_at, fixed_updated);
        assert_eq!(unreviewed.last_opened_at.as_deref(), Some(fixed_opened));

        let missing = repo.set_note_reviewed("does-not-exist", true).await;
        assert!(matches!(missing, Err(CoreError::NotFound(_))));
    }

    #[tokio::test]
    async fn list_notes_by_review_orders_newest_first_with_total_and_paging() {
        let repo = test_repo().await;
        seed_note_at(&repo, "n1", "One", "2026-04-01T10:00:00Z", &[]).await;
        seed_note_at(&repo, "n2", "Two", "2026-04-02T10:00:00Z", &["a"]).await;
        seed_note_at(&repo, "n3", "Three", "2026-04-03T10:00:00Z", &[]).await;
        seed_note_at(&repo, "n4", "Four", "2026-04-04T10:00:00Z", &["b"]).await;
        seed_note_at(&repo, "n5", "Five", "2026-04-05T10:00:00Z", &[]).await;

        repo.set_note_reviewed("n2", true).await.unwrap();
        repo.set_note_reviewed("n4", true).await.unwrap();

        let page1 = repo.list_notes_by_review(Some(false), 2, 0).await.unwrap();
        assert_eq!(page1.total, 3);
        let page1_ids: Vec<&str> = page1.notes.iter().map(|n| n.id.as_str()).collect();
        assert_eq!(page1_ids, vec!["n5", "n3"]);
        assert!(page1.notes.iter().all(|n| !n.reviewed));

        let page2 = repo.list_notes_by_review(Some(false), 2, 2).await.unwrap();
        assert_eq!(page2.total, 3);
        let page2_ids: Vec<&str> = page2.notes.iter().map(|n| n.id.as_str()).collect();
        assert_eq!(page2_ids, vec!["n1"]);

        let reviewed = repo.list_notes_by_review(Some(true), 10, 0).await.unwrap();
        assert_eq!(reviewed.total, 2);
        let reviewed_ids: Vec<&str> = reviewed.notes.iter().map(|n| n.id.as_str()).collect();
        assert_eq!(reviewed_ids, vec!["n4", "n2"]);
        assert!(reviewed.notes.iter().all(|n| n.reviewed));

        let all = repo.list_notes_by_review(None, 3, 1).await.unwrap();
        assert_eq!(all.total, 5);
        let all_ids: Vec<&str> = all.notes.iter().map(|n| n.id.as_str()).collect();
        assert_eq!(all_ids, vec!["n4", "n3", "n2"]);
        assert_eq!(
            all.notes.iter().map(|n| n.reviewed).collect::<Vec<_>>(),
            vec![true, false, true]
        );
    }

    #[tokio::test]
    async fn assign_tags_adds_dedupes_validates_and_preserves_body_and_timestamps() {
        let repo = test_repo().await;

        // Pre-seed a canonical text_context "Cryptography" on another note.
        repo.save_note(SaveNoteInput {
            note_id: Some("other".into()),
            body: "Other note".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "Cryptography".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();

        let target = repo
            .save_note(SaveNoteInput {
                note_id: Some("target".into()),
                body: "Original body".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "Rust".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let fixed_updated = "2025-06-01T00:00:00Z";
        let fixed_opened = "2025-06-02T00:00:00Z";
        sqlx::query("UPDATE notes SET updated_at = ?, last_opened_at = ? WHERE id = ?")
            .bind(fixed_updated)
            .bind(fixed_opened)
            .bind(&target.id)
            .execute(repo.pool())
            .await
            .unwrap();

        // Stale expected_updated_at fails with exact message and writes nothing.
        let stale_err = repo
            .assign_tags(
                &target.id,
                "1999-01-01T00:00:00Z",
                &["new-tag".into()],
                true,
            )
            .await
            .unwrap_err();
        match stale_err {
            CoreError::Invalid(msg) => {
                assert_eq!(msg, "note changed since it was read; read it again");
            }
            other => panic!("expected Invalid error, got {other:?}"),
        }
        let after_stale = repo.get_note(&target.id).await.unwrap().unwrap();
        assert_eq!(after_stale.capture_contexts.len(), 1);
        assert!(!after_stale.is_reviewed());

        // Empty or hash-only labels are rejected.
        for bad in ["", "   ", "#", "##  "] {
            let err = repo
                .assign_tags(&target.id, fixed_updated, &[bad.into()], false)
                .await
                .unwrap_err();
            assert!(matches!(err, CoreError::Invalid(_)));
        }

        // Missing note returns NotFound.
        let missing = repo
            .assign_tags("missing", fixed_updated, &["tag".into()], false)
            .await
            .unwrap_err();
        assert!(matches!(missing, CoreError::NotFound(_)));

        // Adds cleaned tags, dedupes case-insensitively against existing and input, reuses existing text_context.
        let updated = repo
            .assign_tags(
                &target.id,
                fixed_updated,
                &[
                    "  #rust ".into(),
                    "#cryptography".into(),
                    "GPUI".into(),
                    "gpui".into(),
                ],
                true,
            )
            .await
            .unwrap();

        assert_eq!(updated.body, "Original body");
        assert_eq!(updated.updated_at, fixed_updated);
        assert_eq!(updated.last_opened_at.as_deref(), Some(fixed_opened));
        assert!(updated.is_reviewed());

        let labels: Vec<&str> = updated
            .capture_contexts
            .iter()
            .filter_map(|c| c.text_value.as_deref())
            .collect();
        let mut sorted_labels = labels.clone();
        sorted_labels.sort_unstable();
        assert_eq!(sorted_labels, vec!["Cryptography", "GPUI", "Rust"]);

        // Reused existing text_contexts row for "Cryptography" (no duplicate).
        let tc_count: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM text_contexts WHERE normalized_label = 'cryptography'",
        )
        .fetch_one(repo.pool())
        .await
        .unwrap();
        assert_eq!(tc_count, 1);

        // content_hash matches what save_note produces for the same body + tags.
        let reference = repo
            .save_note(SaveNoteInput {
                note_id: Some("reference".into()),
                body: "Original body".into(),
                capture_contexts: labels
                    .iter()
                    .map(|label| CaptureContextInput::Text {
                        text: (*label).to_string(),
                    })
                    .collect(),
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(updated.content_hash, reference.content_hash);

        // FTS5 index was updated so the newly assigned tag is searchable.
        let search_hits = repo.search_notes("gpui", 10).await.unwrap();
        assert!(search_hits.iter().any(|h| h.id == target.id && h.reviewed));
    }

    #[tokio::test]
    async fn save_note_known_tags_preserves_external_tags_and_removes_deleted_ones() {
        let repo = test_repo().await;
        let saved = repo
            .save_note(SaveNoteInput {
                note_id: Some("merge-note".into()),
                body: "Collaborative note".into(),
                capture_contexts: vec![
                    CaptureContextInput::Text {
                        text: "alpha".into(),
                    },
                    CaptureContextInput::Text {
                        text: "beta".into(),
                    },
                ],
                known_tags: None,
            })
            .await
            .unwrap();

        // External agent adds "agent-tag" while the editor has the note open.
        repo.assign_tags(&saved.id, &saved.updated_at, &["agent-tag".into()], true)
            .await
            .unwrap();

        // Editor removes "alpha", keeps "beta", adds "gamma", and passes known_tags = ["alpha", "beta"].
        let after_save = repo
            .save_note(SaveNoteInput {
                note_id: Some(saved.id.clone()),
                body: "Collaborative note".into(),
                capture_contexts: vec![
                    CaptureContextInput::Text {
                        text: "beta".into(),
                    },
                    CaptureContextInput::Text {
                        text: "gamma".into(),
                    },
                ],
                known_tags: Some(vec!["alpha".into(), "beta".into()]),
            })
            .await
            .unwrap();

        let labels: Vec<&str> = after_save
            .capture_contexts
            .iter()
            .filter_map(|c| c.text_value.as_deref())
            .collect();
        assert_eq!(labels, vec!["beta", "gamma", "agent-tag"]);
        // Body didn't change, so review status set by the agent is preserved.
        assert!(after_save.is_reviewed());

        // Passing known_tags: None keeps full-replace behavior.
        let replaced = repo
            .save_note(SaveNoteInput {
                note_id: Some(saved.id.clone()),
                body: "Collaborative note".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "only".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        let replaced_labels: Vec<&str> = replaced
            .capture_contexts
            .iter()
            .filter_map(|c| c.text_value.as_deref())
            .collect();
        assert_eq!(replaced_labels, vec!["only"]);
    }

    #[tokio::test]
    async fn concurrent_tag_creation_converges_deterministically_and_remaps_notes() {
        // Two devices independently create "rust" / "Rust" with different IDs.
        let tag_a = super::SyncTag {
            id: "tag-a".into(),
            label: "Rust".into(),
            normalized_label: "rust".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T10:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let tag_b = super::SyncTag {
            id: "tag-b".into(),
            label: "rust".into(),
            normalized_label: "rust".into(),
            created_at: "2026-04-01T10:05:00Z".into(),
            updated_at: "2026-04-01T10:05:00Z".into(),
            updated_by_device_id: "dev-b".into(),
        };

        // Device 1 starts with tag_a, then receives tag_b.
        let dev1 = test_repo().await;
        dev1.apply_remote_tag_upsert(&tag_a).await.unwrap();
        let note1 = dev1
            .save_note(SaveNoteInput {
                note_id: Some("n1".into()),
                body: "Device 1 note".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "Rust".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(
            note1.capture_contexts[0].text_context_id.as_deref(),
            Some("tag-a")
        );
        let outcome1 = dev1.apply_remote_tag_upsert(&tag_b).await.unwrap();
        assert_eq!(
            outcome1,
            super::TagReconcileOutcome::Merged {
                canonical_id: "tag-a".into(),
                merged_from_id: "tag-b".into(),
                label: "rust".into(),
            }
        );

        // Device 2 starts with tag_b (and a note referencing tag_b), then receives tag_a.
        let dev2 = test_repo().await;
        dev2.apply_remote_tag_upsert(&tag_b).await.unwrap();
        let note2 = dev2
            .save_note(SaveNoteInput {
                note_id: Some("n2".into()),
                body: "Device 2 note".into(),
                capture_contexts: vec![CaptureContextInput::Text {
                    text: "rust".into(),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        assert_eq!(
            note2.capture_contexts[0].text_context_id.as_deref(),
            Some("tag-b")
        );
        let outcome2 = dev2.apply_remote_tag_upsert(&tag_a).await.unwrap();
        assert_eq!(
            outcome2,
            super::TagReconcileOutcome::Merged {
                canonical_id: "tag-a".into(),
                merged_from_id: "tag-b".into(),
                label: "rust".into(),
            }
        );

        // Both devices converge to identical tag state and canonical alias.
        assert_eq!(
            dev1.list_tags_for_sync().await.unwrap(),
            dev2.list_tags_for_sync().await.unwrap()
        );
        assert_eq!(dev1.resolve_canonical_tag_id("tag-b").await.unwrap(), "tag-a");
        assert_eq!(dev2.resolve_canonical_tag_id("tag-b").await.unwrap(), "tag-a");

        // Device 2's note was cleanly remapped from tag-b to tag-a with zero dangling refs.
        let reloaded_n2 = dev2.get_note("n2").await.unwrap().unwrap();
        assert_eq!(reloaded_n2.capture_contexts.len(), 1);
        assert_eq!(
            reloaded_n2.capture_contexts[0].text_context_id.as_deref(),
            Some("tag-a")
        );
        assert_eq!(
            reloaded_n2.capture_contexts[0].text_value.as_deref(),
            Some("rust")
        );
        let dangling: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM capture_contexts WHERE context_type = 'text' AND text_context_id IS NULL",
        )
        .fetch_one(dev2.pool())
        .await
        .unwrap();
        assert_eq!(dangling, 0);

        // Re-delivering tag_b is idempotent.
        assert_eq!(
            dev2.apply_remote_tag_upsert(&tag_b).await.unwrap(),
            super::TagReconcileOutcome::Ignored
        );
    }

    #[tokio::test]
    async fn concurrent_tag_rename_converges_regardless_of_arrival_order() {
        let base = super::SyncTag {
            id: "tag-1".into(),
            label: "Crypto".into(),
            normalized_label: "crypto".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T10:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        // Same UTC instant (+03:00 vs Z); dev-b > dev-a breaks the tie deterministically.
        let rename_a = super::SyncTag {
            id: "tag-1".into(),
            label: "Applied Crypto".into(),
            normalized_label: "applied crypto".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T14:00:00+03:00".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let rename_b = super::SyncTag {
            id: "tag-1".into(),
            label: "Cryptography".into(),
            normalized_label: "cryptography".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T11:00:00Z".into(),
            updated_by_device_id: "dev-b".into(),
        };

        let dev1 = test_repo().await;
        dev1.apply_remote_tag_upsert(&base).await.unwrap();
        dev1.save_note(SaveNoteInput {
            note_id: Some("n1".into()),
            body: "Encryption notes".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "Crypto".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();
        dev1.apply_remote_tag_upsert(&rename_a).await.unwrap();
        dev1.apply_remote_tag_upsert(&rename_b).await.unwrap();

        let dev2 = test_repo().await;
        dev2.apply_remote_tag_upsert(&base).await.unwrap();
        dev2.apply_remote_tag_upsert(&rename_b).await.unwrap();
        assert_eq!(
            dev2.apply_remote_tag_upsert(&rename_a).await.unwrap(),
            super::TagReconcileOutcome::Ignored
        );

        assert_eq!(
            dev1.list_tags_for_sync().await.unwrap(),
            dev2.list_tags_for_sync().await.unwrap()
        );
        assert_eq!(
            dev1.get_tag_for_sync("tag-1").await.unwrap().unwrap().label,
            "Cryptography"
        );
        assert_eq!(
            dev1.search_notes("Cryptography", 5).await.unwrap().len(),
            1
        );
    }

    #[tokio::test]
    async fn concurrent_rename_colliding_with_existing_label_merges_without_unique_violation() {
        let repo = test_repo().await;
        let tag_old = super::SyncTag {
            id: "tag-1".into(),
            label: "Old".into(),
            normalized_label: "old".into(),
            created_at: "2026-04-01T09:00:00Z".into(),
            updated_at: "2026-04-01T09:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let tag_target = super::SyncTag {
            id: "tag-2".into(),
            label: "Systems".into(),
            normalized_label: "systems".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T10:00:00Z".into(),
            updated_by_device_id: "dev-b".into(),
        };
        repo.apply_remote_tag_upsert(&tag_old).await.unwrap();
        repo.apply_remote_tag_upsert(&tag_target).await.unwrap();

        // Note has BOTH tags; merging must deduplicate per note.
        repo.save_note(SaveNoteInput {
            note_id: Some("both".into()),
            body: "Has both tags".into(),
            capture_contexts: vec![
                CaptureContextInput::Text { text: "Old".into() },
                CaptureContextInput::Text {
                    text: "Systems".into(),
                },
            ],
            known_tags: None,
        })
        .await
        .unwrap();

        // Remote renames tag-1 -> "systems" (colliding with tag-2).
        let rename_old = super::SyncTag {
            id: "tag-1".into(),
            label: "systems".into(),
            normalized_label: "systems".into(),
            created_at: "2026-04-01T09:00:00Z".into(),
            updated_at: "2026-04-01T12:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let outcome = repo.apply_remote_tag_upsert(&rename_old).await.unwrap();
        assert_eq!(
            outcome,
            super::TagReconcileOutcome::Merged {
                canonical_id: "tag-1".into(),
                merged_from_id: "tag-2".into(),
                label: "systems".into(),
            }
        );

        let tags = repo.list_tags_for_sync().await.unwrap();
        assert_eq!(tags.len(), 1);
        assert_eq!(tags[0].id, "tag-1");
        assert_eq!(tags[0].label, "systems");

        let note = repo.get_note("both").await.unwrap().unwrap();
        assert_eq!(note.capture_contexts.len(), 1);
        assert_eq!(
            note.capture_contexts[0].text_context_id.as_deref(),
            Some("tag-1")
        );
    }

    #[tokio::test]
    async fn concurrent_rename_and_delete_converge_deterministically() {
        let base = super::SyncTag {
            id: "tag-x".into(),
            label: "Draft".into(),
            normalized_label: "draft".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T10:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };

        // Case 1: Delete is newer than rename -> delete wins in both orders.
        let older_rename = super::SyncTag {
            id: "tag-x".into(),
            label: "Published".into(),
            normalized_label: "published".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T11:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let newer_delete = super::SyncTagDelete {
            id: "tag-x".into(),
            deleted_at: "2026-04-01T12:00:00Z".into(),
            device_id: "dev-b".into(),
        };

        let r1 = test_repo().await;
        r1.apply_remote_tag_upsert(&base).await.unwrap();
        r1.save_note(SaveNoteInput {
            note_id: Some("n1".into()),
            body: "Tagged note".into(),
            capture_contexts: vec![CaptureContextInput::Text {
                text: "Draft".into(),
            }],
            known_tags: None,
        })
        .await
        .unwrap();
        r1.apply_remote_tag_upsert(&older_rename).await.unwrap();
        assert_eq!(
            r1.apply_remote_tag_delete(&newer_delete).await.unwrap(),
            super::TagReconcileOutcome::Deleted { id: "tag-x".into() }
        );
        assert!(r1.get_tag_for_sync("tag-x").await.unwrap().is_none());
        assert!(
            r1.get_note("n1")
                .await
                .unwrap()
                .unwrap()
                .capture_contexts
                .is_empty()
        );
        assert!(r1.search_notes("Published", 5).await.unwrap().is_empty());

        let r2 = test_repo().await;
        r2.apply_remote_tag_upsert(&base).await.unwrap();
        r2.apply_remote_tag_delete(&newer_delete).await.unwrap();
        assert_eq!(
            r2.apply_remote_tag_upsert(&older_rename).await.unwrap(),
            super::TagReconcileOutcome::Ignored
        );
        assert_eq!(
            r1.list_tags_for_sync().await.unwrap(),
            r2.list_tags_for_sync().await.unwrap()
        );

        // Case 2: Exact tie on (timestamp, device_id) -> delete wins in both orders.
        let tied_rename = super::SyncTag {
            id: "tag-x".into(),
            label: "Tied".into(),
            normalized_label: "tied".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T15:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let tied_delete = super::SyncTagDelete {
            id: "tag-x".into(),
            deleted_at: "2026-04-01T15:00:00Z".into(),
            device_id: "dev-a".into(),
        };

        let t1 = test_repo().await;
        t1.apply_remote_tag_upsert(&tied_rename).await.unwrap();
        assert_eq!(
            t1.apply_remote_tag_delete(&tied_delete).await.unwrap(),
            super::TagReconcileOutcome::Deleted { id: "tag-x".into() }
        );
        let t2 = test_repo().await;
        t2.apply_remote_tag_delete(&tied_delete).await.unwrap();
        assert_eq!(
            t2.apply_remote_tag_upsert(&tied_rename).await.unwrap(),
            super::TagReconcileOutcome::Ignored
        );
        assert!(t1.list_tags_for_sync().await.unwrap().is_empty());
        assert!(t2.list_tags_for_sync().await.unwrap().is_empty());

        // Case 3: Rename strictly newer than delete -> rename wins (resurrects if delete arrived first).
        let newer_rename = super::SyncTag {
            id: "tag-x".into(),
            label: "Resurrected".into(),
            normalized_label: "resurrected".into(),
            created_at: "2026-04-01T10:00:00Z".into(),
            updated_at: "2026-04-01T16:00:00Z".into(),
            updated_by_device_id: "dev-a".into(),
        };
        let older_delete = super::SyncTagDelete {
            id: "tag-x".into(),
            deleted_at: "2026-04-01T15:00:00Z".into(),
            device_id: "dev-b".into(),
        };

        let w1 = test_repo().await;
        w1.apply_remote_tag_upsert(&newer_rename).await.unwrap();
        assert_eq!(
            w1.apply_remote_tag_delete(&older_delete).await.unwrap(),
            super::TagReconcileOutcome::Ignored
        );

        let w2 = test_repo().await;
        w2.apply_remote_tag_delete(&older_delete).await.unwrap();
        assert_eq!(
            w2.apply_remote_tag_upsert(&newer_rename).await.unwrap(),
            super::TagReconcileOutcome::Applied {
                canonical_id: "tag-x".into(),
                label: "Resurrected".into(),
            }
        );
        assert_eq!(
            w1.list_tags_for_sync().await.unwrap(),
            w2.list_tags_for_sync().await.unwrap()
        );
    }

    #[tokio::test]
    async fn content_hashed_images_deduplicate_across_file_and_paste() {
        let repo = test_repo().await;
        let (_img_dir, png_path) = fixture_png_path();
        let bytes = fs::read(&png_path).unwrap();
        let expected_sha = super::sha256_hex(&bytes);
        assert_eq!(expected_sha.len(), 64);

        let first = repo
            .save_note(SaveNoteInput {
                note_id: Some("img-1".into()),
                body: "Via file".into(),
                capture_contexts: vec![CaptureContextInput::ImageFile {
                    source_path: png_path,
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let second = repo
            .save_note(SaveNoteInput {
                note_id: Some("img-2".into()),
                body: "Via paste with different name".into(),
                capture_contexts: vec![CaptureContextInput::ImagePasted {
                    bytes: bytes.clone().into(),
                    mime_type: "image/png".into(),
                    file_name: Some("different-name.PNG".into()),
                }],
                known_tags: None,
            })
            .await
            .unwrap();

        let ctx1 = &first.capture_contexts[0];
        let ctx2 = &second.capture_contexts[0];
        assert_eq!(ctx1.image_sha256(), Some(expected_sha.as_str()));
        assert_eq!(ctx2.image_sha256(), Some(expected_sha.as_str()));
        assert_eq!(ctx1.managed_path(), ctx2.managed_path());
        assert!(
            ctx1.managed_path()
                .unwrap()
                .ends_with(&format!("{expected_sha}.png"))
        );

        // Only a single deduplicated file should exist in images_dir.
        let image_files: Vec<_> = fs::read_dir(&repo.paths().images_dir)
            .unwrap()
            .filter_map(Result::ok)
            .collect();
        assert_eq!(image_files.len(), 1);

        // A distinct image gets a distinct content-hashed filename without collision.
        let other_bytes = b"different-image-payload".to_vec();
        let other_sha = super::sha256_hex(&other_bytes);
        let third = repo
            .save_note(SaveNoteInput {
                note_id: Some("img-3".into()),
                body: "Different image".into(),
                capture_contexts: vec![CaptureContextInput::ImagePasted {
                    bytes: other_bytes.into(),
                    mime_type: "image/jpeg".into(),
                    file_name: Some("photo.JPEG".into()),
                }],
                known_tags: None,
            })
            .await
            .unwrap();
        let ctx3 = &third.capture_contexts[0];
        assert_eq!(ctx3.image_sha256(), Some(other_sha.as_str()));
        assert!(
            ctx3.managed_path()
                .unwrap()
                .ends_with(&format!("{other_sha}.jpg"))
        );
        assert_ne!(ctx3.managed_path(), ctx1.managed_path());
    }

    #[tokio::test]
    async fn migrates_and_deduplicates_legacy_managed_images_safely() {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        paths.ensure_dirs().unwrap();
        let pool = connect(&paths).await.unwrap();
        let repo = NoteRepository::new(pool.clone(), paths.clone());

        // Seed two legacy UUID-named files with identical bytes and one missing file.
        let (_img_dir, png_path) = fixture_png_path();
        let bytes = fs::read(&png_path).unwrap();
        let expected_sha = super::sha256_hex(&bytes);
        let legacy_a = paths.images_dir.join("11111111-1111-1111-1111-111111111111.png");
        let legacy_b = paths.images_dir.join("22222222-2222-2222-2222-222222222222.png");
        let missing = paths.images_dir.join("33333333-3333-3333-3333-333333333333.png");
        fs::write(&legacy_a, &bytes).unwrap();
        fs::write(&legacy_b, &bytes).unwrap();

        for (note_id, ctx_id, path) in [
            ("n-a", "c-a", &legacy_a),
            ("n-b", "c-b", &legacy_b),
            ("n-missing", "c-missing", &missing),
        ] {
            sqlx::query(
                "INSERT INTO notes (id, body, content_hash, analysis_status, created_at, updated_at)
                 VALUES (?, 'legacy', 'h', 'not_requested', '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
            )
            .bind(note_id)
            .execute(&pool)
            .await
            .unwrap();
            sqlx::query(
                "INSERT INTO capture_contexts
                    (id, note_id, context_type, managed_path, image_sha256, created_at, updated_at)
                 VALUES (?, ?, 'image', ?, NULL, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
            )
            .bind(ctx_id)
            .bind(note_id)
            .bind(path.display().to_string())
            .execute(&pool)
            .await
            .unwrap();
        }

        let report = repo.migrate_legacy_managed_images().await.unwrap();
        assert_eq!(report.migrated, 2);
        assert_eq!(report.deduplicated, 1);
        assert_eq!(report.skipped_missing, 1);

        let note_a = repo.get_note("n-a").await.unwrap().unwrap();
        let note_b = repo.get_note("n-b").await.unwrap().unwrap();
        assert_eq!(
            note_a.capture_contexts[0].image_sha256(),
            Some(expected_sha.as_str())
        );
        assert_eq!(
            note_b.capture_contexts[0].image_sha256(),
            Some(expected_sha.as_str())
        );
        assert_eq!(
            note_a.capture_contexts[0].managed_path(),
            note_b.capture_contexts[0].managed_path()
        );
        let dedup_path = Path::new(note_a.capture_contexts[0].managed_path().unwrap());
        assert!(dedup_path.is_file());
        assert_eq!(fs::read(dedup_path).unwrap(), bytes);
        assert!(!legacy_a.exists());
        assert!(!legacy_b.exists());

        // Missing file row stayed intact without crashing migration.
        let note_missing = repo.get_note("n-missing").await.unwrap().unwrap();
        assert!(note_missing.capture_contexts[0].image_sha256().is_none());

        // Second run is idempotent.
        let second = repo.migrate_legacy_managed_images().await.unwrap();
        assert_eq!(second.migrated, 0);
        assert_eq!(second.deduplicated, 0);
        assert_eq!(second.skipped_missing, 1);
    }

    async fn outbox(repo: &NoteRepository) -> Vec<(String, String, String)> {
        sqlx::query_as("SELECT kind, hlc, data FROM sync_outbox ORDER BY id")
            .fetch_all(repo.pool())
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn sync_clock_survives_skew_remote_ingest_and_reopen() {
        let repo = test_repo().await;
        seed_note_at(&repo, "n", "body", "2026-01-01", &[]).await;
        let note = repo.get_note_for_sync("n").await.unwrap().unwrap();
        let (wall, _, device) = repo.sync_clock().await.unwrap();
        assert!(wall > 0);
        let peer = test_repo().await.sync_clock().await.unwrap().2;
        assert_ne!(peer, device);
        repo.set_sync_enabled(true).await.unwrap();
        let before = repo.sync_clock().await.unwrap();
        assert!(
            repo.apply_remote_note_with_hlc(&note, Some("invalid"))
                .await
                .is_err()
        );
        assert_eq!(repo.sync_clock().await.unwrap(), before);
        for (incoming, expected) in [(12, 13), (13, 14), (3, 15), (9998, 9999)] {
            let stamp = format!("8000000000000:{incoming:04}:{peer}");
            repo.apply_remote_note_with_hlc(&note, Some(&stamp))
                .await
                .unwrap();
            assert_eq!(
                repo.sync_clock().await.unwrap(),
                (8000000000000, expected, device.clone())
            );
        }
        assert!(outbox(&repo).await.is_empty());
        repo.pool().close().await;
        let reopened =
            NoteRepository::new(connect(repo.paths()).await.unwrap(), repo.paths().clone());
        reopened.set_note_reviewed("n", true).await.unwrap();
        reopened.set_note_reviewed("n", false).await.unwrap();
        let ops = outbox(&reopened).await;
        assert_eq!(ops[0].1, format!("8000000000001:0000:{device}"));
        assert_eq!(ops[1].1, format!("8000000000001:0001:{device}"));
        reopened.set_sync_enabled(false).await.unwrap();
        reopened.delete_note("n").await.unwrap();
        assert_eq!(ops, outbox(&reopened).await);
        assert_eq!(reopened.sync_clock().await.unwrap().1, 2);
    }

    #[tokio::test]
    async fn remote_tombstones_do_not_echo_or_suppress_later_local_writes() {
        let repo = test_repo().await;
        repo.set_sync_enabled(true).await.unwrap();
        let delete = super::SyncTagDelete {
            id: "absent".into(),
            deleted_at: "2026-01-01T00:00:00Z".into(),
            device_id: uuid::Uuid::new_v4().to_string(),
        };
        let stamp = format!("8000000000000:0000:{}", delete.device_id);
        for counter in [1, 2] {
            repo.apply_remote_tag_delete_with_hlc(&delete, Some(&stamp))
                .await
                .unwrap();
            assert_eq!(repo.sync_clock().await.unwrap().1, counter);
        }
        assert!(outbox(&repo).await.is_empty());
        seed_note_at(&repo, "n", "local", "2026-01-01", &[]).await;
        assert_eq!(outbox(&repo).await[0].0, "note_upsert");
    }

    #[tokio::test]
    async fn sync_rollback_restores_both_clock_and_outbox() {
        let repo = test_repo().await;
        repo.set_sync_enabled(true).await.unwrap();
        let before = repo.sync_clock().await.unwrap();
        let mut tx = repo.pool().begin().await.unwrap();
        sqlx::query(
            "INSERT INTO text_contexts(id,label,normalized_label,created_at,updated_at)
                     VALUES ('t','x','x','now','now')",
        )
        .execute(&mut *tx)
        .await
        .unwrap();
        let count: i64 = sqlx::query_scalar("SELECT count(*) FROM sync_outbox")
            .fetch_one(&mut *tx)
            .await
            .unwrap();
        assert_eq!(count, 1);
        tx.rollback().await.unwrap();
        assert_eq!(before, repo.sync_clock().await.unwrap());
        assert!(outbox(&repo).await.is_empty());
    }

    #[tokio::test]
    async fn sync_tracks_saved_mutations_only_when_enabled() {
        for enabled in [false, true] {
            let repo = test_repo().await;
            if enabled {
                repo.set_sync_enabled(true).await.unwrap();
            }
            let (_dir, source_path) = fixture_png_path();
            let saved = repo
                .save_note(SaveNoteInput {
                    note_id: Some("n".into()),
                    body: "original".into(),
                    known_tags: None,
                    capture_contexts: vec![
                        CaptureContextInput::Text { text: "tag".into() },
                        CaptureContextInput::Url {
                            url: "https://example.org".into(),
                            display_label: None,
                            quote: None,
                        },
                        CaptureContextInput::Source(SourceCapture {
                            quote: Some("passage".into()),
                            uri: Some(format!("file://{source_path}")),
                            ..Default::default()
                        }),
                        CaptureContextInput::ImageFile {
                            source_path: source_path.clone(),
                        },
                    ],
                })
                .await
                .unwrap();
            let tag = saved
                .capture_contexts
                .iter()
                .find_map(|c| c.text_context_id.as_deref())
                .unwrap();
            let before = repo.sync_clock().await.unwrap();
            repo.refresh_all_url_titles().await.unwrap();
            repo.process_next_url_title_job().await.unwrap();
            sqlx::query("DELETE FROM note_search")
                .execute(repo.pool())
                .await
                .unwrap();
            assert_eq!(before, repo.sync_clock().await.unwrap());
            repo.rename_text_context(tag, "renamed").await.unwrap();
            repo.delete_text_context(tag).await.unwrap();
            repo.set_note_reviewed("n", true).await.unwrap();
            seed_note_at(&repo, "n", "edited", "2026-01-01", &[]).await;
            seed_note_at(&repo, "b", "other", "2026-01-01", &[]).await;
            sqlx::query(
                "INSERT INTO note_links(id,synthesis_note_id,source_b_id,relation,created_at)
                         VALUES ('l','n','b','connection','now')",
            )
            .execute(repo.pool())
            .await
            .unwrap();
            let state = crate::logic::memory::next_memory_state("n", None, 0.8, Utc::now());
            repo.upsert_note_memory(&state).await.unwrap();
            repo.upsert_note_memory(&crate::logic::memory::next_memory_state(
                "n",
                Some(&state),
                0.5,
                Utc::now(),
            ))
            .await
            .unwrap();
            repo.delete_note("n").await.unwrap();
            let ops = outbox(&repo).await;
            if !enabled {
                assert!(ops.is_empty());
                continue;
            }
            assert!(ops.windows(2).all(|pair| pair[0].1 < pair[1].1));
            for (kind, count) in [
                ("tag_upsert", 1),
                ("tag_rename", 1),
                ("tag_delete", 1),
                ("context_upsert", 4),
                ("context_delete", 4),
                ("note_upsert", 4),
                ("note_delete", 1),
                ("note_link_upsert", 1),
                ("note_link_delete", 1),
                ("note_memory_review", 2),
            ] {
                assert_eq!(
                    ops.iter().filter(|op| op.0 == kind).count(),
                    count,
                    "{kind}"
                );
            }
            let data = ops.iter().map(|op| op.2.as_str()).collect::<String>();
            assert!(
                data.contains("image/png")
                    && data.contains(&format!(
                        "\"byte_len\":{}",
                        std::fs::metadata(&source_path).unwrap().len()
                    ))
            );
            assert!(data.contains("passage") && data.contains("edited"));
            assert!(data.contains(&super::sha256_file_hex(Path::new(&source_path)).unwrap()));
            for private in [
                "source_path",
                "managed_path",
                "url_title_status",
                &source_path,
            ] {
                assert!(!data.contains(private));
            }
        }
    }

    async fn test_repo() -> TestRepo {
        test_repo_with_url_fetcher(vec![UrlTitleFetchResult::Failed("network disabled".into())])
            .await
    }

    async fn test_repo_with_url_fetcher(results: Vec<UrlTitleFetchResult>) -> TestRepo {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        paths.ensure_dirs().unwrap();
        let pool = connect(&paths).await.unwrap();

        let repo = NoteRepository::new_with_url_title_fetcher(
            pool,
            paths,
            Arc::new(StubUrlTitleFetcher::new(results)),
        );
        TestRepo { _temp: temp, repo }
    }

    fn fixture_png_path() -> (TempDir, String) {
        let temp = TempDir::new().unwrap();
        let path = temp.path().join("fixture.png");

        fs::write(
            &path,
            [
                137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0,
                1, 8, 6, 0, 0, 0, 31, 21, 196, 137, 0, 0, 0, 13, 73, 68, 65, 84, 120, 156, 99, 248,
                15, 4, 0, 9, 251, 3, 253, 160, 77, 167, 219, 0, 0, 0, 0, 73, 69, 78, 68, 174, 66,
                96, 130,
            ],
        )
        .unwrap();

        let path_str = path.display().to_string();
        (temp, path_str)
    }

    struct StubUrlTitleFetcher {
        results: Mutex<VecDeque<UrlTitleFetchResult>>,
    }

    impl StubUrlTitleFetcher {
        fn new(results: Vec<UrlTitleFetchResult>) -> Self {
            Self {
                results: Mutex::new(results.into()),
            }
        }
    }

    impl UrlTitleFetcher for StubUrlTitleFetcher {
        fn fetch<'a>(&'a self, _url: &'a str) -> UrlTitleFetchFuture<'a> {
            Box::pin(async move {
                self.results
                    .lock()
                    .unwrap()
                    .pop_front()
                    .unwrap_or(UrlTitleFetchResult::Failed("missing stub response".into()))
            })
        }
    }
}
