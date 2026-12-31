//! Call start and shutdown on an IO dispatcher. Note operations are suspend functions.
mod records;
pub use records::*;

use seton_core::{AppPaths, Core, CoreError};
use std::{
    path::Path,
    sync::{Arc, Mutex},
};

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum MobileError {
    #[error("Database error: {message}")]
    Database { message: String },
    #[error("Migration error: {message}")]
    Migration { message: String },
    #[error("IO error: {message}")]
    Io { message: String },
    #[error("Not found: {message}")]
    NotFound { message: String },
    #[error("Invalid input: {message}")]
    Invalid { message: String },
    #[error("Runtime error: {message}")]
    Runtime { message: String },
    #[error("Math error: {message}")]
    Math { message: String },
    #[error("Workspace is closed")]
    Closed,
}

impl From<CoreError> for MobileError {
    fn from(error: CoreError) -> Self {
        match error {
            CoreError::Db(e) => Self::Database {
                message: e.to_string(),
            },
            CoreError::Migration(e) => Self::Migration {
                message: e.to_string(),
            },
            CoreError::Io(e) => Self::Io {
                message: e.to_string(),
            },
            CoreError::NotFound(message) => Self::NotFound { message },
            CoreError::Invalid(message) => Self::Invalid { message },
            CoreError::Runtime(message) => Self::Runtime { message },
            CoreError::Math(message) => Self::Math { message },
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, uniffi::Enum)]
pub enum SyncStatus {
    Stopped,
    Unpaired,
}

struct Workspace {
    core: Core,
    sync: SyncStatus,
}

#[derive(uniffi::Object)]
pub struct MobileCore {
    workspace: Mutex<Option<Workspace>>,
}

type Result<T> = std::result::Result<T, MobileError>;

impl MobileCore {
    fn with_workspace<T>(&self, f: impl FnOnce(&mut Workspace) -> T) -> Result<T> {
        let mut guard = self.workspace.lock().unwrap_or_else(|e| e.into_inner());
        guard.as_mut().map(f).ok_or(MobileError::Closed)
    }

    fn core(&self) -> Result<Core> {
        self.with_workspace(|w| w.core.clone())
    }
}

#[uniffi::export]
impl MobileCore {
    #[uniffi::constructor]
    pub fn start_with_paths(files_dir: String) -> Result<Arc<Self>> {
        let root = Path::new(&files_dir);
        if !root.is_absolute() {
            return Err(MobileError::Invalid {
                message: "Expected an absolute filesDir path".into(),
            });
        }
        let (core, _) = Core::start_with_paths(AppPaths::from_root(root))?;
        Ok(Arc::new(Self {
            workspace: Mutex::new(Some(Workspace {
                core,
                sync: SyncStatus::Stopped,
            })),
        }))
    }

    pub fn shutdown(&self) {
        let mut guard = self.workspace.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(workspace) = guard.take() {
            workspace.core.shutdown()
        }
    }

    pub async fn save_note(&self, input: SaveNoteInput) -> Result<NoteDetail> {
        let input = seton_core::SaveNoteInput {
            note_id: input.note_id,
            body: input.body,
            capture_contexts: input.capture_contexts.into_iter().map(Into::into).collect(),
            known_tags: input.known_tags,
        };
        Ok(self.core()?.save_note(input).await?.into())
    }

    pub async fn get_note(&self, note_id: String) -> Result<NoteDetail> {
        Ok(self.core()?.get_note(note_id).await?.into())
    }

    /// Soft-delete. Repeated calls preserve the original tombstone.
    pub async fn delete_note(&self, note_id: String) -> Result<()> {
        Ok(self.core()?.delete_note(note_id).await?)
    }

    /// Returns the replicated fields including deleted_at, or None for unknown IDs.
    pub async fn get_note_for_sync(&self, note_id: String) -> Result<Option<SyncNote>> {
        Ok(self
            .core()?
            .get_note_for_sync(note_id)
            .await?
            .map(Into::into))
    }

    pub async fn bootstrap_workspace(&self) -> Result<WorkspaceBootstrap> {
        Ok(self.core()?.bootstrap_workspace().await?.into())
    }

