//! Lightweight self-hosted blind-storage HTTP relay server for Seton encrypted sync.
//!
//! Implements the Seton Relay mailbox API defined in `docs/sync-mailbox-spec.md`:
//! - `/healthz`
//! - `/v1/mailboxes/{mailbox_id}/format.json`
//! - `/v1/mailboxes/{mailbox_id}/state/manifest.enc`
//! - `/v1/mailboxes/{mailbox_id}/logs`
//! - `/v1/mailboxes/{mailbox_id}/logs/{device_id}`
//! - `/v1/mailboxes/{mailbox_id}/logs/{device_id}/{filename}`
//! - `/v1/mailboxes/{mailbox_id}/acks`
//! - `/v1/mailboxes/{mailbox_id}/acks/{filename}`
//! - `/v1/mailboxes/{mailbox_id}/snapshots`
//! - `/v1/mailboxes/{mailbox_id}/snapshots/{filename}`
//! - `/v1/mailboxes/{mailbox_id}/blobs/{filename}`
//! - `/v1/mailboxes/{mailbox_id}/rotate-access-key`

pub mod rate_limit;
pub mod storage;

use std::collections::HashMap;
use std::convert::Infallible;
use std::future::Future;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::Arc;

use axum::Router;
use axum::body::Bytes;
use axum::extract::{ConnectInfo, DefaultBodyLimit, FromRequestParts, Path as AxumPath, Query, State};
use axum::http::header::{
    AUTHORIZATION, CONTENT_LENGTH, CONTENT_TYPE, ETAG, IF_MATCH, IF_NONE_MATCH, RETRY_AFTER,
    WWW_AUTHENTICATE,
};
use axum::http::request::Parts;
use axum::http::{HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, head, post};
use serde::{Deserialize, Serialize};
use tokio::net::TcpListener;

use crate::rate_limit::{RateLimitConfig, RateLimiter};
use crate::storage::{
    MailboxStore, PutOutcome, StorageError, decode_hex_32, parse_log_item_filename,
    validate_blob_id, validate_device_id, validate_mailbox_id, validate_snapshot_id,
};

/// Default per-item maximum size (16 MiB).
pub const DEFAULT_MAX_ITEM_BYTES: usize = 16 * 1024 * 1024;
/// Default per-mailbox total storage quota (512 MiB).
pub const DEFAULT_MAX_MAILBOX_BYTES: u64 = 512 * 1024 * 1024;

/// Runtime configuration for `seton-relay`.
#[derive(Debug, Clone)]
pub struct RelayServerConfig {
    /// Directory where encrypted mailbox objects are stored.
    pub data_dir: PathBuf,
    /// Maximum size in bytes of any single uploaded object.
    pub max_item_bytes: usize,
    /// Maximum total bytes stored per mailbox.
    pub max_mailbox_bytes: u64,
    /// Per-IP rate limit.
    pub per_ip_rate_limit: RateLimitConfig,
    /// Per-mailbox rate limit.
    pub per_mailbox_rate_limit: RateLimitConfig,
    /// Allow trust-on-first-use registration of unregistered mailboxes on first authenticated `PUT`.
    pub allow_registration: bool,
    /// Pre-registered mailboxes mapping `mailbox_id` -> `SHA-256(access_key)`.
    pub static_mailboxes: HashMap<String, [u8; 32]>,
    /// Trust `X-Forwarded-For` / `X-Real-IP` headers from a local TLS reverse proxy.
    pub trust_proxy_headers: bool,
}

impl RelayServerConfig {
    pub fn new(data_dir: impl Into<PathBuf>) -> Self {
        Self {
            data_dir: data_dir.into(),
            max_item_bytes: DEFAULT_MAX_ITEM_BYTES,
            max_mailbox_bytes: DEFAULT_MAX_MAILBOX_BYTES,
            per_ip_rate_limit: RateLimitConfig::default(),
            per_mailbox_rate_limit: RateLimitConfig::default(),
            allow_registration: true,
            static_mailboxes: HashMap::new(),
            trust_proxy_headers: false,
        }
    }
}

/// Shared application state for the relay router.
pub struct RelayState {
    pub store: MailboxStore,
    pub rate_limiter: RateLimiter,
    pub max_item_bytes: usize,
    pub trust_proxy_headers: bool,
}

