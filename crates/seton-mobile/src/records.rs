#[derive(Debug, uniffi::Record)]
pub struct CaptureContext {
    pub id: String,
    pub note_id: String,
    pub kind: CaptureContextKind,
    pub text_context_id: Option<String>,
    pub text_value: Option<String>,
    pub url_value: Option<String>,
    pub display_label: Option<String>,
    pub quote: Option<String>,
    pub source_uri: Option<String>,
    pub media_artist: Option<String>,
    pub media_position_ms: Option<i64>,
    pub url_title_status: Option<String>,
    pub url_title_error: Option<String>,
    pub url_title_fetched_at: Option<String>,
    pub source_path: Option<String>,
    pub managed_path: Option<String>,
    /// Lowercase SHA-256 of managed bytes, absent for unavailable images.
    pub content_hash: Option<String>,
    pub created_at: String,
    pub updated_at: String,
}
impl From<seton_core::CaptureContext> for CaptureContext {
    fn from(value: seton_core::CaptureContext) -> Self {
        Self {
            id: value.id,
            note_id: value.note_id,
            kind: value.kind.into(),
            text_context_id: value.text_context_id,
            text_value: value.text_value,
            url_value: value.url_value,
            display_label: value.display_label,
            quote: value.quote,
            source_uri: value.source_uri,
            media_artist: value.media_artist,
            media_position_ms: value.media_position_ms,
            url_title_status: value.url_title_status,
            url_title_error: value.url_title_error,
            url_title_fetched_at: value.url_title_fetched_at,
            source_path: value.source_path,
            content_hash: value
                .image_sha256
                .or_else(|| value.managed_path.as_deref().and_then(image_hash)),
            managed_path: value.managed_path,
            created_at: value.created_at,
            updated_at: value.updated_at,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct NoteDetail {
    pub id: String,
    pub body: String,
    pub content_hash: String,
    pub reviewed_at: Option<String>,
    pub last_opened_at: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub capture_contexts: Vec<CaptureContext>,
}
impl From<seton_core::NoteDetail> for NoteDetail {
    fn from(value: seton_core::NoteDetail) -> Self {
        Self {
            id: value.id,
            body: value.body,
            content_hash: value.content_hash,
            reviewed_at: value.reviewed_at,
            last_opened_at: value.last_opened_at,
            created_at: value.created_at,
            updated_at: value.updated_at,
            capture_contexts: value.capture_contexts.into_iter().map(Into::into).collect(),
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct RecentNote {
    pub id: String,
    pub preview: String,
    pub last_opened_at: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub text_context_labels: Vec<String>,
    pub reviewed: bool,
}
impl From<seton_core::RecentNote> for RecentNote {
    fn from(value: seton_core::RecentNote) -> Self {
        Self {
            id: value.id,
            preview: value.preview,
            last_opened_at: value.last_opened_at,
            created_at: value.created_at,
            updated_at: value.updated_at,
            text_context_labels: value.text_context_labels,
            reviewed: value.reviewed,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct KnownTextContext {
    pub label: String,
    pub normalized_label: String,
    pub use_count: i64,
}
impl From<seton_core::KnownTextContext> for KnownTextContext {
    fn from(value: seton_core::KnownTextContext) -> Self {
        Self {
            label: value.label,
            normalized_label: value.normalized_label,
            use_count: value.use_count,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct EditableTextContext {
    pub id: String,
    pub label: String,
    pub normalized_label: String,
    pub use_count: i64,
}
impl From<seton_core::EditableTextContext> for EditableTextContext {
    fn from(value: seton_core::EditableTextContext) -> Self {
        Self {
            id: value.id,
            label: value.label,
            normalized_label: value.normalized_label,
            use_count: value.use_count,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct TextContextRelationship {
    pub left: String,
    pub right: String,
    pub use_count: i64,
}
impl From<seton_core::TextContextRelationship> for TextContextRelationship {
    fn from(value: seton_core::TextContextRelationship) -> Self {
        Self {
            left: value.left,
            right: value.right,
            use_count: value.use_count,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct WorkspaceBootstrap {
    pub history: Vec<RecentNote>,
    pub known_text_contexts: Vec<KnownTextContext>,
    pub text_context_relationships: Vec<TextContextRelationship>,
    pub editable_text_contexts: Vec<EditableTextContext>,
    pub unreviewed_count: u32,
}
impl From<seton_core::WorkspaceBootstrap> for WorkspaceBootstrap {
    fn from(value: seton_core::WorkspaceBootstrap) -> Self {
        Self {
            history: value.history.into_iter().map(Into::into).collect(),
            known_text_contexts: value
                .known_text_contexts
                .into_iter()
                .map(Into::into)
                .collect(),
            text_context_relationships: value
                .text_context_relationships
                .into_iter()
                .map(Into::into)
                .collect(),
            editable_text_contexts: value
                .editable_text_contexts
                .into_iter()
                .map(Into::into)
                .collect(),
            unreviewed_count: value.unreviewed_count,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct NoteSearchResult {
    pub id: String,
    pub preview: HighlightedText,
    pub last_opened_at: Option<String>,
    pub updated_at: String,
    pub matched_tags: Vec<HighlightedText>,
    pub text_context_labels: Vec<String>,
    pub reviewed: bool,
}
impl From<seton_core::NoteSearchResult> for NoteSearchResult {
    fn from(value: seton_core::NoteSearchResult) -> Self {
        Self {
            id: value.id,
            preview: value.preview.into(),
            last_opened_at: value.last_opened_at,
            updated_at: value.updated_at,
            matched_tags: value
                .matched_tags
                .into_iter()
                .map(|tag| tag.text.into())
                .collect(),
            text_context_labels: value.text_context_labels,
            reviewed: value.reviewed,
        }
    }
}

#[derive(Debug, uniffi::Record)]
pub struct SyncNote {
    pub id: String,
    pub body: String,
    pub content_hash: String,
    pub reviewed_at: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub deleted_at: Option<String>,
}
impl From<seton_core::SyncNote> for SyncNote {
    fn from(value: seton_core::SyncNote) -> Self {
        Self {
            id: value.id,
            body: value.body,
            content_hash: value.content_hash,
            reviewed_at: value.reviewed_at,
            created_at: value.created_at,
            updated_at: value.updated_at,
            deleted_at: value.deleted_at,
        }
    }
}

#[derive(Debug, uniffi::Enum)]
pub enum CaptureContextKind {
    Text,
    Url,
    Source,
    Image,
}

impl From<seton_core::CaptureContextKind> for CaptureContextKind {
    fn from(kind: seton_core::CaptureContextKind) -> Self {
        use seton_core::CaptureContextKind as Kind;
        match kind {
            Kind::Text => Self::Text,
            Kind::Url => Self::Url,
            Kind::Source => Self::Source,
            Kind::Image => Self::Image,
        }
    }
}

#[derive(uniffi::Record)]
pub struct SaveNoteInput {
    pub note_id: Option<String>,
    pub body: String,
    pub capture_contexts: Vec<CaptureContextInput>,
    pub known_tags: Option<Vec<String>>,
}

#[derive(uniffi::Enum)]
pub enum CaptureContextInput {
    Text {
        text: String,
    },
    Url {
        url: String,
        display_label: Option<String>,
        quote: Option<String>,
    },
    Source {
        quote: Option<String>,
        label: Option<String>,
        uri: Option<String>,
        media_artist: Option<String>,
        media_position_ms: Option<i64>,
    },
    ImageFile {
        source_path: String,
    },
    ImageManaged {
        managed_path: String,
    },
    ImagePasted {
        bytes: Vec<u8>,
        mime_type: String,
        file_name: Option<String>,
    },
}

impl From<CaptureContextInput> for seton_core::CaptureContextInput {
    fn from(input: CaptureContextInput) -> Self {
        use CaptureContextInput::*;
        match input {
            Text { text } => Self::Text { text },
            Url {
                url,
                display_label,
                quote,
            } => Self::Url {
                url,
                display_label,
                quote,
            },
            Source {
                quote,
                label,
                uri,
                media_artist,
                media_position_ms,
            } => Self::Source(seton_core::SourceCapture {
                quote,
                label,
                uri,
                media_artist,
                media_position_ms,
            }),
            ImageFile { source_path } => Self::ImageFile { source_path },
            ImageManaged { managed_path } => Self::ImageManaged { managed_path },
            ImagePasted {
                bytes,
                mime_type,
                file_name,
            } => Self::ImagePasted {
                bytes: bytes.into(),
                mime_type,
                file_name,
            },
        }
    }
}

#[derive(Debug, PartialEq, uniffi::Record)]
pub struct Utf16Range {
    pub start: i32,
    pub end_exclusive: i32,
}

#[derive(Debug, uniffi::Record)]
pub struct HighlightedText {
    pub text: String,
    pub highlights: Vec<Utf16Range>,
}

impl From<seton_core::HighlightedText> for HighlightedText {
    fn from(value: seton_core::HighlightedText) -> Self {
        let text = value.text;
        let highlights = value
            .highlights
            .into_iter()
            .filter_map(|range| {
                let start = text.get(..range.start)?.encode_utf16().count();
                let length = text.get(range)?.encode_utf16().count();
                Some(Utf16Range {
                    start: start.try_into().ok()?,
                    end_exclusive: (start + length).try_into().ok()?,
                })
            })
            .collect();
        Self { text, highlights }
    }
}

fn image_hash(path: &str) -> Option<String> {
    use sha2::{Digest, Sha256};
    let mut file = std::fs::File::open(path).ok()?;
    let mut hash = Sha256::new();
    std::io::copy(&mut file, &mut hash).ok()?;
    Some(format!("{:x}", hash.finalize()))
}

#[derive(Debug, uniffi::Record)]
pub struct TagSuggestion {
    pub label: String,
    pub score: i64,
    pub use_count: i64,
    pub related_score: i64,
}

#[derive(Debug, uniffi::Record)]
pub struct DayCount {
    pub date: String,
    pub count: u32,
}

#[derive(Debug, uniffi::Record)]
pub struct DayNotes {
    pub date: String,
    pub notes: Vec<RecentNote>,
    pub total: u32,
}

#[derive(Debug, uniffi::Record)]
pub struct ReviewNotes {
    pub notes: Vec<RecentNote>,
    pub total: u32,
}

impl From<seton_core::ReviewNotes> for ReviewNotes {
    fn from(page: seton_core::ReviewNotes) -> Self {
        Self {
            notes: page.notes.into_iter().map(Into::into).collect(),
            total: page.total,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SyncBackend {
    Relay,
    WebDav,
}

impl From<seton_core::Backend> for SyncBackend {
    fn from(backend: seton_core::Backend) -> Self {
        match backend {
            seton_core::Backend::Relay => Self::Relay,
            seton_core::Backend::WebDav => Self::WebDav,
        }
    }
}

#[derive(Clone, PartialEq, Eq, uniffi::Record)]
pub struct ParsedPairingPayload {
    pub backend: SyncBackend,
    pub server_url: String,
    pub mailbox_id: String,
    pub secret_b64u: String,
    pub key_epoch: u32,
    pub spki_pin_b64u: Option<String>,
}

#[derive(Clone, PartialEq, Eq, uniffi::Enum)]
pub enum WebDavAuth {
    None,
    Basic { username: String, password: String },
    Bearer { token: String },
}

#[derive(Clone, uniffi::Record)]
pub struct SyncConfiguration {
    pub backend: SyncBackend,
    pub server_url: String,
    pub mailbox_id: String,
    pub secret_b64u: String,
    pub key_epoch: u32,
    pub webdav_auth: WebDavAuth,
    pub custom_root_ca_pem: Option<String>,
    pub spki_pin_b64u: Option<String>,
    pub allow_insecure_loopback_http: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SyncTickResult {
    pub pushed: u64,
    pub pulled: u64,
    pub conflicts: u64,
    pub trimmed: u64,
    pub last_synced_at: String,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SyncStatusInfo {
    pub state: crate::SyncStatus,
    pub paired: bool,
    pub enabled: bool,
    pub device_id: String,
    pub mailbox_id: Option<String>,
    pub backend: Option<SyncBackend>,
    pub server_url: Option<String>,
    pub pending_outbox_count: u64,
    pub unresolved_conflict_count: u64,
    pub last_synced_at: Option<String>,
    pub last_error: Option<String>,
}
