# Seton Encrypted Mailbox Format & Threat Model Specification

This document is the authoritative specification for Seton's optional, end-to-end encrypted, vendor-neutral sync system. All downstream cryptography (`#97`), transport (`#98`, `#99`, `#100`), snapshot and trimming (`#101`), sync client (`#102`–`#107`), and recovery/revocation (`#108`) implementations MUST conform to this specification.

## 1. Design Goals & Non-Negotiable Invariants

1. **Local-first and strictly optional:** Every Seton instance (desktop or Android) owns a complete local SQLite library via `seton-core` and works 100% offline. Sync is disabled by default; zero network requests, sockets, or background sync workers execute until the user explicitly pairs a device.
2. **Only saved notes sync:** Unsaved editor buffers, in-progress Quick-Capture drafts (`capture-state.json`), discarded screenshots, FTS5 search indexes, and URL-title fetch jobs (`url_title_jobs`) MUST NEVER enter the transactional outbox or leave the device.
3. **Vendor-neutral, zero push notifications:** The mailbox format is plain encrypted objects stored under a simple path hierarchy. Storage NEVER requires provider-specific APIs or hosted services (no Cloudflare, Google, Firebase, APNs/FCM, or single-vendor database) and NEVER requires push notifications. Clients sync via pull/push on save, on app foreground, and on periodic background schedules.
4. **Blind storage:** The storage backend NEVER inspects, parses, orders, merges, or indexes note contents. All causal ordering (Hybrid Logical Clocks), three-way note merging, tag reconciliation, and full-text indexing happen exclusively on client devices.
5. **User-chosen server:** Seton ships with no default, built-in, or promoted sync server. Users enter their own server address (Seton Relay or WebDAV) and can change or disconnect it at any time in Settings without rebuilding.

---

## 2. Primitives & Identifiers

| Identifier | Representation | Generation & Constraints |
|---|---|---|
| `mailbox_id` | 32 lowercase hex chars (`[0-9a-f]{32}`) | 128-bit CSPRNG value generated once when initializing a new mailbox. Raw form is 16 bytes. |
| `device_id` | Canonical lowercase UUIDv4 (`[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}`) | Generated once per local `seton-core` database and persisted locally (`#94`). Raw form is 16 bytes (RFC 4122). |
| `seq` | Unsigned 64-bit integer (`u64`), starting at `1` | Strictly monotonic per-device log counter (`1, 2, 3, ...`). `0` is reserved for ack cursors meaning "nothing applied yet". Formatted in object paths as 20-digit zero-padded decimal (`%020u`, e.g., `00000000000000000001`) so lexicographical directory listings match numerical order. |
| `key_epoch` | Unsigned 32-bit integer (`u32`), starting at `1` | Incremented by 1 on every mailbox key rotation (`#108`). |
| `snapshot_id` | `<epoch:08>-<unix_ms:013>-<rand8_hex>` | Lexicographically sortable unique snapshot identifier (e.g., `00000001-1735689600000-a1b2c3d4`). ASCII alphanumeric and `-` only. |
| `plaintext_sha256` | 64 lowercase hex chars (`[0-9a-f]{64}`) | SHA-256 digest of raw plaintext image bytes (`#93`). Stored inside encrypted note/context metadata, never exposed in storage paths. |
| `blob_id` | 64 lowercase hex chars (`[0-9a-f]{64}`) | Keyed content identifier: `hex(HMAC-SHA256(blob_id_key, plaintext_sha256_bytes))`. Deterministic within a mailbox/epoch for deduplication, opaque across mailboxes. |

All integer fields in binary headers and cryptographic inputs are **big-endian**. All structured plaintext payloads are **UTF-8 JSON**.

---

## 3. Vendor-Neutral Mailbox Layout

A mailbox lives under a backend-specific `<mailbox_root>` (for example, `/v1/mailboxes/<mailbox_id>` on Seton Relay, or `<user-webdav-base-url>/seton-<mailbox_id>` on WebDAV). Every backend exposes the same logical path tree:

```text
<mailbox_root>/
├── format.json                           # Unencrypted layout version marker (no user data)
├── state/
│   └── manifest.enc                      # Encrypted mailbox manifest (devices, epoch, latest snapshot)
├── logs/
│   └── <device_id>/
│       ├── 00000000000000000001.enc      # Immutable encrypted log item (seq = 1)
│       ├── 00000000000000000002.enc      # Immutable encrypted log item (seq = 2)
│       └── ...
├── acks/
│   └── <device_id>.enc                   # Encrypted reader cursors written only by <device_id>
├── snapshots/
│   └── <snapshot_id>.enc                 # Immutable encrypted full-library snapshot
└── blobs/
    └── <blob_id>.enc                     # Immutable encrypted content-hashed image blob
```

