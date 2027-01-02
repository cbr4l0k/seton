pub mod active_context;
pub mod capture_state;
pub mod db;
pub mod domain;
pub mod error;
pub mod ipc;
pub mod live_source;
pub mod logic;
pub mod mcp;
pub mod paths;
pub mod service;
pub mod sync_crypto;
pub mod sync_transport;
pub mod url_titles;

pub use active_context::{ActiveContext, ActiveContextKind, detect_active_context};
pub use capture_state::{CaptureState, PendingLink};
pub use db::repository::{
    ImageMigrationReport, NoteRepository, ProcessedUrlTitleJob, SaveNoteInput, SyncNote, SyncTag,
    SyncTagDelete, TagReconcileOutcome, sha256_file_hex, sha256_hex,
};
pub use domain::capture_context::{CaptureContext, CaptureContextInput, CaptureContextKind, SourceCapture};
pub use domain::note::{
    DayCounts, DayNotes, EditableTextContext, HighlightedText, KnownTextContext, MatchedTag,
    NoteDetail, NoteSearchResult, RecentNote, ReviewNotes, TextContextRelationship,
    TextContextSuggestionData, UrlLabelLookup, WorkspaceBootstrap,
};
pub use error::{CoreError, CoreResult};
pub use ipc::{
    Acquired, CapturePrefill, IPC_PROTOCOL_VERSION, IncomingIpcRequest, InstanceClient, IpcCommand,
    IpcRequest, IpcResponse, PrimaryGuard, PrimaryInstance, SendOutcome,
    acquire as acquire_instance,
};
pub use logic::calendar::{
    DayStep, Density, GridDay, MonthGrid, YearMonth, build_month_grid, density, format_day,
    format_month_title, grid_range, local_date_of, shift_month, step_day, today_in, weekday_labels,
};
pub use logic::memory::{
    MemoryState, RecallGrade, ScoredSentence, grade_recall_locally, is_note_due_for_recall,
    next_memory_state, split_sentences,
};
pub use logic::rail::{
    RAIL_SLOT_COUNT, RailSource, move_index, resolve_slot, slot_index, slot_label,
};
pub use logic::resonance::{
    GhostReason, GhostTag, MAX_GHOST_TAGS, ResonantEcho, extract_echo_keywords,
    extract_inline_tags, infer_ghost_tags,
};
pub use paths::{APP_IDENTIFIER, AppPaths, DATA_DIR_ENV_VAR};
pub use service::{
    Core, CoreEvent, CoreOptions, DEFAULT_DAY_FILTER_LIMIT, DEFAULT_GRAPH_FILTER_LIMIT,
    DEFAULT_RECENT_LIMIT, DEFAULT_REVIEW_FILTER_LIMIT, DEFAULT_SEARCH_LIMIT,
};

pub mod pairing;
pub use db::snapshot::client::{SyncClient, SyncSummary};
pub use db::snapshot::SnapshotError as SyncError;
pub use db::sync::SyncLocalStatus;
pub use pairing::{Backend, PairingPayload};