    pub async fn list_recent_notes(&self, limit: u32) -> Result<Vec<RecentNote>> {
        Ok(self
            .core()?
            .list_recent_notes(limit)
            .await?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    pub async fn search_notes(&self, query: String) -> Result<Vec<NoteSearchResult>> {
        Ok(self
            .core()?
            .search_notes(query)
            .await?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    /// No transport or background work until pairing is implemented.
    pub fn start_sync(&self) -> Result<SyncStatus> {
        self.with_workspace(|w| {
            w.sync = SyncStatus::Unpaired;
            w.sync
        })
    }

    pub fn stop_sync(&self) -> Result<()> {
        self.with_workspace(|w| w.sync = SyncStatus::Stopped)
    }

    pub fn sync_status(&self) -> Result<SyncStatus> {
        self.with_workspace(|w| w.sync)
    }
}

impl Drop for MobileCore {
    fn drop(&mut self) {
        self.shutdown()
    }
}

#[uniffi::export]
pub fn extract_inline_tags(body: String) -> Vec<String> {
    seton_core::extract_inline_tags(&body)
}

fn parse_date(value: &str) -> Result<chrono::NaiveDate> {
    value
        .parse::<chrono::NaiveDate>()
        .ok()
        .filter(|date| date.to_string() == value)
        .ok_or_else(|| MobileError::Invalid {
            message: format!("Expected ISO calendar date, got {value}"),
        })
}

/// Rank against a bootstrap snapshot without querying SQLite on each keystroke.
#[uniffi::export]
pub fn rank_text_context_suggestions(
    query: String,
    selected_labels: Vec<String>,
    known_text_contexts: Vec<KnownTextContext>,
    text_context_relationships: Vec<TextContextRelationship>,
) -> Vec<TagSuggestion> {
    let known: Vec<_> = known_text_contexts
        .into_iter()
        .map(|tag| seton_core::KnownTextContext {
            label: tag.label,
            normalized_label: tag.normalized_label,
            use_count: tag.use_count,
        })
        .collect();
    let relationships: Vec<_> = text_context_relationships
        .into_iter()
        .map(|pair| seton_core::TextContextRelationship {
            left: pair.left,
            right: pair.right,
            use_count: pair.use_count,
        })
        .collect();
    seton_core::logic::suggestions::rank_text_context_suggestions(
        &query,
        &selected_labels,
        &known,
        &relationships,
    )
    .into_iter()
    .map(|s| TagSuggestion {
        label: s.label,
        score: s.score,
        use_count: s.use_count,
        related_score: s.related_score,
    })
    .collect()
}

#[uniffi::export]
impl MobileCore {
    pub async fn list_editable_text_contexts(&self) -> Result<Vec<EditableTextContext>> {
        Ok(self
            .core()?
            .list_editable_text_contexts()
            .await?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    pub async fn rename_text_context(&self, id: String, label: String) -> Result<()> {
        Ok(self.core()?.rename_text_context(id, label).await?)
    }

    pub async fn rename_or_merge_text_context(&self, id: String, label: String) -> Result<bool> {
        Ok(self.core()?.rename_or_merge_text_context(id, label).await?)
    }

    pub async fn delete_text_context(&self, id: String) -> Result<()> {
        Ok(self.core()?.delete_text_context(id).await?)
    }

    pub async fn filter_notes_by_text_contexts(
        &self,
        labels: Vec<String>,
    ) -> Result<Vec<RecentNote>> {
        Ok(self
            .core()?
            .filter_notes_by_text_contexts(labels)
            .await?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    pub async fn assign_tags(
        &self,
        note_id: String,
        expected_updated_at: String,
        labels: Vec<String>,
        mark_reviewed: bool,
    ) -> Result<NoteDetail> {
        Ok(self
            .core()?
            .assign_tags(note_id, expected_updated_at, labels, mark_reviewed)
            .await?
            .into())
    }

    /// Sparse local calendar counts, inclusive and ordered by date.
    pub async fn note_counts_by_day(&self, from: String, to: String) -> Result<Vec<DayCount>> {
        Ok(self
            .core()?
            .note_counts_by_day(parse_date(&from)?, parse_date(&to)?)
            .await?
            .into_iter()
            .map(|(date, count)| DayCount {
                date: date.to_string(),
                count,
            })
            .collect())
    }

    pub async fn filter_notes_by_day(&self, date: String) -> Result<DayNotes> {
        let page = self.core()?.filter_notes_by_day(parse_date(&date)?).await?;
        Ok(DayNotes {
            date: page.date.to_string(),
            notes: page.notes.into_iter().map(Into::into).collect(),
            total: page.total,
        })
    }

    pub async fn list_notes_by_review(
        &self,
        reviewed: Option<bool>,
        limit: u32,
        offset: u32,
    ) -> Result<ReviewNotes> {
        Ok(self
            .core()?
            .list_notes_by_review(reviewed, limit.into(), offset.into())
            .await?
            .into())
    }

    pub async fn list_unreviewed_notes(&self) -> Result<ReviewNotes> {
        Ok(self.core()?.list_unreviewed_notes().await?.into())
    }

    pub async fn set_note_reviewed(&self, note_id: String, reviewed: bool) -> Result<NoteDetail> {
        Ok(self
            .core()?
            .set_note_reviewed(note_id, reviewed)
            .await?
            .into())
    }

    /// A one-shot request never starts transport while stopped or unpaired.
    pub fn trigger_sync(&self) -> Result<SyncStatus> {
        self.sync_status()
    }
}
