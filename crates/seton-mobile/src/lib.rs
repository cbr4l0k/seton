//! Call start and shutdown on an IO dispatcher. Note operations are suspend functions.
mod records;
pub use records::*;

use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use seton_core::{
    AppPaths, Core, CoreError, PairingPayload, SyncError,
    sync_crypto::{MailboxKeys, RootSecret},
    sync_transport::{
        RelayConfig, RelayTransport, TlsTrustConfig, TransportError, WebDavConfig,
        WebDavCredentials, WebDavTransport,
    },
};
use std::{
    num::NonZeroU32,
    path::Path,
    sync::{Arc, Mutex},
};
use zeroize::Zeroizing;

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
    #[error("Transient sync error: {message}")]
    SyncTransient { message: String },
    #[error("Sync authentication failed: {message}")]
    SyncUnauthorized { message: String },
    #[error("Sync error: {message}")]
    SyncPermanent { message: String },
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

impl From<SyncError> for MobileError {
    fn from(error: SyncError) -> Self {
        match &error {
            SyncError::Transport(t) if t.is_retryable() => Self::SyncTransient {
                message: error.to_string(),
            },
            SyncError::Transport(TransportError::Unauthorized(_)) => Self::SyncUnauthorized {
                message: error.to_string(),
            },
            SyncError::Transport(TransportError::InvalidArgument(_)) => Self::Invalid {
                message: error.to_string(),
            },
            _ => Self::SyncPermanent {
                message: error.to_string(),
            },
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum SyncStatus {
    Stopped,
    Unpaired,
    Running,
}

#[derive(Clone)]
enum ConfiguredTransport {
    Relay(Arc<RelayTransport>),
    WebDav(Arc<WebDavTransport>),
}

#[derive(Clone)]
struct ConfiguredSync {
    backend: SyncBackend,
    server_url: String,
    mailbox_id: String,
    keys: Arc<MailboxKeys>,
    transport: ConfiguredTransport,
}

struct Workspace {
    core: Core,
    sync: SyncStatus,
    configured_sync: Option<ConfiguredSync>,
    last_synced_at: Option<String>,
    last_error: Option<String>,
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
                configured_sync: None,
                last_synced_at: None,
                last_error: None,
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

    /// Enables running state when paired; stays unpaired when not configured.
    pub fn start_sync(&self) -> Result<SyncStatus> {
        self.with_workspace(|w| {
            w.sync = if w.configured_sync.is_some() {
                SyncStatus::Running
            } else {
                SyncStatus::Unpaired
            };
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

    /// Validates and installs sync configuration in memory and enables outbox capture.
    /// Does not perform any network I/O.
    pub async fn configure_sync(&self, config: SyncConfiguration) -> Result<SyncStatusInfo> {
        let configured = build_configured_sync(config)?;
        let core = self.core()?;
        core.set_sync_enabled(true).await?;
        self.with_workspace(|w| {
            w.configured_sync = Some(configured);
            w.sync = SyncStatus::Running;
            w.last_error = None;
        })?;
        self.get_sync_status().await
    }

    /// Runs one explicit sync cycle against the configured Relay or WebDAV transport.
    pub async fn sync_now(&self) -> Result<SyncTickResult> {
        let (core, configured) = self.with_workspace(|w| {
            (w.core.clone(), w.configured_sync.clone())
        })?;
        let Some(configured) = configured else {
            return Err(MobileError::Invalid {
                message: "Sync is not configured".into(),
            });
        };

        let result = match configured.transport {
            ConfiguredTransport::Relay(transport) => {
                core.sync(Arc::clone(&configured.keys), transport).await
            }
            ConfiguredTransport::WebDav(transport) => {
                core.sync(Arc::clone(&configured.keys), transport).await
            }
        };

        match result {
            Ok(summary) => {
                let tick = SyncTickResult {
                    pushed: summary.pushed as u64,
                    pulled: summary.pulled as u64,
                    conflicts: summary.conflicts as u64,
                    trimmed: summary.trimmed as u64,
                    last_synced_at: summary.last_sync,
                };
                let _ = self.with_workspace(|w| {
                    if w.configured_sync.is_some() {
                        w.last_synced_at = Some(tick.last_synced_at.clone());
                        w.last_error = None;
                    }
                });
                Ok(tick)
            }
            Err(err) => {
                let mobile_err: MobileError = err.into();
                let _ = self.with_workspace(|w| {
                    if w.configured_sync.is_some() {
                        w.last_error = Some(mobile_err.to_string());
                    }
                });
                Err(mobile_err)
            }
        }
    }

    /// Queries local sync status without touching the network.
    pub async fn get_sync_status(&self) -> Result<SyncStatusInfo> {
        let (core, state, configured, last_synced_at, last_error) = self.with_workspace(|w| {
            (
                w.core.clone(),
                w.sync,
                w.configured_sync
                    .as_ref()
                    .map(|c| (c.backend, c.server_url.clone(), c.mailbox_id.clone())),
                w.last_synced_at.clone(),
                w.last_error.clone(),
            )
        })?;
        let local = core.sync_local_status().await?;
        let paired = configured.is_some();
        let (backend, server_url, configured_mailbox_id) = match configured {
            Some((b, u, m)) => (Some(b), Some(u), Some(m)),
            None => (None, None, None),
        };
        Ok(SyncStatusInfo {
            state,
            paired,
            enabled: local.enabled,
            device_id: local.device_id,
            mailbox_id: local.mailbox_id.or(configured_mailbox_id),
            backend,
            server_url,
            pending_outbox_count: local.pending_outbox_count,
            unresolved_conflict_count: local.unresolved_conflict_count,
            last_synced_at,
            last_error,
        })
    }

    /// Disables sync, clears in-memory credentials/transport, and resets local sync metadata.
    pub async fn unpair_sync(&self) -> Result<()> {
        let core = self.with_workspace(|w| {
            w.configured_sync = None;
            w.sync = SyncStatus::Unpaired;
            w.last_synced_at = None;
            w.last_error = None;
            w.core.clone()
        })?;
        core.unpair_sync().await?;
        Ok(())
    }
}

/// Parses and validates a `seton-sync://v1?...` pairing URI without touching storage or network.
#[uniffi::export]
pub fn parse_pairing_payload(raw: String) -> Result<ParsedPairingPayload> {
    let trimmed = raw.trim();
    let payload = PairingPayload::decode(trimmed).map_err(|_| MobileError::Invalid {
        message: "Invalid pairing payload".into(),
    })?;
    Ok(ParsedPairingPayload {
        backend: payload.backend.into(),
        server_url: payload.url.to_string(),
        mailbox_id: hex::encode(payload.mailbox_id),
        secret_b64u: URL_SAFE_NO_PAD.encode(payload.secret.as_bytes()),
        key_epoch: payload.epoch.get(),
        spki_pin_b64u: payload.fingerprint.map(|fp| URL_SAFE_NO_PAD.encode(fp)),
    })
}

fn build_configured_sync(config: SyncConfiguration) -> Result<ConfiguredSync> {
    let mailbox_id = config.mailbox_id.trim().to_string();
    let mut mailbox_bytes = [0u8; 16];
    if mailbox_id.len() != 32
        || hex::decode_to_slice(&mailbox_id, &mut mailbox_bytes).is_err()
        || hex::encode(mailbox_bytes) != mailbox_id
    {
        return Err(MobileError::Invalid {
            message: "mailbox_id must be 32 lowercase hex characters".into(),
        });
    }

    let secret_str = Zeroizing::new(config.secret_b64u.trim().to_string());
    let mut secret_bytes = Zeroizing::new([0u8; 32]);
    if secret_str.len() != 43
        || URL_SAFE_NO_PAD
            .decode_slice(secret_str.as_str(), &mut *secret_bytes)
            .map_err(|_| MobileError::Invalid {
                message: "secret_b64u must be a 43-character base64url key".into(),
            })?
            != 32
    {
        return Err(MobileError::Invalid {
            message: "secret_b64u must decode to 32 bytes".into(),
        });
    }

    let epoch = NonZeroU32::new(config.key_epoch).ok_or_else(|| MobileError::Invalid {
        message: "key_epoch must be >= 1".into(),
    })?;

    let root_secret = RootSecret::from_bytes(*secret_bytes);
    let keys = Arc::new(root_secret.derive(mailbox_bytes, epoch));

    let tls = TlsTrustConfig {
        custom_root_ca_pem: config
            .custom_root_ca_pem
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.as_bytes().to_vec()),
        spki_sha256_pin_b64u: config
            .spki_pin_b64u
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string),
    };

    let server_url = config.server_url.trim().to_string();
    let transport = match config.backend {
        SyncBackend::Relay => {
            let mut relay_cfg = RelayConfig::new(&server_url, &mailbox_id, *keys.access_key());
            relay_cfg.tls = tls;
            relay_cfg.allow_insecure_loopback_http = config.allow_insecure_loopback_http;
            let t = RelayTransport::new(relay_cfg).map_err(|e| MobileError::Invalid {
                message: e.to_string(),
            })?;
            ConfiguredTransport::Relay(Arc::new(t))
        }
        SyncBackend::WebDav => {
            let creds = match config.webdav_auth {
                WebDavAuth::None => WebDavCredentials::None,
                WebDavAuth::Basic { username, password } => {
                    WebDavCredentials::Basic { username, password }
                }
                WebDavAuth::Bearer { token } => WebDavCredentials::Bearer { token },
            };
            let mut dav_cfg = WebDavConfig::new(&server_url, &mailbox_id, creds);
            dav_cfg.tls = tls;
            dav_cfg.allow_insecure_loopback_http = config.allow_insecure_loopback_http;
            let t = WebDavTransport::new(dav_cfg).map_err(|e| MobileError::Invalid {
                message: e.to_string(),
            })?;
            ConfiguredTransport::WebDav(Arc::new(t))
        }
    };

    Ok(ConfiguredSync {
        backend: config.backend,
        server_url,
        mailbox_id,
        keys,
        transport,
    })
}