### 3.1 `format.json` (Unencrypted Layout Marker)

Written once when a mailbox is initialized. Contains zero user content, zero device names, and zero secrets:

```json
{
  "layout_version": 1,
  "min_reader_version": 1,
  "mailbox_id": "0123456789abcdef0123456789abcdef"
}
```

Clients MUST read and validate `format.json` before mutating an existing mailbox.

### 3.2 `logs/<device_id>/<seq:020>.enc` (Per-Device Append-Only Log)

- Each device writes exclusively to its own `logs/<device_id>/` directory.
- Items are **immutable** once written and addressed by `(device_id, seq)`.
- A single log item may batch one or more HLC-stamped operations drained from the device's transactional outbox (`#94`).
- Decrypted plaintext JSON schema (`payload_version: 1`):

```json
{
  "payload_version": 1,
  "device_id": "550e8400-e29b-41d4-a716-446655440000",
  "seq": 42,
  "created_at": "2026-01-15T12:34:56.789Z",
  "ops": [
    {
      "op_id": "01946a1b-...",
      "hlc": "1736944496789:0000:550e8400-e29b-41d4-a716-446655440000",
      "kind": "note_upsert",
      "critical": true,
      "data": { "...": "..." }
    }
  ]
}
```

Syncable operation kinds (`#92`–`#95`, `#108`):
- `note_upsert`: Note creation or edit with `note_id`, `body`, optional `base_body` (the exact previous body on updates, omitted on creation), original `created_at`, `updated_at`, `reviewed_at`, and `last_opened_at`.
- `note_delete`: Soft-delete tombstone for `note_id` with `deleted_at` (`#92`).
- `context_upsert` / `context_delete`: Stable-ID capture contexts (`text`, `url` with optional `display_label` and `quote`, `image` referencing `plaintext_sha256`, `blob_id`, `mime_type`, and byte length) (`#92`, `#93`, `#107`).
- `tag_upsert` / `tag_rename` / `tag_delete`: Shared text context reconciliation events (`#93`).
- `note_memory_review`: Idempotent recall review event updating `note_memory`. Updates include `base_reps`, the count before the action.
- `note_link_upsert` / `note_link_delete`: Synthesis links (`conflict` / `connection`) (`#94`).
- `device_control`: Membership/lifecycle events (`device_joined`, `device_revoked`, `key_epoch_rotated`).

Local-only state explicitly **excluded** from log items: FTS5 tables (`notes_fts`), `url_title_jobs`, unsaved drafts (`capture-state.json`), local filesystem paths (`source_path`, `managed_path`), and raw image binaries.

#### Applying note operations

Deduplicate by `op_id` and replay each affected body's history in ascending `(hlc, op_id)` order. Compare the accumulated text and incoming text with the incoming edit's `base_body`. Combine disjoint edits. For an overlap, retain both versions and the base in `note_conflicts` and display the incoming version. Treat differing versions without a known ancestor as conflicts. A note deletion remains terminal.

Contexts and links use the latest operation per stable ID. A missing parent delays materialization until a later batch. Recall events contribute their repetition increments once, with scheduling fields from the latest event. Local history must survive outbox draining. Snapshot compaction must retain enough state to merge late edits and deduplicate covered reviews.

### 3.3 `acks/<device_id>.enc` (Device Acknowledgement Markers)

- Written exclusively by `<device_id>` after durably committing applied remote items to its local SQLite database.
- Encrypted so the storage server cannot observe which peer items a device has consumed.
- Decrypted plaintext JSON schema (`payload_version: 1`):

```json
{
  "payload_version": 1,
  "device_id": "550e8400-e29b-41d4-a716-446655440000",
  "updated_at": "2026-01-15T12:35:01.000Z",
  "applied_snapshot_id": "00000001-1736900000000-a1b2c3d4",
  "cursors": {
    "550e8400-e29b-41d4-a716-446655440000": 42,
    "7c9e6679-7425-40de-944b-e07fc1f90ae7": 19
  }
}
```

`cursors[peer_id] = N` asserts that `<device_id>` has durably applied every item in `logs/<peer_id>/` with `seq <= N` (either directly from the log or via an applied snapshot).

### 3.4 `snapshots/<snapshot_id>.enc` (Encrypted Snapshots)

- Immutable full-library checkpoint enabling newly paired or long-offline devices to bootstrap without replaying unbounded log history (`#101`).
- Decrypted plaintext JSON schema (`payload_version: 1`):

