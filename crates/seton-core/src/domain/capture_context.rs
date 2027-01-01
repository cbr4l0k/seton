use std::sync::Arc;

/// A passage, document or media item. Local identifiers are opaque, never fetched.
#[derive(Clone, Debug, Default, PartialEq, Eq, PartialOrd, Ord, serde::Serialize)]
pub struct SourceCapture {
    pub quote: Option<String>,
    /// Book, document or media title.
    pub label: Option<String>,
    pub uri: Option<String>,
    /// Artist or channel.
    pub media_artist: Option<String>,
    pub media_position_ms: Option<i64>,
}

impl SourceCapture {
    pub(crate) fn key(&self) -> String {
        serde_json::to_string(self).expect("source contains only strings and integers")
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CaptureContextInput {
    Source(SourceCapture),
    Text {
        text: String,
    },
    Url {
        url: String,
        /// Optional pre-captured title/metadata (e.g. from the active browser
        /// tab, MPRIS video/podcast timestamp, Zotero item, or PDF filename).
        /// When present, persisted immediately as `resolved` without waiting
        /// for a background HTTP title fetch.
        display_label: Option<String>,
        /// Highlighted passage the URL points at, when captured from a
        /// browser selection or Zotero annotation.
        quote: Option<String>,
    },
    ImageFile {
        source_path: String,
    },
    ImageManaged {
        managed_path: String,
    },
    ImagePasted {
        bytes: Arc<[u8]>,
        mime_type: String,
        file_name: Option<String>,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CaptureContextKind {
    Source,
    Text,
    Url,
    Image,
}

#[derive(Clone, Debug, PartialEq, Eq)]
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
    /// Lowercase hex SHA-256 of the raw plaintext image bytes (`plaintext_sha256`
    /// in docs/sync-mailbox-spec.md §2).
    pub image_sha256: Option<String>,
    pub created_at: String,
    pub updated_at: String,
}

impl CaptureContext {
    pub fn source(&self) -> Option<SourceCapture> {
        (self.kind == CaptureContextKind::Source).then(|| SourceCapture {
            quote: self.quote.clone(),
            label: self.display_label.clone(),
            uri: self.source_uri.clone(),
            media_artist: self.media_artist.clone(),
            media_position_ms: self.media_position_ms,
        })
    }

    pub fn is_image(&self) -> bool {
        matches!(self.kind, CaptureContextKind::Image)
    }

    pub fn managed_path(&self) -> Option<&str> {
        self.managed_path.as_deref()
    }

    pub fn image_sha256(&self) -> Option<&str> {
        self.image_sha256.as_deref()
    }
}