impl RelayState {
    pub fn new(config: RelayServerConfig) -> Result<Arc<Self>, StorageError> {
        let store = MailboxStore::new(
            config.data_dir,
            config.max_item_bytes,
            config.max_mailbox_bytes,
            config.allow_registration,
            config.static_mailboxes,
        )?;
        let rate_limiter =
            RateLimiter::new(config.per_ip_rate_limit, config.per_mailbox_rate_limit);
        Ok(Arc::new(Self {
            store,
            rate_limiter,
            max_item_bytes: config.max_item_bytes,
            trust_proxy_headers: config.trust_proxy_headers,
        }))
    }
}

/// Build the Axum [`Router`] for `seton-relay`.
pub fn build_router(state: Arc<RelayState>) -> Router {
    let body_limit = state.max_item_bytes;
    Router::new()
        .route("/healthz", get(healthz))
        .route(
            "/v1/mailboxes/{mailbox_id}/format.json",
            get(get_format).put(put_format),
        )
        .route(
            "/v1/mailboxes/{mailbox_id}/state/manifest.enc",
            get(get_manifest).put(put_manifest),
        )
        .route("/v1/mailboxes/{mailbox_id}/logs", get(list_devices))
        .route(
            "/v1/mailboxes/{mailbox_id}/logs/{device_id}",
            get(list_log_items),
        )
        .route(
            "/v1/mailboxes/{mailbox_id}/logs/{device_id}/{filename}",
            get(get_log_item).put(put_log_item).delete(delete_log_item),
        )
        .route("/v1/mailboxes/{mailbox_id}/acks", get(list_acks))
        .route(
            "/v1/mailboxes/{mailbox_id}/acks/{filename}",
            get(get_ack).put(put_ack).delete(delete_ack),
        )
        .route("/v1/mailboxes/{mailbox_id}/snapshots", get(list_snapshots))
        .route(
            "/v1/mailboxes/{mailbox_id}/snapshots/{filename}",
            get(get_snapshot).put(put_snapshot).delete(delete_snapshot),
        )
        .route(
            "/v1/mailboxes/{mailbox_id}/blobs/{filename}",
            head(head_blob)
                .get(get_blob)
                .put(put_blob)
                .delete(delete_blob),
        )
        .route(
            "/v1/mailboxes/{mailbox_id}/rotate-access-key",
            post(rotate_access_key),
        )
        .layer(DefaultBodyLimit::max(body_limit))
        .with_state(state)
}

/// Serve `seton-relay` on `listener` until `shutdown` resolves.
pub async fn serve<F>(
    listener: TcpListener,
    state: Arc<RelayState>,
    shutdown: F,
) -> std::io::Result<()>
where
    F: Future<Output = ()> + Send + 'static,
{
    let app = build_router(state);
    axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown)
    .await
}

/// Parse a `<mailbox_id>:<access_key_sha256_hex>` entry.
pub fn parse_mailbox_auth_entry(entry: &str) -> Result<(String, [u8; 32]), String> {
    let (mailbox_id, hash_hex) = entry
        .trim()
        .split_once(':')
        .ok_or_else(|| format!("expected <mailbox_id>:<sha256_hex>, got: {entry}"))?;
    validate_mailbox_id(mailbox_id).map_err(|e| e.to_string())?;
    let hash = decode_hex_32(hash_hex.trim())
        .ok_or_else(|| format!("access key hash must be 64 lowercase hex chars for {mailbox_id}"))?;
    Ok((mailbox_id.to_string(), hash))
}

/// Load `<mailbox_id>:<access_key_sha256_hex>` entries from an auth file (one per line).
pub fn load_auth_file(path: &Path) -> Result<HashMap<String, [u8; 32]>, String> {
    let content = std::fs::read_to_string(path)
        .map_err(|err| format!("failed to read auth file {}: {err}", path.display()))?;
    let mut map = HashMap::new();
    for (idx, line) in content.lines().enumerate() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let (mailbox_id, hash) = parse_mailbox_auth_entry(trimmed)
            .map_err(|err| format!("{}:{}: {err}", path.display(), idx + 1))?;
        map.insert(mailbox_id, hash);
    }
    Ok(map)
}

// ---------------------------------------------------------------------------
// Error & response helpers
// ---------------------------------------------------------------------------

enum ApiError {
    BadRequest(String),
    Unauthorized,
    NotFound,
    Conflict,
    PreconditionFailed,
    PayloadTooLarge(String),
    RateLimited(u64),
    Internal(String),
}