```json
{
  "payload_version": 1,
  "snapshot_id": "00000001-1736900000000-a1b2c3d4",
  "key_epoch": 1,
  "created_by_device_id": "550e8400-e29b-41d4-a716-446655440000",
  "created_at": "2026-01-15T00:00:00.000Z",
  "covered_cursors": {
    "550e8400-e29b-41d4-a716-446655440000": 40,
    "7c9e6679-7425-40de-944b-e07fc1f90ae7": 15
  },
  "state": {
    "notes": [],
    "note_tombstones": [],
    "capture_contexts": [],
    "text_contexts": [],
    "note_memory": [],
    "note_links": [],
    "unresolved_conflicts": []
  }
}
```

- `covered_cursors` records the exact per-device log watermark included in `state`.
- A device restoring from a snapshot applies `state` into SQLite, sets its local cursors to `covered_cursors`, rebuilds its local FTS5 index, and then replays only log items with `seq > covered_cursors[peer_id]`.
- Image binaries are NOT embedded in snapshots; `capture_contexts` carry only image metadata (`plaintext_sha256`, `blob_id`, `mime_type`, `byte_len`) so snapshots stay compact and images remain on-demand.

### 3.5 `state/manifest.enc` (Encrypted Mailbox Manifest)

The sole shared mutable control object, updated only on infrequent administrative transitions (device join, snapshot publication, device revocation, or key rotation):

```json
{
  "payload_version": 1,
  "mailbox_id": "0123456789abcdef0123456789abcdef",
  "manifest_seq": 7,
  "key_epoch": 1,
  "latest_snapshot_id": "00000001-1736900000000-a1b2c3d4",
  "latest_snapshot_cursors": {
    "550e8400-e29b-41d4-a716-446655440000": 40,
    "7c9e6679-7425-40de-944b-e07fc1f90ae7": 15
  },
  "devices": {
    "550e8400-e29b-41d4-a716-446655440000": {
      "status": "active",
      "joined_at": "2026-01-01T10:00:00.000Z",
      "revoked_at": null
    }
  }
}
```

### 3.6 `blobs/<blob_id>.enc` (Content-Hashed Encrypted Image Blobs)

- Stores encrypted raw image bytes for saved note attachments (`#93`, `#107`).
- Addressed by `blob_id = hex(HMAC-SHA256(blob_id_key, plaintext_sha256_bytes))`.
- **Upload (deduplicated):** Before uploading, the client checks `blob_exists(blob_id)` (e.g., `HEAD`). If already present, upload is skipped.
- **Download (on demand):** Background text sync NEVER downloads blobs. When the user opens a note containing an image not yet in the local cache, `seton-core` fetches `blobs/<blob_id>.enc`, decrypts and authenticates it via AEAD, verifies `SHA-256(plaintext) == expected_plaintext_sha256`, and caches it locally.
- **Privacy invariant:** Unsaved captures and discarded screenshots are never hashed for upload or written to `blobs/`.

### 3.7 Safe Log Trimming Rules (`#101`)

Let $A$ be the set of all `active` (non-revoked) devices in `state/manifest.enc`.

A log item `(D, s)` in `logs/<D>/` MAY be deleted **if and only if** at least one of the following holds:

1. **All-active-acknowledged rule:** Every active device $R \in A$ has published an encrypted ack in `acks/<R>.enc` with `cursors[D] >= s`, **OR**
2. **Snapshot-covered rule:** A valid encrypted snapshot $S$ exists in `snapshots/<S.snapshot_id>.enc`, is referenced as `latest_snapshot_id` in `state/manifest.enc`, AND `S.covered_cursors[D] >= s`.

