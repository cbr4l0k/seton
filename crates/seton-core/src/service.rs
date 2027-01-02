use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chrono::{Local, NaiveDate, Utc, Weekday};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::{Notify, mpsc, watch};

use crate::db::repository::{NoteRepository, SaveNoteInput};
use crate::db::schema::connect;
use crate::domain::note::{
    DayCounts, DayNotes, EditableTextContext, NoteDetail, NoteSearchResult, RecentNote,
    ReviewNotes, TextContextSuggestionData, UrlLabelLookup, WorkspaceBootstrap,
};
use crate::error::{CoreError, CoreResult};
use crate::logic::calendar::{YearMonth, grid_range, today_in};
use crate::logic::memory::{RecallGrade, grade_recall_locally, next_memory_state, split_sentences};
use crate::logic::resonance::ResonantEcho;
use crate::paths::AppPaths;

pub const DEFAULT_RECENT_LIMIT: i64 = 12;
pub const DEFAULT_SEARCH_LIMIT: i64 = 24;
pub const DEFAULT_GRAPH_FILTER_LIMIT: i64 = 48;
pub const DEFAULT_DAY_FILTER_LIMIT: usize = 200;
pub const DEFAULT_REVIEW_FILTER_LIMIT: i64 = 200;

const EXTERNAL_CHANGE_POLL_INTERVAL: Duration = Duration::from_secs(2);

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CoreEvent {
    UrlTitleUpdated {
        url: String,
        display_label: Option<String>,
        status: String,
    },
    ExternalChange,
}

#[derive(Clone, Copy, Debug)]
pub struct CoreOptions {
    /// Whether to start the background URL title worker immediately.
    /// Cold quick-capture launches can start with `false` and call
    /// `Core::ensure_url_worker_started()` if the main window opens.
    pub start_url_worker: bool,
}

impl Default for CoreOptions {
    fn default() -> Self {
        Self {
            start_url_worker: true,
        }
    }
}

struct CoreInner {
    rt: Mutex<Option<Runtime>>,
    handle: tokio::runtime::Handle,
    paths: AppPaths,
    repository: NoteRepository,
    sync_lock: tokio::sync::Mutex<()>,
    url_worker_wake: Arc<Notify>,
    url_worker_started: AtomicBool,
    event_tx: mpsc::UnboundedSender<CoreEvent>,
    shutdown_tx: watch::Sender<bool>,
}

/// Thread-safe, `Clone` facade over Seton's Tokio runtime, SQLite repository,
/// and background URL title worker.
///
/// Every async method spawns onto the internal Tokio runtime and awaits the
/// `JoinHandle`, so callers on GPUI's foreground executor (or any other async
/// runtime) can `.await` it directly without `block_on` or runtime adapters.
#[derive(Clone)]
pub struct Core {
    inner: Arc<CoreInner>,
}

impl Core {
    pub fn start_default() -> CoreResult<(Self, mpsc::UnboundedReceiver<CoreEvent>)> {
        let paths = AppPaths::resolve_default()?;
        Self::start_with_paths(paths)
    }

    pub fn start_with_paths(
        paths: AppPaths,
    ) -> CoreResult<(Self, mpsc::UnboundedReceiver<CoreEvent>)> {
        Self::start_with_options(paths, CoreOptions::default())
    }

    pub fn start_with_options(
        paths: AppPaths,
        options: CoreOptions,
    ) -> CoreResult<(Self, mpsc::UnboundedReceiver<CoreEvent>)> {
        paths.ensure_dirs()?;

        let rt = Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("seton-core")
            .enable_all()
            .build()
            .map_err(|err| CoreError::Runtime(format!("failed to start tokio runtime: {err}")))?;

        let handle = rt.handle().clone();
        let pool = rt.block_on(connect(&paths))?;
        let repository = NoteRepository::new(pool, paths.clone());

        let (event_tx, event_rx) = mpsc::unbounded_channel();
        let url_worker_wake = Arc::new(Notify::new());
        let (shutdown_tx, _shutdown_rx) = watch::channel(false);

        let core = Self {
            inner: Arc::new(CoreInner {
                rt: Mutex::new(Some(rt)),
                handle,
                paths,
                repository,
                sync_lock: tokio::sync::Mutex::new(()),
                url_worker_wake,
                url_worker_started: AtomicBool::new(false),
                event_tx,
                shutdown_tx,
            }),
        };

        if options.start_url_worker {
            core.ensure_url_worker_started();
        }

        Ok((core, event_rx))
    }

