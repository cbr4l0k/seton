//! Standalone `seton-relay` binary intended to run behind a TLS reverse proxy.

use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::process::ExitCode;

use clap::Parser;
use tokio::net::TcpListener;

use seton_relay::rate_limit::RateLimitConfig;
use seton_relay::{
    DEFAULT_MAX_ITEM_BYTES, DEFAULT_MAX_MAILBOX_BYTES, RelayServerConfig, RelayState,
    load_auth_file, parse_mailbox_auth_entry, serve,
};

#[derive(Debug, Parser)]
#[command(
    name = "seton-relay",
    version,
    about = "Lightweight self-hosted blind-storage HTTP relay for Seton encrypted sync"
)]
struct Cli {
    /// TCP address to bind (intended to run behind a TLS reverse proxy).
    #[arg(long, env = "SETON_RELAY_LISTEN", default_value = "127.0.0.1:8080")]
    listen: SocketAddr,

    /// Directory for storing encrypted mailbox objects.
    #[arg(long, env = "SETON_RELAY_DATA_DIR", default_value = "/var/lib/seton-relay")]
    data_dir: PathBuf,

    /// Maximum allowed size in bytes for a single uploaded object.
    #[arg(long, env = "SETON_RELAY_MAX_ITEM_BYTES", default_value_t = DEFAULT_MAX_ITEM_BYTES)]
    max_item_bytes: usize,

    /// Maximum total stored bytes per mailbox.
    #[arg(long, env = "SETON_RELAY_MAX_MAILBOX_BYTES", default_value_t = DEFAULT_MAX_MAILBOX_BYTES)]
    max_mailbox_bytes: u64,

    /// Sustained per-IP requests per second (0 disables IP rate limiting).
    #[arg(long, env = "SETON_RELAY_IP_RPS", default_value_t = 30.0)]
    ip_rps: f64,

    /// Burst capacity for per-IP rate limiting.
    #[arg(long, env = "SETON_RELAY_IP_BURST", default_value_t = 60)]
    ip_burst: u32,

    /// Sustained per-mailbox requests per second (0 disables mailbox rate limiting).
    #[arg(long, env = "SETON_RELAY_MAILBOX_RPS", default_value_t = 30.0)]
    mailbox_rps: f64,

    /// Burst capacity for per-mailbox rate limiting.
    #[arg(long, env = "SETON_RELAY_MAILBOX_BURST", default_value_t = 60)]
    mailbox_burst: u32,

    /// Allow unregistered mailboxes to register on first authenticated PUT (trust-on-first-use).
    /// Disable when provisioning all mailboxes explicitly via `--mailbox` or `--auth-file`.
    #[arg(
        long,
        env = "SETON_RELAY_ALLOW_REGISTRATION",
        default_value_t = true,
        action = clap::ArgAction::Set
    )]
    allow_registration: bool,

    /// Pre-registered mailbox in `<mailbox_id>:<sha256_hex>` format (repeatable).
    #[arg(long = "mailbox", env = "SETON_RELAY_MAILBOXES", value_delimiter = ',')]
    mailboxes: Vec<String>,

    /// Path to a file containing `<mailbox_id>:<sha256_hex>` lines (comments with `#` ignored).
    #[arg(long, env = "SETON_RELAY_AUTH_FILE")]
    auth_file: Option<PathBuf>,

    /// Trust `X-Forwarded-For` / `X-Real-IP` headers set by a reverse proxy for per-IP rate limiting.
    #[arg(long, env = "SETON_RELAY_TRUST_PROXY_HEADERS", default_value_t = false)]
    trust_proxy_headers: bool,
}

#[tokio::main]
async fn main() -> ExitCode {
    let cli = Cli::parse();

    let mut static_mailboxes = HashMap::new();
    if let Some(auth_file) = &cli.auth_file {
        match load_auth_file(auth_file) {
            Ok(loaded) => static_mailboxes.extend(loaded),
            Err(err) => {
                eprintln!("seton-relay: {err}");
                return ExitCode::FAILURE;
            }
        }
    }
    for entry in &cli.mailboxes {
        if entry.trim().is_empty() {
            continue;
        }
        match parse_mailbox_auth_entry(entry) {
            Ok((id, hash)) => {
                static_mailboxes.insert(id, hash);
            }
            Err(err) => {
                eprintln!("seton-relay: invalid --mailbox entry: {err}");
                return ExitCode::FAILURE;
            }
        }
    }

    let config = RelayServerConfig {
        data_dir: cli.data_dir.clone(),
        max_item_bytes: cli.max_item_bytes,
        max_mailbox_bytes: cli.max_mailbox_bytes,
        per_ip_rate_limit: RateLimitConfig {
            requests_per_sec: cli.ip_rps,
            burst: cli.ip_burst,
        },
        per_mailbox_rate_limit: RateLimitConfig {
            requests_per_sec: cli.mailbox_rps,
            burst: cli.mailbox_burst,
        },
        allow_registration: cli.allow_registration,
        static_mailboxes,
        trust_proxy_headers: cli.trust_proxy_headers,
    };

    let state = match RelayState::new(config) {
        Ok(s) => s,
        Err(err) => {
            eprintln!("seton-relay: failed to initialize storage: {err}");
            return ExitCode::FAILURE;
        }
    };

    let listener = match TcpListener::bind(cli.listen).await {
        Ok(l) => l,
        Err(err) => {
            eprintln!("seton-relay: failed to bind {}: {err}", cli.listen);
            return ExitCode::FAILURE;
        }
    };

    eprintln!(
        "seton-relay listening on http://{} (data_dir={}, allow_registration={})",
        cli.listen,
        cli.data_dir.display(),
        cli.allow_registration
    );

    if let Err(err) = serve(listener, state, shutdown_signal()).await {
        eprintln!("seton-relay: server error: {err}");
        return ExitCode::FAILURE;
    }

    eprintln!("seton-relay shut down cleanly");
    ExitCode::SUCCESS
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut sig) => {
                let _ = sig.recv().await;
            }
            Err(_) => std::future::pending::<()>().await,
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
}