impl From<StorageError> for ApiError {
    fn from(err: StorageError) -> Self {
        match err {
            StorageError::Unauthorized => Self::Unauthorized,
            StorageError::InvalidArgument(msg) => Self::BadRequest(msg),
            StorageError::NotFound => Self::NotFound,
            StorageError::Conflict => Self::Conflict,
            StorageError::PreconditionFailed => Self::PreconditionFailed,
            StorageError::PayloadTooLarge(msg) => Self::PayloadTooLarge(msg),
            StorageError::Io(err) => {
                log::error!("relay storage I/O error: {err}");
                Self::Internal("internal storage error".to_string())
            }
        }
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        match self {
            Self::BadRequest(msg) => (StatusCode::BAD_REQUEST, msg).into_response(),
            Self::Unauthorized => {
                let mut resp = (StatusCode::UNAUTHORIZED, "unauthorized").into_response();
                resp.headers_mut()
                    .insert(WWW_AUTHENTICATE, HeaderValue::from_static("Bearer"));
                resp
            }
            Self::NotFound => (StatusCode::NOT_FOUND, "not found").into_response(),
            Self::Conflict => (StatusCode::CONFLICT, "conflict").into_response(),
            Self::PreconditionFailed => {
                (StatusCode::PRECONDITION_FAILED, "precondition failed").into_response()
            }
            Self::PayloadTooLarge(msg) => (StatusCode::PAYLOAD_TOO_LARGE, msg).into_response(),
            Self::RateLimited(retry_after) => {
                let mut resp =
                    (StatusCode::TOO_MANY_REQUESTS, "rate limit exceeded").into_response();
                if let Ok(val) = HeaderValue::from_str(&retry_after.to_string()) {
                    resp.headers_mut().insert(RETRY_AFTER, val);
                }
                resp
            }
            Self::Internal(msg) => (StatusCode::INTERNAL_SERVER_ERROR, msg).into_response(),
        }
    }
}

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
}

#[derive(Serialize)]
struct DevicesResponse {
    devices: Vec<String>,
}

#[derive(Serialize)]
struct LogItemsResponse {
    seqs: Vec<u64>,
}

#[derive(Serialize)]
struct SnapshotsResponse {
    snapshots: Vec<String>,
}

#[derive(Deserialize)]
struct ListLogsQuery {
    #[serde(default)]
    after_seq: u64,
    limit: Option<usize>,
}

#[derive(Deserialize)]
struct RotateAccessKeyBody {
    new_access_key_sha256: String,
}

struct MaybeConnectInfo(Option<SocketAddr>);

impl<S: Send + Sync> FromRequestParts<S> for MaybeConnectInfo {
    type Rejection = Infallible;

    async fn from_request_parts(parts: &mut Parts, _state: &S) -> Result<Self, Self::Rejection> {
        let addr = parts
            .extensions
            .get::<ConnectInfo<SocketAddr>>()
            .map(|ci| ci.0);
        Ok(Self(addr))
    }
}

fn client_ip(
    connect_info: MaybeConnectInfo,
    headers: &HeaderMap,
    trust_proxy_headers: bool,
) -> IpAddr {
    if trust_proxy_headers {
        if let Some(xff) = headers.get("x-forwarded-for").and_then(|v| v.to_str().ok())
            && let Some(first) = xff.split(',').next()
            && let Ok(ip) = first.trim().parse::<IpAddr>()
        {
            return ip;
        }
        if let Some(xri) = headers.get("x-real-ip").and_then(|v| v.to_str().ok())
            && let Ok(ip) = xri.trim().parse::<IpAddr>()
        {
            return ip;
        }
    }
    connect_info
        .0
        .map(|addr| addr.ip())
        .unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST))
}