    /// Starts the background URL title worker and external database change
    /// watcher at most once. Safe to call from any thread; recovers stuck jobs
    /// before polling.
    pub fn ensure_url_worker_started(&self) {
        if self
            .inner
            .url_worker_started
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            return;
        }

        #[cfg(feature = "url-title-worker")]
        {
            let repo = self.inner.repository.clone();
            let wake = Arc::clone(&self.inner.url_worker_wake);
            let shutdown_rx = self.inner.shutdown_tx.subscribe();
            let event_tx = self.inner.event_tx.clone();

            self.inner.handle.spawn(async move {
                if let Err(err) = repo.recover_stuck_url_title_jobs().await {
                    log::error!("failed to recover stuck url title jobs: {err}");
                }
                run_url_title_worker(repo, wake, shutdown_rx, event_tx).await;
            });
        }

        let watcher_repo = self.inner.repository.clone();
        let watcher_shutdown_rx = self.inner.shutdown_tx.subscribe();
        let watcher_event_tx = self.inner.event_tx.clone();

        self.inner.handle.spawn(async move {
            run_external_change_watcher(
                watcher_repo,
                EXTERNAL_CHANGE_POLL_INTERVAL,
                watcher_shutdown_rx,
                watcher_event_tx,
            )
            .await;
        });
    }

    pub fn paths(&self) -> &AppPaths {
        &self.inner.paths
    }

    /// Gracefully stops the background worker, closes the SQLite pool, and shuts
    /// down the Tokio runtime.
    pub fn shutdown(&self) {
        self.inner.shutdown_tx.send_replace(true);
        let rt = self.inner.rt.lock().ok().and_then(|mut guard| guard.take());
        if let Some(rt) = rt {
            rt.block_on(self.inner.repository.pool().close());
            rt.shutdown_timeout(Duration::from_secs(1));
        }
    }

    pub(crate) fn block_on<F>(&self, fut: F) -> F::Output
    where
        F: std::future::Future,
    {
        self.inner.handle.block_on(fut)
    }

    async fn run_on_tokio<F, T>(&self, fut: F) -> CoreResult<T>
    where
        F: std::future::Future<Output = CoreResult<T>> + Send + 'static,
        T: Send + 'static,
    {
        self.inner
            .handle
            .spawn(fut)
            .await
            .map_err(|err| CoreError::Runtime(format!("core task join error: {err}")))?
    }

    /// Run one explicit sync on the core runtime. Serialize foreground and
    /// background callers sharing this device's log.
    pub async fn sync<T: crate::sync_transport::Transport + 'static>(
        &self,
        keys: Arc<crate::sync_crypto::MailboxKeys>,
        transport: T,
    ) -> Result<crate::SyncSummary, crate::SyncError> {
        let inner = self.inner.clone();
        self.inner
            .handle
            .spawn(async move {
                let _guard = inner.sync_lock.lock().await;
                let summary = crate::SyncClient::new(&inner.repository, &keys, &transport)
                    .sync()
                    .await?;
                let _ = inner.event_tx.send(CoreEvent::ExternalChange);
                Ok(summary)
            })
            .await
            .map_err(|err| CoreError::Runtime(format!("sync task join error: {err}")))?
    }

    pub async fn sync_local_status(&self) -> CoreResult<crate::SyncLocalStatus> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.sync_local_status().await })
            .await
    }

    pub async fn set_sync_enabled(&self, enabled: bool) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.set_sync_enabled(enabled).await })
            .await
    }

    pub async fn unpair_sync(&self) -> CoreResult<()> {
        let inner = self.inner.clone();
        self.run_on_tokio(async move {
            let _guard = inner.sync_lock.lock().await;
            inner.repository.unpair_sync().await
        })
        .await
    }

    pub async fn list_recent_notes(&self, limit: u32) -> CoreResult<Vec<RecentNote>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.list_recent_notes(limit.into()).await })
            .await
    }

    /// Includes tombstones, unlike the live workspace queries.
    pub async fn get_note_for_sync(&self, id: String) -> CoreResult<Option<crate::SyncNote>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.get_note_for_sync(&id).await })
            .await
    }

    pub async fn get_tag_for_sync(&self, id: String) -> CoreResult<Option<crate::SyncTag>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.get_tag_for_sync(&id).await })
            .await
    }

    pub async fn list_tags_for_sync(&self) -> CoreResult<Vec<crate::SyncTag>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.list_tags_for_sync().await })
            .await
    }

    pub async fn apply_remote_tag_upsert(
        &self,
        tag: crate::SyncTag,
    ) -> CoreResult<crate::TagReconcileOutcome> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.apply_remote_tag_upsert(&tag).await })
            .await
    }

    pub async fn apply_remote_tag_delete(
        &self,
        delete: crate::SyncTagDelete,
    ) -> CoreResult<crate::TagReconcileOutcome> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.apply_remote_tag_delete(&delete).await })
            .await
    }

    pub async fn resolve_canonical_tag_id(&self, id: String) -> CoreResult<String> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.resolve_canonical_tag_id(&id).await })
            .await
    }

    pub async fn migrate_legacy_managed_images(&self) -> CoreResult<crate::ImageMigrationReport> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.migrate_legacy_managed_images().await })
            .await
    }

    pub async fn bootstrap_workspace(&self) -> CoreResult<WorkspaceBootstrap> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            let history = repo.list_recent_notes(DEFAULT_RECENT_LIMIT).await?;
            let suggestions = repo.list_text_context_suggestion_data().await?;
            let editable_text_contexts = repo.list_editable_text_contexts().await?;
            let unreviewed_count = repo.count_unreviewed_notes().await?;

            Ok(WorkspaceBootstrap {
                history,
                known_text_contexts: suggestions.known_text_contexts,
                text_context_relationships: suggestions.text_context_relationships,
                editable_text_contexts,
                unreviewed_count,
            })
        })
        .await
    }

    pub async fn save_note(&self, input: SaveNoteInput) -> CoreResult<NoteDetail> {
        let repo = self.inner.repository.clone();
        let wake = Arc::clone(&self.inner.url_worker_wake);
        self.run_on_tokio(async move {
            let saved = repo.save_note(input).await?;
            wake.notify_one();
            Ok(saved)
        })
        .await
    }

    /// Reads a note WITHOUT touching `last_opened_at`. Returns `NotFound` if missing.
    pub async fn get_note(&self, note_id: String) -> CoreResult<NoteDetail> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.get_note(&note_id)
                .await?
                .ok_or_else(|| CoreError::NotFound(format!("note not found: {note_id}")))
        })
        .await
    }

    pub async fn set_note_reviewed(
        &self,
        note_id: String,
        reviewed: bool,
    ) -> CoreResult<NoteDetail> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.set_note_reviewed(&note_id, reviewed).await })
            .await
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
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.list_notes_by_review(reviewed, limit, offset).await })
            .await
    }

    /// Adds tags only (never removes tags or edits body), guarded by
    /// `expected_updated_at`.
    pub async fn assign_tags(
        &self,
        note_id: String,
        expected_updated_at: String,
        labels: Vec<String>,
        mark_reviewed: bool,
    ) -> CoreResult<NoteDetail> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.assign_tags(&note_id, &expected_updated_at, &labels, mark_reviewed)
                .await
        })
        .await
    }

    /// Lists unreviewed notes newest created first, capped at `DEFAULT_REVIEW_FILTER_LIMIT`;
    /// `total` is uncapped.
    pub async fn list_unreviewed_notes(&self) -> CoreResult<ReviewNotes> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.list_notes_by_review(Some(false), DEFAULT_REVIEW_FILTER_LIMIT, 0)
                .await
        })
        .await
    }

    pub async fn open_note(&self, note_id: String) -> CoreResult<NoteDetail> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.open_note(&note_id).await })
            .await
    }

    pub async fn delete_note(&self, note_id: String) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.delete_note(&note_id).await })
            .await
    }

    pub async fn search_notes(&self, query: String) -> CoreResult<Vec<NoteSearchResult>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.search_notes(&query, DEFAULT_SEARCH_LIMIT).await })
            .await
    }

    pub async fn find_echoes(
        &self,
        body: String,
        attached_tags: Vec<String>,
        exclude_note_id: Option<String>,
        limit: i64,
    ) -> CoreResult<Vec<ResonantEcho>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.find_echoes(&body, &attached_tags, exclude_note_id.as_deref(), limit)
                .await
        })
        .await
    }

    /// Grades a recall attempt locally against the original note's sentences
    /// and updates silent spaced memory scheduling in SQLite.
    pub async fn grade_recall_and_record(
        &self,
        note_id: String,
        attempt: String,
    ) -> CoreResult<RecallGrade> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            let note = repo
                .get_note(&note_id)
                .await?
                .ok_or_else(|| CoreError::NotFound(format!("note {note_id} not found")))?;
            let sentences = split_sentences(&note.body, 6);
            let grade = grade_recall_locally(&attempt, &sentences);

            let prev = repo.get_note_memory(&note_id).await?;
            let next = next_memory_state(
                &note_id,
                prev.as_ref(),
                f64::from(grade.overall_pct) / 100.0,
                Utc::now(),
            );
            repo.upsert_note_memory(&next).await?;
            Ok(grade)
        })
        .await
    }

    pub async fn filter_notes_by_text_contexts(
        &self,
        labels: Vec<String>,
    ) -> CoreResult<Vec<RecentNote>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.list_notes_by_text_contexts(&labels, DEFAULT_GRAPH_FILTER_LIMIT)
                .await
        })
        .await
    }

    /// Returns today's calendar date in the system's local timezone.
    pub fn today(&self) -> NaiveDate {
        today_in(&Local, Utc::now())
    }

    /// Counts notes created on each local calendar day in `[from, to]`.
    pub async fn note_counts_by_day(
        &self,
        from: NaiveDate,
        to: NaiveDate,
    ) -> CoreResult<DayCounts> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.count_notes_by_day(from, to, &Local).await })
            .await
    }

    /// Counts notes created on every day visible in the 6x7 calendar grid for
    /// `month` (including leading/trailing days from adjacent months).
    pub async fn note_counts_for_month(
        &self,
        month: YearMonth,
        week_start: Weekday,
    ) -> CoreResult<DayCounts> {
        let (from, to) = grid_range(month, week_start).ok_or_else(|| {
            CoreError::Invalid(format!(
                "calendar grid range out of bounds for {:04}-{:02}",
                month.year(),
                month.month()
            ))
        })?;
        self.note_counts_by_day(from, to).await
    }

    /// Lists notes created on local calendar day `date`, newest first.
    pub async fn filter_notes_by_day(&self, date: NaiveDate) -> CoreResult<DayNotes> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.list_notes_on_day(date, &Local, DEFAULT_DAY_FILTER_LIMIT)
                .await
        })
        .await
    }

    pub async fn list_suggestion_data(&self) -> CoreResult<TextContextSuggestionData> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.list_text_context_suggestion_data().await })
            .await
    }

    pub async fn list_editable_text_contexts(&self) -> CoreResult<Vec<EditableTextContext>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.list_editable_text_contexts().await })
            .await
    }

    pub async fn rename_text_context(
        &self,
        text_context_id: String,
        next_label: String,
    ) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.rename_text_context(&text_context_id, &next_label)
                .await
        })
        .await
    }

    pub async fn rename_or_merge_text_context(
        &self,
        text_context_id: String,
        next_label: String,
    ) -> CoreResult<bool> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            repo.rename_or_merge_text_context(&text_context_id, &next_label)
                .await
        })
        .await
    }

    pub async fn delete_text_context(&self, text_context_id: String) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.delete_text_context(&text_context_id).await })
            .await
    }

    pub async fn export_notes_markdown_to_file(
        &self,
        note_ids: Vec<String>,
        destination: PathBuf,
    ) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move {
            let markdown = repo.export_notes_markdown(&note_ids).await?;
            tokio::fs::write(&destination, markdown).await?;
            Ok(())
        })
        .await
    }

    pub async fn refresh_failed_url_titles(&self) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        let wake = Arc::clone(&self.inner.url_worker_wake);
        self.run_on_tokio(async move {
            repo.refresh_failed_url_titles().await?;
            wake.notify_one();
            Ok(())
        })
        .await
    }

    pub async fn refresh_all_url_titles(&self) -> CoreResult<()> {
        let repo = self.inner.repository.clone();
        let wake = Arc::clone(&self.inner.url_worker_wake);
        self.run_on_tokio(async move {
            repo.refresh_all_url_titles().await?;
            wake.notify_one();
            Ok(())
        })
        .await
    }

    pub async fn lookup_url_labels(&self, urls: Vec<String>) -> CoreResult<Vec<UrlLabelLookup>> {
        let repo = self.inner.repository.clone();
        self.run_on_tokio(async move { repo.lookup_url_labels(&urls).await })
            .await
    }
}