Additional safety invariants:
- **Offline device protection:** If a device $R \in A$ is offline (not revoked) and no snapshot covers `(D, s)`, `(D, s)` MUST NOT be deleted. Once a snapshot $S$ covers `(D, s)`, $S$ MUST be retained until superseded by a newer durably published snapshot $S'$ referenced in `manifest.enc`. When $R$ comes back online and detects that `logs/<D>/` no longer contains its next expected sequence number, $R$ seamlessly bootstraps/merges from `latest_snapshot_id` and replays only items with `seq > S.covered_cursors[D]`.
- **In-flight reader grace window:** When trimming via the snapshot-covered rule, clients SHOULD retain a small trailing window (e.g., the most recent snapshot's immediate predecessor or a short grace window) so a concurrent reader finishing a pull does not immediately hit `404 Not Found`.
- **Ownership of deletions:** Under normal operation, each active device trims only its own `logs/<device_id>/` directory, preserving the single-writer invariant. When a device is revoked (`#108`), the revoking device MAY delete `logs/<revoked_id>/*` and `acks/<revoked_id>.enc` once a snapshot covering `revoked_id`'s applied items is committed in `manifest.enc`.
- **Blob garbage collection:** A blob in `blobs/<blob_id>.enc` MAY be deleted only when no live note or unresolved conflict in the latest snapshot (or any retained log item) references `blob_id`.

---

## 4. Format Versioning & Compatibility

Three independent version fields govern evolution:

| Version Field | Location | Current Value | Scope |
|---|---|---|---|
| `layout_version` | `format.json` (unencrypted) | `1` | Mailbox directory structure and path conventions |
| `envelope_version` | `.enc` binary header byte 4 (authenticated via AAD) | `1` | Cryptographic framing, cipher suite, nonce length, AAD layout |
| `payload_version` | Decrypted JSON root field | `1` | Inner JSON schema for log items, acks, snapshots, and manifests |

### Compatibility Rules

1. **Higher `layout_version`:** If `format.json.min_reader_version > supported_layout_version`, the client MUST refuse to read, write, or trim the mailbox and display an actionable upgrade prompt.
2. **Higher `envelope_version`:** If a client encounters `envelope_version > 1`, it MUST return a distinct `UnsupportedEnvelopeVersion` error (never misclassified as tampered ciphertext) and MUST NOT advance its ack cursor past that item.
3. **Backward-compatible payload evolution (within `payload_version == 1`):**
   - Adding optional JSON fields is backward-compatible. Readers MUST ignore unknown JSON fields (never reject payloads due to unknown keys).
   - Adding a new operation `kind` with `"critical": false` allows older readers to safely skip the operation while advancing their cursor.
   - Adding a new operation `kind` with `"critical": true` requires older readers to halt applying that device's log without advancing the cursor and prompt the user to upgrade.
4. **Breaking payload evolution (`payload_version > 1`):** Older clients encountering an unsupported `payload_version` MUST stop applying that object, preserve their ack cursor prior to the object, and prompt the user to upgrade.
5. **Rolling upgrades:** Newer clients MUST retain read support for `envelope_version == 1` and `payload_version == 1` across upgrades until all devices have upgraded and a new snapshot is published.

---

## 5. Device Pairing, Key Derivation & Authenticated Encryption

### 5.1 Root Secret & Pairing Payload (`#103`, `#105`)

When initializing a mailbox, the creating device generates a 256-bit (32-byte) `root_secret` from the OS CSPRNG (`getrandom`).

The pairing payload is encoded as a compact URI usable both inside a QR code and as a copy/paste manual pairing code:

```text
seton-sync://v1?b=<backend>&u=<url>&m=<mailbox_id>&s=<root_secret_b64u>&e=<key_epoch>[&fp=<spki_sha256_b64u>]
```

| Parameter | Required | Format | Description |
|---|---|---|---|
| `b` | Yes | `relay` \| `webdav` | Storage backend type |
| `u` | Yes | Percent-encoded HTTPS URL | User-configured server base URL |
| `m` | Yes | 32 lowercase hex chars | `mailbox_id` |
| `s` | Yes | 43-char Base64url (no padding, RFC 4648 §5) | 32-byte `root_secret` |
| `e` | Yes | Decimal `u32` (default `1`) | Current `key_epoch` |
| `fp` | No | 43-char Base64url (no padding) | Optional SHA-256 SPKI pin for private home-server certificates (§6.2) |

### 5.2 Explicit Decision: WebDAV Credentials Are NOT Included in the Pairing QR Code

**Decision:** WebDAV credentials (username and password / app password) MUST NOT be embedded in the pairing QR code or manual pairing URI. They MUST be entered separately on each device and stored in the platform's secure credential store (OS keyring on desktop, Android Keystore on Android).

**Justification & Tradeoffs:**
- **Blast radius & least privilege:** A WebDAV account (such as Nextcloud) typically grants access to far more than Seton's mailbox (personal files, calendars, contacts). Displaying WebDAV credentials in a QR code on a monitor or copying them via clipboard exposes full server credentials to shoulder-surfing, screenshots, or clipboard history.
- **Per-device revocation:** Nextcloud and many WebDAV servers support **per-device app passwords**. Keeping WebDAV credentials separate lets each device use its own app password; if a phone is lost, the user revokes only the phone's app password on the server without disrupting desktop sync.
- **Clean separation of concerns:** Transport authentication (proving server access) stays strictly decoupled from end-to-end mailbox encryption (`root_secret`).
- **UX tradeoff:** Pairing a WebDAV device requires one extra step after scanning the QR code (entering username + app password). Clients mitigate this with clear guidance recommending a dedicated Nextcloud app password, and persist the credentials securely so the user enters them only once per device.

### 5.3 HKDF Key Separation (`#97`)

Key derivation uses **HKDF-SHA256** (RFC 5869). All derived keys are 32 bytes (256 bits) and bound to both `mailbox_id` and `key_epoch`.

Let `mailbox_id_bytes` be the 16 raw bytes of `mailbox_id`, and `key_epoch_be` be the 4-byte big-endian encoding of `key_epoch`.

```text
# Step 1: Derive epoch master secret
epoch_prk    = HKDF-Extract(salt = mailbox_id_bytes, ikm = root_secret)
epoch_master = HKDF-Expand(prk = epoch_prk, info = b"seton/v1/epoch/" || key_epoch_be, L = 32)

# Step 2: Derive strictly separated domain subkeys
subkey_prk   = HKDF-Extract(salt = mailbox_id_bytes, ikm = epoch_master)
access_key   = HKDF-Expand(prk = subkey_prk, info = b"seton/v1/access-key", L = 32)
enc_key      = HKDF-Expand(prk = subkey_prk, info = b"seton/v1/content-encryption-key", L = 32)
blob_id_key  = HKDF-Expand(prk = subkey_prk, info = b"seton/v1/blob-id-key", L = 32)
```

Key handling rules:
- `access_key`: Used ONLY to authenticate HTTP requests to a Seton Relay (`Authorization: Bearer <hex(access_key)>` over HTTPS). The relay MUST store only `SHA-256(access_key)` and verify in constant time. Because HKDF is one-way, `access_key` reveals zero information about `root_secret`, `epoch_master`, `enc_key`, or `blob_id_key`. On WebDAV backends, `access_key` is unused and never transmitted.
- `enc_key`: Used ONLY locally for XChaCha20-Poly1305 AEAD encryption/decryption. NEVER transmitted to any server.
- `blob_id_key`: Used ONLY locally to compute `blob_id = hex(HMAC-SHA256(blob_id_key, plaintext_sha256_bytes))`. NEVER transmitted to any server.
- **Memory hygiene:** `root_secret`, `epoch_master`, `access_key`, `enc_key`, and `blob_id_key` MUST be zeroized on drop (`zeroize` crate) and MUST NEVER appear in logs, error messages, or `Debug` output.

### 5.4 AEAD Envelope & Associated Data (AAD) (`#97`)

Every encrypted object in the mailbox uses **XChaCha20-Poly1305** (256-bit `enc_key`, 192-bit random nonce, 128-bit Poly1305 authentication tag).

- **Nonce generation:** Every encryption call MUST generate a fresh 24-byte (192-bit) random nonce from the OS CSPRNG (`getrandom`). Nonces MUST NEVER be reused across encryptions.

#### Binary Envelope Layout (52 bytes overhead)

```text
Offset  Size    Field
------  ------  ----------------------------------------------------------
0       4       magic            = 0x53 0x54 0x4E 0x31 (ASCII "STN1")
4       1       envelope_version = 0x01
5       1       object_kind      = 0x01 (LogItem)
                                 | 0x02 (Snapshot)
                                 | 0x03 (Blob)
                                 | 0x04 (Ack)
                                 | 0x05 (Manifest)
6       1       flags            = 0x00 (reserved; must be 0 in v1)
7       1       reserved         = 0x00 (must be 0 in v1)
8       4       key_epoch        = u32 big-endian
12      24      nonce            = 192-bit fresh random nonce
36      N + 16  ciphertext_tag   = XChaCha20-Poly1305(enc_key, nonce, plaintext, AAD)
```

#### Associated Data (AAD) Binding

To prevent replay, reordering, cross-device swapping, cross-mailbox substitution, object-kind confusion, and version/epoch downgrade attacks, AAD binds the 12-byte unencrypted header prefix, the mailbox ID, and the object's exact logical coordinates:

```text
AAD = header[0..12] || mailbox_id_bytes (16 bytes) || object_context
```

Where `object_context` is defined per `object_kind`:

| `object_kind` | Byte | `object_context` |
|---|---|---|
| `LogItem` | `0x01` | `device_id_bytes (16 bytes) || seq_be_u64 (8 bytes)` |
| `Snapshot` | `0x02` | `snapshot_id.as_bytes()` (UTF-8 ASCII) |
| `Blob` | `0x03` | `blob_id_bytes (32 raw bytes)` |
| `Ack` | `0x04` | `device_id_bytes (16 bytes)` |
| `Manifest` | `0x05` | `b"manifest"` (8 bytes) |

On decryption, the client MUST:
1. Validate `magic == b"STN1"`, `envelope_version == 1`, `flags == 0`, `reserved == 0`, and that `object_kind` matches the expected path category.
2. Select `enc_key` for `key_epoch` (rejecting downgraded epochs below `min_known_epoch`).
3. Reconstruct `AAD` from the expected `(mailbox_id, object_context)` of the requested path and verify the Poly1305 tag before parsing any plaintext.
4. For `Blob`, additionally verify `SHA-256(plaintext) == expected_plaintext_sha256` from the referencing note context.

---

## 6. Transport, HTTPS & Private Home-Server Certificates

### 6.1 HTTPS Requirements & User-Chosen Server

- **HTTPS required by default:** Sync clients MUST reject plain `http://` URLs. Plain `http://` MAY only be permitted for loopback addresses (`127.0.0.1`, `localhost`, `[::1]`) in automated tests or local development harnesses.
- **TLS stack:** Clients MUST use TLS 1.2 or higher (TLS 1.3 preferred) via `rustls`.
- **No default server:** Neither desktop nor Android builds may hardcode or promote a default sync endpoint. Changing the server URL in Settings clears cached transport state and re-validates TLS trust.

### 6.2 Private & Self-Signed Home-Server Certificates

Self-hosted users frequently run Seton Relay or Nextcloud on a home server or private mesh network (LAN, WireGuard, Tailscale) using a private CA or self-signed certificate.

- **Strictly forbidden:** Clients MUST NEVER provide a blanket "ignore TLS errors / disable certificate verification" option.
- **Supported safe trust mechanisms:**
  1. **Custom Root CA (PEM import):** The user imports their private root CA certificate (`.pem` / `.crt`) in Settings. The client trusts that CA only for the configured sync endpoint while continuing to enforce full X.509 chain validation, certificate expiration, and hostname/SAN verification.
  2. **SPKI SHA-256 Fingerprint Pinning:** The user pins the SHA-256 hash of the server's Subject Public Key Info (SPKI) — either by inspecting and confirming the fingerprint during manual server setup, or via the optional `fp` parameter in the pairing QR code (displayed explicitly for user confirmation before saving). The client verifies the server's presented SPKI hash in constant time during the TLS handshake.
- Changing the server URL MUST clear any previously pinned fingerprint or custom CA trust unless explicitly re-confirmed by the user.

### 6.3 Pluggable `Transport` Trait Contract (`#98`, `#99`, `#100`)

All storage backends implement one minimal, vendor-neutral `Transport` trait in `crates/seton-core`:

| Operation | Semantics |
|---|---|
| `get_format()` / `put_format(bytes)` | Read/initialize `format.json`. |
| `put_log_item(device_id, seq, bytes)` | Store immutable encrypted log item. Idempotent if `(device_id, seq)` already exists with identical bytes; MUST error on conflicting bytes if detectable. |
| `list_devices()` | List `<device_id>` entries present under `logs/`. |
| `list_log_items(device_id, after_seq, limit)` | Return sorted `Vec<u64>` of available sequence numbers strictly greater than `after_seq`. |
| `get_log_item(device_id, seq)` | Fetch raw encrypted bytes of `logs/<device_id>/<seq:020>.enc`. |
| `delete_log_items(device_id, seqs)` | Delete trimmed log items; deleting a missing item is idempotent (`Ok`). |
| `put_ack(device_id, bytes)` / `get_ack(device_id)` / `list_acks()` / `delete_ack(device_id)` | Manage per-device encrypted ack markers. |
| `put_snapshot(id, bytes)` / `get_snapshot(id)` / `list_snapshots()` / `delete_snapshot(id)` | Manage immutable encrypted snapshots. |
| `put_blob(blob_id, bytes)` / `get_blob(blob_id)` / `blob_exists(blob_id)` / `delete_blob(blob_id)` | Manage immutable encrypted image blobs. |
| `get_manifest()` / `put_manifest(bytes, if_match)` | Read/write `state/manifest.enc` with optional ETag optimistic concurrency. |

#### Backend Mapping

- **Seton Relay (`crates/seton-relay`, `#100`):** Recommended first backend. Plain HTTP API behind TLS reverse proxy, authenticating with `Authorization: Bearer <hex(access_key)>`, storing opaque ciphertext in SQLite or flat files with configurable per-item/mailbox size limits and rate limits. Supports `ETag` / `If-Match` on `manifest.enc` and `409 Conflict` on mismatched overwrites of immutable objects.
- **WebDAV (`#99`):** Maps directly to standard RFC 4918 methods (`MKCOL`, `PUT`, `GET`, `HEAD`, `PROPFIND` with `Depth: 1`, `DELETE`) using the user's separately entered WebDAV credentials. Requires zero Nextcloud-specific plugins or proprietary extensions; must pass the shared conformance test suite (`#98`) against both Nextcloud and a second independent WebDAV server.

---

## 7. Concurrent Access, Atomicity & Idempotency

1. **Single-writer per device log:** Only device `D` ever writes to `logs/<D>/*` or `acks/<D>.enc`. Multiple devices syncing simultaneously never contend on the same log or ack file.
2. **Atomic writes:**
   - **Seton Relay:** Every write MUST be atomic (SQLite transaction or write-to-temp + `fsync` + atomic `rename`) so readers never observe truncated ciphertext.
   - **WebDAV:** Standard WebDAV `PUT` replaces resources atomically on compliant servers. If a non-compliant server ever serves a partial object during a concurrent write, AEAD verification fails cleanly and the reader retries with exponential backoff without modifying local SQLite state.
3. **Optimistic concurrency on `state/manifest.enc`:**
   - Writers read `(manifest, etag)`, apply their monotonic update (incrementing `manifest_seq`, unioning devices/revocations, advancing `latest_snapshot_id` or `key_epoch`), and write with `If-Match: <etag>` when supported.
   - On `412 Precondition Failed`, the writer re-reads, merges the manifest state deterministically, and retries.
   - On WebDAV servers that omit or ignore `If-Match`, a rare concurrent manifest write cannot cause note loss because logs and snapshots are immutable and any missed manifest update is healed on the next sync cycle.
4. **Crash and retry idempotency:**
   - Before uploading, the sender assigns `seq` to an outbox batch inside its local SQLite transaction. If the process crashes or the network drops mid-upload, the retry re-uploads the exact same `(device_id, seq)` item.
   - Readers apply pulled items inside a local SQLite transaction and only advance local peer cursors and upload `acks/<device_id>.enc` after the SQLite transaction commits.

---

## 8. Recovery Key, Lost-Device Revocation & Key Rotation (`#108`)

### 8.1 Recovery Key Format

To allow full mailbox recovery if all devices are lost or wiped, Seton exports a human-storable **Recovery Key** encoding `(version, mailbox_id, root_secret, checksum)`:

```text
raw_payload = 0x01 (1 byte)
           || mailbox_id_bytes (16 bytes)
           || root_secret (32 bytes)
checksum    = SHA-256(raw_payload)[0..2] (2 bytes)
encoded     = CrockfordBase32(raw_payload || checksum)   # 51 bytes -> 82 chars
```

- Displayed with prefix `SETON-R1-` and grouped in 4-character blocks separated by hyphens (case-insensitive; Crockford Base32 omits `I`, `L`, `O`, `U` to prevent transcription errors).
- The 16-bit checksum catches typos locally before any network request is attempted.
- **Restore flow:** On a fresh Seton instance, the user enters their server URL (plus WebDAV credentials and/or private certificate trust if applicable) and the Recovery Key. The client parses `(mailbox_id, root_secret)`, inspects `state/manifest.enc`'s header `key_epoch`, derives the epoch keys, downloads and decrypts `manifest.enc` and `latest_snapshot_id`, restores the SQLite library, replays any subsequent log items, and registers itself as a new active `device_id`.
- Because key rotation generates a new `root_secret`, the user MUST be prompted to save the updated Recovery Key after any key rotation.

### 8.2 Revoking a Lost Device

When a device is lost, stolen, or permanently retired, any remaining active device can revoke it:

1. The initiating device updates `state/manifest.enc`, setting `devices[lost_device_id].status = "revoked"` and recording `revoked_at`, and appends a `device_revoked` control event to its own log.
2. **Unblocking log trimming:** Once marked `revoked`, `lost_device_id` is immediately removed from the active set $A$ so its stale ack cursor no longer prevents log trimming (§3.7).
3. **Ignoring future writes:** Remaining devices ignore any log items from `lost_device_id` whose `seq` exceeds the last sequence applied before revocation.
4. **Cryptographic revocation:** Marking a device revoked in `manifest.enc` stops cooperative/logical participation, but the lost device still holds the old `root_secret`. True post-compromise confidentiality requires **key rotation** (§8.3), which the UI MUST strongly recommend (and offer as a one-step flow) whenever revoking a lost or compromised device.

### 8.3 Key Rotation Semantics

Key rotation transitions the mailbox from `key_epoch = E` to `E + 1` with a fresh 256-bit `new_root_secret`:

1. Initiating device generates `new_root_secret`, sets `new_epoch = E + 1`, and derives `new_access_key`, `new_enc_key`, and `new_blob_id_key`.
2. Writes a fresh full-library snapshot encrypted under `new_epoch` and uploads re-encrypted copies of all live referenced image blobs under `new_blob_id_key` / `new_enc_key`.
3. Writes a new `state/manifest.enc` encrypted under `new_epoch` with `key_epoch = new_epoch`, `latest_snapshot_id`, and the active (non-revoked) device set.
4. **Server credential rotation:**
   - **Seton Relay:** Authenticates with old `access_key` to call the relay's atomic access-key rotation endpoint, replacing the stored `SHA-256(old_access_key)` with `SHA-256(new_access_key)`. The lost device is immediately locked out of reading or writing even ciphertext.
   - **WebDAV:** The user revokes the lost device's per-device WebDAV app password in their WebDAV server.
5. **Transitioning remaining active devices:** Remaining active devices receive the updated pairing QR / manual code (or updated Recovery Key), switch to `new_epoch`, bootstrap/merge from the `new_epoch` snapshot without losing local unsynced edits, and resume syncing.
6. **Cleanup:** Old-epoch logs, snapshots, and blobs are deleted once remaining active devices have acknowledged the `new_epoch` snapshot.

---

## 9. Threat Model

### 9.1 Adversary Model

- **In scope:**
  - Honest-but-curious or fully compromised storage server (Seton Relay host, WebDAV provider, or compromised server filesystem/database).
  - Passive or active network attacker (MITM, replay, tampering, traffic injection).
  - Lost or stolen client device (mitigated by OS keyring / Android Keystore, device revocation, and key rotation).
- **Out of scope:**
  - Live compromise of an unlocked active client device (malware/keylogger with access to local SQLite or RAM).
  - Traffic-analysis anonymity (hiding that a user connects to their own server; users needing IP privacy may route over Tor/VPN).

### 9.2 Visibility Matrix

| What the storage server **CAN** see | What the storage server **CANNOT** see |
|---|---|
| `mailbox_id`, `layout_version`, `envelope_version`, `object_kind`, `key_epoch` | Plaintext note bodies, edit diffs, or note timestamps (`created_at`, `updated_at`) |
| Random `device_id` UUIDs (not human device names) | Tags, URLs, fetched page titles, highlighted quotes, or synthesis links |
| Per-device sequence numbers (`seq`), upload/download timing, and sync frequency | Plaintext images, MIME types, filenames, or cross-mailbox image hashes (`blob_id` is keyed) |
| Approximate ciphertext sizes of log items, snapshots, and blobs | Search queries or FTS5 search indexes (strictly local) |
| Within-mailbox blob deduplication (reused `blob_id` within the same epoch) | URL-title fetch jobs or web-fetching activity (strictly local) |
| Client IP addresses and TLS connection metadata | Unsaved captures, Quick-Capture drafts, and discarded screenshots (never leave the device) |
| `SHA-256(access_key)` (Seton Relay) or WebDAV username/app-password (WebDAV) | Reader ack cursor values (encrypted in `acks/<device_id>.enc`) or device labels |
| Existence/count of objects in `logs/`, `acks/`, `snapshots/`, `blobs/` | `root_secret`, `epoch_master`, `enc_key`, or `blob_id_key` |

### 9.3 Active Attack Mitigations

| Attack | Defense |
|---|---|
| Ciphertext modification / bit-flipping | Rejected by XChaCha20-Poly1305 128-bit Poly1305 tag before parsing. |
| Cross-mailbox, cross-device, or cross-kind object swap | Rejected by AAD binding (`header[0..12] \|\| mailbox_id \|\| object_context`). |
| Log item reordering or sequence substitution | Rejected by AAD binding `seq` to the item's path coordinate. |
| Corrupted or substituted image blob | Rejected by AEAD tag AND `SHA-256(plaintext) == expected_plaintext_sha256` check. |
| Epoch downgrade attack by malicious server | Clients persist `min_known_epoch` locally and reject any envelope with `key_epoch < min_known_epoch`. |
| Silent truncation / rollback of peer logs | Clients persist `last_seen_seq` per peer; missing previously-seen items without a valid covering snapshot raise an explicit sync integrity error rather than silently rewinding state. |
| TLS MITM on home servers | HTTPS required by default; private certs verified via custom root CA or SPKI pin—never blanket TLS disable. |
| Relay storage/bandwidth abuse | `seton-relay` enforces `access_key` auth plus configurable per-item size, total mailbox quota, and request rate limits (`#100`). |

---

## 10. Traceability to Downstream Stories

| Story | Governing Sections in This Specification |
|---|---|
| `#97` HKDF & XChaCha20-Poly1305 in `seton-core` | §2, §4, §5.3, §5.4 |
| `#98` `Transport` trait, in-memory backend & conformance suite | §3, §6.3, §7 |
| `#99` WebDAV transport backend | §3, §5.2, §6.1, §6.2, §6.3, §7 |
| `#100` Seton relay server (`crates/seton-relay`) | §3, §5.3 (`access_key`), §6.3, §7, §9.3 |
| `#101` Encrypted snapshots, device acks & safe log trimming | §3.3, §3.4, §3.5, §3.7 |
| `#102` Rust sync client end-to-end | §1, §3, §4, §7 |
| `#103` Desktop server setup, pairing QR & status UI | §1, §5.1, §5.2, §6.1, §6.2 |
| `#104` Android sync via UniFFI & WorkManager | §1, §5.2, §5.3, §6.1, §6.2 |
| `#105` Android pairing screen & sync status UI | §5.1, §5.2, §6.1, §6.2 |
| `#106` Conflict resolution view | §3.2, §3.4 |
| `#107` Encrypted image sync on demand | §2 (`blob_id`), §3.6, §5.3, §5.4 |
| `#108` Recovery key, lost-device revocation & key rotation | §3.5, §3.7, §8.1, §8.2, §8.3 |