fn extract_bearer_token(headers: &HeaderMap) -> Result<&str, ApiError> {
    let raw = headers
        .get(AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .ok_or(ApiError::Unauthorized)?;
    raw.strip_prefix("Bearer ")
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or(ApiError::Unauthorized)
}

async fn authorize_mailbox(
    state: &RelayState,
    connect_info: MaybeConnectInfo,
    headers: &HeaderMap,
    mailbox_id: &str,
    allow_tofu: bool,
) -> Result<(), ApiError> {
    let ip = client_ip(connect_info, headers, state.trust_proxy_headers);
    if let Err(retry_after) = state.rate_limiter.check_ip(ip) {
        return Err(ApiError::RateLimited(retry_after));
    }
    validate_mailbox_id(mailbox_id)?;
    if let Err(retry_after) = state.rate_limiter.check_mailbox(mailbox_id) {
        return Err(ApiError::RateLimited(retry_after));
    }
    let token = extract_bearer_token(headers)?;
    state
        .store
        .authenticate(mailbox_id, token, allow_tofu)
        .await?;
    Ok(())
}

fn bytes_response(bytes: Vec<u8>, content_type: &'static str, etag: Option<String>) -> Response {
    let mut resp = (StatusCode::OK, bytes).into_response();
    resp.headers_mut()
        .insert(CONTENT_TYPE, HeaderValue::from_static(content_type));
    if let Some(etag) = etag
        && let Ok(val) = HeaderValue::from_str(&etag)
    {
        resp.headers_mut().insert(ETAG, val);
    }
    resp
}

fn put_outcome_status(outcome: PutOutcome) -> StatusCode {
    match outcome {
        PutOutcome::Created => StatusCode::CREATED,
        PutOutcome::Unchanged => StatusCode::OK,
    }
}

// ---------------------------------------------------------------------------
// HTTP Handlers
// ---------------------------------------------------------------------------

async fn healthz() -> axum::Json<HealthResponse> {
    axum::Json(HealthResponse { status: "ok" })
}

async fn get_format(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let bytes = state.store.get_object(&mailbox_id, "format.json").await?;
    Ok(bytes_response(bytes, "application/json", None))
}

async fn put_format(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, true).await?;
    let outcome = state
        .store
        .put_immutable(&mailbox_id, "format.json", &body)
        .await?;
    Ok(put_outcome_status(outcome))
}

async fn get_manifest(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let (bytes, etag) = state.store.get_manifest(&mailbox_id).await?;
    Ok(bytes_response(
        bytes,
        "application/octet-stream",
        Some(etag),
    ))
}

async fn put_manifest(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
    body: Bytes,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, true).await?;
    let if_match = headers.get(IF_MATCH).and_then(|v| v.to_str().ok());
    let if_none_match = headers.get(IF_NONE_MATCH).and_then(|v| v.to_str().ok());
    let etag = state
        .store
        .put_manifest(&mailbox_id, &body, if_match, if_none_match)
        .await?;
    let mut resp = StatusCode::OK.into_response();
    if let Ok(val) = HeaderValue::from_str(&etag) {
        resp.headers_mut().insert(ETAG, val);
    }
    Ok(resp)
}

async fn list_devices(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
) -> Result<axum::Json<DevicesResponse>, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let devices = state.store.list_devices(&mailbox_id).await?;
    Ok(axum::Json(DevicesResponse { devices }))
}

async fn list_log_items(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, device_id)): AxumPath<(String, String)>,
    Query(query): Query<ListLogsQuery>,
) -> Result<axum::Json<LogItemsResponse>, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let seqs = state
        .store
        .list_log_items(&mailbox_id, &device_id, query.after_seq, query.limit)
        .await?;
    Ok(axum::Json(LogItemsResponse { seqs }))
}

fn validated_log_rel_path(device_id: &str, filename: &str) -> Result<String, ApiError> {
    validate_device_id(device_id)?;
    let seq = parse_log_item_filename(filename).ok_or_else(|| {
        ApiError::BadRequest(format!("invalid log item filename: {filename}"))
    })?;
    Ok(format!("logs/{device_id}/{seq:020}.enc"))
}

async fn get_log_item(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, device_id, filename)): AxumPath<(String, String, String)>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_log_rel_path(&device_id, &filename)?;
    let bytes = state.store.get_object(&mailbox_id, &rel_path).await?;
    Ok(bytes_response(bytes, "application/octet-stream", None))
}

async fn put_log_item(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, device_id, filename)): AxumPath<(String, String, String)>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, true).await?;
    let rel_path = validated_log_rel_path(&device_id, &filename)?;
    let outcome = state
        .store
        .put_immutable(&mailbox_id, &rel_path, &body)
        .await?;
    Ok(put_outcome_status(outcome))
}

async fn delete_log_item(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, device_id, filename)): AxumPath<(String, String, String)>,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_log_rel_path(&device_id, &filename)?;
    state.store.delete_object(&mailbox_id, &rel_path).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn list_acks(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
) -> Result<axum::Json<DevicesResponse>, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let devices = state.store.list_acks(&mailbox_id).await?;
    Ok(axum::Json(DevicesResponse { devices }))
}

