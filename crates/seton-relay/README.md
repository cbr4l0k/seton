# `seton-relay` — Self-Hosted Blind-Storage Sync Relay

`seton-relay` is a lightweight, standalone FOSS Rust HTTP server implementing the [Seton Encrypted Mailbox specification](../../docs/sync-mailbox-spec.md).

## Security Model

- **Blind storage:** Stores only opaque XChaCha20-Poly1305 ciphertext files (plus the unencrypted `format.json` layout marker). Never inspects, parses, orders, or merges notes.
- **Derived access-key auth:** Clients authenticate with `Authorization: Bearer <hex(access_key)>` derived via HKDF-SHA256. The relay never receives `root_secret` or `enc_key`, stores only `SHA-256(access_key)`, and verifies tokens in constant time.
- **TLS termination:** `seton-relay` listens on plain HTTP (`127.0.0.1:8080` by default) and is designed to run behind a TLS reverse proxy such as Caddy or nginx. Seton clients enforce `https://` by default.

## Quick Start (systemd + Caddy)

1. Build and install the binary:

   ```bash
   cargo build --release --locked -p seton-relay
   sudo install -m 0755 target/release/seton-relay /usr/local/bin/seton-relay
   ```

2. Install and start the hardened `systemd` unit:

   ```bash
   sudo cp crates/seton-relay/deploy/seton-relay.service /etc/systemd/system/seton-relay.service
   sudo systemctl daemon-reload
   sudo systemctl enable --now seton-relay
   ```

3. Verify the local health endpoint:

   ```bash
   curl -fsS http://127.0.0.1:8080/healthz
   # {"status":"ok"}
   ```

4. Configure Caddy using [`deploy/Caddyfile`](deploy/Caddyfile) and reload Caddy so clients connect over `https://sync.example.com`.

## Quick Start (Docker / OCI Container)

Build from the repository root:

```bash
docker build -f crates/seton-relay/Dockerfile -t seton-relay:latest .
docker run -d --name seton-relay \
  --restart unless-stopped \
  -p 127.0.0.1:8080:8080 \
  -v seton-relay-data:/data \
  seton-relay:latest
```

Place Caddy, nginx, or Traefik in front of `127.0.0.1:8080` to terminate TLS.

## Configuration

Every option can be passed as a CLI flag or environment variable:

| Flag | Environment Variable | Default | Description |
|---|---|---|---|
| `--listen` | `SETON_RELAY_LISTEN` | `127.0.0.1:8080` | Bind address |
| `--data-dir` | `SETON_RELAY_DATA_DIR` | `/var/lib/seton-relay` | Storage directory for encrypted mailboxes |
| `--max-item-bytes` | `SETON_RELAY_MAX_ITEM_BYTES` | `16777216` (16 MiB) | Max single object size (`413` on exceed) |
| `--max-mailbox-bytes` | `SETON_RELAY_MAX_MAILBOX_BYTES` | `536870912` (512 MiB) | Max total bytes per mailbox (`413` on exceed) |
| `--ip-rps` / `--ip-burst` | `SETON_RELAY_IP_RPS` / `SETON_RELAY_IP_BURST` | `30` / `60` | Per-IP token-bucket rate limit (`429` + `Retry-After`) |
| `--mailbox-rps` / `--mailbox-burst` | `SETON_RELAY_MAILBOX_RPS` / `SETON_RELAY_MAILBOX_BURST` | `30` / `60` | Per-mailbox token-bucket rate limit |
| `--allow-registration` | `SETON_RELAY_ALLOW_REGISTRATION` | `true` | Bind unregistered mailboxes on first authenticated `PUT` (TOFU) |
| `--mailbox` | `SETON_RELAY_MAILBOXES` | _(empty)_ | Pre-registered `<mailbox_id>:<sha256_hex>` entries |
| `--auth-file` | `SETON_RELAY_AUTH_FILE` | _(unset)_ | File with `<mailbox_id>:<sha256_hex>` lines (`#` comments allowed) |
| `--trust-proxy-headers` | `SETON_RELAY_TRUST_PROXY_HEADERS` | `false` | Trust `X-Forwarded-For` / `X-Real-IP` from your local reverse proxy |

### Locking Down Registration (Optional)

For public-facing servers where only pre-approved mailboxes should be accepted, set `SETON_RELAY_ALLOW_REGISTRATION=false` and provide an auth file:

```text
# /etc/seton-relay/mailboxes.auth
# Format: <32-hex-mailbox-id>:<64-hex-sha256-of-access-key>
0123456789abcdef0123456789abcdef:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
```

## Backups

All state lives as atomic flat files under `SETON_RELAY_DATA_DIR/mailboxes/<mailbox_id>/`. You can safely back up this directory with `rsync`, `restic`, or `borg` without ever exposing plaintext notes.