#[cfg(feature = "url-title-worker")]
async fn run_url_title_worker(
    repository: NoteRepository,
    wake: Arc<Notify>,
    mut shutdown_rx: watch::Receiver<bool>,
    event_tx: mpsc::UnboundedSender<CoreEvent>,
) {
    loop {
        if *shutdown_rx.borrow() {
            break;
        }
        match repository.process_next_url_title_job().await {
            Ok(Some(processed)) => {
                let _ = event_tx.send(CoreEvent::UrlTitleUpdated {
                    url: processed.url,
                    display_label: processed.display_label,
                    status: processed.status,
                });
                continue;
            }
            Ok(None) => {
                tokio::select! {
                    _ = shutdown_rx.changed() => break,
                    _ = wake.notified() => {}
                    _ = tokio::time::sleep(Duration::from_secs(30)) => {}
                }
            }
            Err(error) => {
                if *shutdown_rx.borrow() {
                    break;
                }
                log::error!("url title worker failed: {error}");
                tokio::select! {
                    _ = shutdown_rx.changed() => break,
                    _ = tokio::time::sleep(Duration::from_millis(1000)) => {}
                }
            }
        }
    }
}

async fn run_external_change_watcher(
    repository: NoteRepository,
    poll_interval: Duration,
    mut shutdown_rx: watch::Receiver<bool>,
    event_tx: mpsc::UnboundedSender<CoreEvent>,
) {
    let mut last_version: Option<i64> = None;

    if !*shutdown_rx.borrow() {
        match repository.data_version().await {
            Ok(version) => last_version = Some(version),
            Err(err) => {
                if !*shutdown_rx.borrow() {
                    log::warn!("external change watcher initial read failed: {err}");
                }
            }
        }
    }

    loop {
        if *shutdown_rx.borrow() {
            break;
        }
        tokio::select! {
            _ = shutdown_rx.changed() => break,
            _ = tokio::time::sleep(poll_interval) => {}
        }
        if *shutdown_rx.borrow() {
            break;
        }
        match repository.data_version().await {
            Ok(version) => {
                if let Some(prev) = last_version {
                    if version != prev {
                        last_version = Some(version);
                        if event_tx.send(CoreEvent::ExternalChange).is_err() {
                            break;
                        }
                    }
                } else {
                    last_version = Some(version);
                }
            }
            Err(err) => {
                if *shutdown_rx.borrow() {
                    break;
                }
                log::warn!("external change watcher poll failed: {err}");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use chrono::Weekday;
    use tempfile::TempDir;

    use super::*;

    #[test]
    fn core_calendar_counts_and_day_filter_round_trip() {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        let (core, _events) = Core::start_with_paths(paths).unwrap();
        let handle = core.inner.handle.clone();

        let saved = handle
            .block_on(core.save_note(SaveNoteInput {
                note_id: Some("today-note".into()),
                body: "Calendar smoke test".into(),
                capture_contexts: vec![],
                known_tags: None,
            }))
            .unwrap();

        let saved_day = crate::logic::calendar::local_date_of(&saved.created_at, &Local).unwrap();
        let month = YearMonth::of(saved_day);

        let counts = handle
            .block_on(core.note_counts_for_month(month, Weekday::Mon))
            .unwrap();
        assert_eq!(counts.get(&saved_day), Some(&1));

        let day_notes = handle
            .block_on(core.filter_notes_by_day(saved_day))
            .unwrap();
        assert_eq!(day_notes.date, saved_day);
        assert_eq!(day_notes.total, 1);
        assert_eq!(day_notes.notes.len(), 1);
        assert_eq!(day_notes.notes[0].id, saved.id);
        assert_eq!(day_notes.notes[0].created_at, saved.created_at);

        handle.block_on(core.delete_note(saved.id)).unwrap();
        let after_delete = handle
            .block_on(core.note_counts_by_day(saved_day, saved_day))
            .unwrap();
        assert!(after_delete.is_empty());

        core.shutdown();
    }

    #[cfg(not(feature = "url-title-worker"))]
    #[test]
    fn offline_capture_persists_resolved_url_label() {
        let temp = TempDir::new().unwrap();
        let (core, _events) = Core::start_with_paths(AppPaths::from_root(temp.path())).unwrap();
        let handle = core.inner.handle.clone();
        let saved = handle
            .block_on(core.save_note(SaveNoteInput {
                note_id: None,
                body: "Offline capture".into(),
                capture_contexts: vec![crate::CaptureContextInput::Url {
                    url: "https://example.com".into(),
                    display_label: Some("Captured title".into()),
                    quote: None,
                }],
                known_tags: None,
            }))
            .unwrap();
        let note = handle.block_on(core.get_note(saved.id)).unwrap();
        let context = &note.capture_contexts[0];
        assert_eq!(context.display_label.as_deref(), Some("Captured title"));
        assert_eq!(context.url_title_status.as_deref(), Some("resolved"));
        core.shutdown();
    }

    #[test]
    fn core_review_api_and_get_note_without_touching_last_opened_at() {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        let (core, _events) = Core::start_with_options(
            paths,
            CoreOptions {
                start_url_worker: false,
            },
        )
        .unwrap();
        let handle = core.inner.handle.clone();

        let saved = handle
            .block_on(core.save_note(SaveNoteInput {
                note_id: Some("rev-api".into()),
                body: "Review me".into(),
                capture_contexts: vec![],
                known_tags: None,
            }))
            .unwrap();
        assert!(!saved.is_reviewed());

        let fetched = handle.block_on(core.get_note(saved.id.clone())).unwrap();
        assert!(fetched.last_opened_at.is_none());

        let missing = handle.block_on(core.get_note("missing".into()));
        assert!(matches!(missing, Err(CoreError::NotFound(_))));

        let boot = handle.block_on(core.bootstrap_workspace()).unwrap();
        assert_eq!(boot.unreviewed_count, 1);

        let unreviewed = handle.block_on(core.list_unreviewed_notes()).unwrap();
        assert_eq!(unreviewed.total, 1);
        assert_eq!(unreviewed.notes[0].id, saved.id);
        assert!(!unreviewed.notes[0].reviewed);

        let reviewed = handle
            .block_on(core.set_note_reviewed(saved.id.clone(), true))
            .unwrap();
        assert!(reviewed.is_reviewed());

        let boot_after = handle.block_on(core.bootstrap_workspace()).unwrap();
        assert_eq!(boot_after.unreviewed_count, 0);
        let unreviewed_after = handle.block_on(core.list_unreviewed_notes()).unwrap();
        assert_eq!(unreviewed_after.total, 0);
        assert!(unreviewed_after.notes.is_empty());

        core.shutdown();
    }

    #[test]
    fn external_change_emitted_from_second_pool_but_not_from_own_writes() {
        let temp = TempDir::new().unwrap();
        let paths = AppPaths::from_root(temp.path());
        let (core, mut events) = Core::start_with_options(
            paths.clone(),
            CoreOptions {
                start_url_worker: false,
            },
        )
        .unwrap();
        let handle = core.inner.handle.clone();

        // Confirm own writes on Core's single-connection pool do not bump PRAGMA data_version.
        let v0 = handle
            .block_on(core.inner.repository.data_version())
            .unwrap();
        let saved = handle
            .block_on(core.save_note(SaveNoteInput {
                note_id: Some("own-write".into()),
                body: "Own write".into(),
                capture_contexts: vec![],
                known_tags: None,
            }))
            .unwrap();
        let v1 = handle
            .block_on(core.inner.repository.data_version())
            .unwrap();
        assert_eq!(
            v0, v1,
            "own writes on the same connection must not change data_version"
        );

        // Start a fast-polling watcher to verify no initial emission and no emission on own writes.
        let (fast_tx, mut fast_rx) = mpsc::unbounded_channel();
        let (stop_tx, stop_rx) = watch::channel(false);
        let watcher_repo = core.inner.repository.clone();
        let watcher_task = handle.spawn(async move {
            run_external_change_watcher(watcher_repo, Duration::from_millis(30), stop_rx, fast_tx)
                .await;
        });

        handle.block_on(async {
            tokio::time::sleep(Duration::from_millis(80)).await;
            assert!(
                fast_rx.try_recv().is_err(),
                "watcher must not emit on first reading"
            );

            // Own write via Core must not trigger ExternalChange.
            core.set_note_reviewed(saved.id.clone(), true)
                .await
                .unwrap();
            tokio::time::sleep(Duration::from_millis(80)).await;
            assert!(
                fast_rx.try_recv().is_err(),
                "watcher must not emit after own writes"
            );

            // External write via a second SQLite pool must bump data_version and emit ExternalChange.
            let second_pool = connect(&paths).await.unwrap();
            let second_repo = NoteRepository::new(second_pool, paths.clone());
            second_repo
                .assign_tags(&saved.id, &saved.updated_at, &["external".into()], true)
                .await
                .unwrap();
            second_repo.pool().close().await;

            let event = tokio::time::timeout(Duration::from_secs(2), fast_rx.recv())
                .await
                .expect("timed out waiting for ExternalChange")
                .expect("event channel closed");
            assert_eq!(event, CoreEvent::ExternalChange);

            let v2 = core.inner.repository.data_version().await.unwrap();
            assert_ne!(v1, v2, "external commit must change data_version");

            stop_tx.send_replace(true);
            watcher_task.await.unwrap();
        });

        // Also verify real ensure_url_worker_started wires up the watcher and shuts down cleanly.
        core.ensure_url_worker_started();
        handle.block_on(async {
            tokio::time::sleep(Duration::from_millis(50)).await;
            assert!(events.try_recv().is_err());
        });
        core.shutdown();
    }
}