fn validated_ack_rel_path(filename: &str) -> Result<String, ApiError> {
    let device_id = filename
        .strip_suffix(".enc")
        .ok_or_else(|| ApiError::BadRequest(format!("invalid ack filename: {filename}")))?;
    validate_device_id(device_id)?;
    Ok(format!("acks/{device_id}.enc"))
}

async fn get_ack(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_ack_rel_path(&filename)?;
    let bytes = state.store.get_object(&mailbox_id, &rel_path).await?;
    Ok(bytes_response(bytes, "application/octet-stream", None))
}

async fn put_ack(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, true).await?;
    let rel_path = validated_ack_rel_path(&filename)?;
    state.store.put_mutable(&mailbox_id, &rel_path, &body).await?;
    Ok(StatusCode::OK)
}

async fn delete_ack(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_ack_rel_path(&filename)?;
    state.store.delete_object(&mailbox_id, &rel_path).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn list_snapshots(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
) -> Result<axum::Json<SnapshotsResponse>, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let snapshots = state.store.list_snapshots(&mailbox_id).await?;
    Ok(axum::Json(SnapshotsResponse { snapshots }))
}

fn validated_snapshot_rel_path(filename: &str) -> Result<String, ApiError> {
    let snapshot_id = filename
        .strip_suffix(".enc")
        .ok_or_else(|| ApiError::BadRequest(format!("invalid snapshot filename: {filename}")))?;
    validate_snapshot_id(snapshot_id)?;
    Ok(format!("snapshots/{snapshot_id}.enc"))
}

async fn get_snapshot(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_snapshot_rel_path(&filename)?;
    let bytes = state.store.get_object(&mailbox_id, &rel_path).await?;
    Ok(bytes_response(bytes, "application/octet-stream", None))
}

async fn put_snapshot(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, true).await?;
    let rel_path = validated_snapshot_rel_path(&filename)?;
    let outcome = state
        .store
        .put_immutable(&mailbox_id, &rel_path, &body)
        .await?;
    Ok(put_outcome_status(outcome))
}

async fn delete_snapshot(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_snapshot_rel_path(&filename)?;
    state.store.delete_object(&mailbox_id, &rel_path).await?;
    Ok(StatusCode::NO_CONTENT)
}

fn validated_blob_rel_path(filename: &str) -> Result<String, ApiError> {
    let blob_id = filename
        .strip_suffix(".enc")
        .ok_or_else(|| ApiError::BadRequest(format!("invalid blob filename: {filename}")))?;
    validate_blob_id(blob_id)?;
    Ok(format!("blobs/{blob_id}.enc"))
}

async fn head_blob(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_blob_rel_path(&filename)?;
    let len = state.store.head_object(&mailbox_id, &rel_path).await?;
    let mut resp = StatusCode::OK.into_response();
    if let Ok(val) = HeaderValue::from_str(&len.to_string()) {
        resp.headers_mut().insert(CONTENT_LENGTH, val);
    }
    Ok(resp)
}

async fn get_blob(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<Response, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_blob_rel_path(&filename)?;
    let bytes = state.store.get_object(&mailbox_id, &rel_path).await?;
    Ok(bytes_response(bytes, "application/octet-stream", None))
}

async fn put_blob(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, true).await?;
    let rel_path = validated_blob_rel_path(&filename)?;
    let outcome = state
        .store
        .put_immutable(&mailbox_id, &rel_path, &body)
        .await?;
    Ok(put_outcome_status(outcome))
}

async fn delete_blob(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath((mailbox_id, filename)): AxumPath<(String, String)>,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    let rel_path = validated_blob_rel_path(&filename)?;
    state.store.delete_object(&mailbox_id, &rel_path).await?;
    Ok(StatusCode::NO_CONTENT)
}

async fn rotate_access_key(
    State(state): State<Arc<RelayState>>,
    connect_info: MaybeConnectInfo,
    headers: HeaderMap,
    AxumPath(mailbox_id): AxumPath<String>,
    axum::Json(body): axum::Json<RotateAccessKeyBody>,
) -> Result<StatusCode, ApiError> {
    authorize_mailbox(&state, connect_info, &headers, &mailbox_id, false).await?;
    state
        .store
        .rotate_access_key(&mailbox_id, &body.new_access_key_sha256)
        .await?;
    Ok(StatusCode::NO_CONTENT)
}
