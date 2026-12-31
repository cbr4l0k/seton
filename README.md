# Seton

> [!NOTE]
> Seton is under active development — features and behavior may change.

A fast, local-first desktop note-taking app built with Rust and [GPUI](https://www.gpui.rs/). Capture thoughts without worrying about folders, attach context (tags, links, images), and find everything later with full-text search, a concept graph, and a calendar view.

*(Yes, `SETON` is `NOTES` backwards.)*

## Highlights

- **Local-first storage** — SQLite + FTS5 full-text search, stored locally on your machine.
- **Rich contexts** — attach tags, URLs (with background title fetching), and images to any note.
- **Markdown & math** — write in Markdown and toggle read mode (`Ctrl/⌘+E`) with syntax-highlighted code blocks and LaTeX math.
- **Multiple views** — instant search, tag co-occurrence graph, calendar density grid, and Markdown export.
- **Agents do the filing** — a local MCP server lets agents (Claude Code, Codex, T3 Code…) read your notes, tag them and mark them reviewed, so you can just write.
- **Quick-capture overlay** — run `seton capture` (great on a global shortcut) to jot down a note from anywhere.

## Installation

### 1. Prerequisites

Install **Rust 1.95+** via [rustup](https://rustup.rs/):

```bash
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh
rustup update stable
```

#### System dependencies

<details open>
<summary><strong>Ubuntu / Debian</strong> (tested on Ubuntu 26.04.1 LTS)</summary>

```bash
sudo apt update
sudo apt install build-essential pkg-config libfontconfig1-dev libxkbcommon-dev libxkbcommon-x11-dev
```

</details>

<details>
<summary><strong>Fedora</strong></summary>

```bash
sudo dnf install gcc pkgconf-pkg-config fontconfig-devel libxkbcommon-devel libxkbcommon-x11-devel
```

</details>

<details>
<summary><strong>Arch Linux</strong></summary>

```bash
sudo pacman -S base-devel pkgconf fontconfig libxkbcommon libxkbcommon-x11
```

</details>

<details>
<summary><strong>macOS</strong></summary>

```bash
xcode-select --install
```

</details>

### 2. Install Seton

#### Option A — Install directly with Cargo (recommended)

```bash
cargo install --git https://github.com/cbr4l0k/seton seton
```

This installs the `seton` binary into `~/.cargo/bin`.

#### Option B — Build from source

```bash
git clone https://github.com/cbr4l0k/seton.git
cd seton
cargo build --release
```

Then install the binary onto your `PATH` (for example `~/.local/bin`):

```bash
mkdir -p "$HOME/.local/bin"
cp target/release/seton "$HOME/.local/bin/seton"
```

*(Alternatively, run `cargo install --path crates/seton` from the repo root.)*

### 3. Linux Desktop Entry (Optional)

To launch Seton from your desktop app launcher (e.g. pressing the Super/Win key):

```bash
mkdir -p "$HOME/.local/share/applications"

cat > "$HOME/.local/share/applications/seton.desktop" <<EOF
[Desktop Entry]
Version=1.0
Type=Application
Name=Seton
GenericName=Note Taking Application
Comment=Your personal notes
Exec=$(command -v seton || echo "$HOME/.local/bin/seton")
Icon=accessories-text-editor
Terminal=false
Categories=Office;Utility;
StartupNotify=true
EOF

chmod 644 "$HOME/.local/share/applications/seton.desktop"
```

## Usage

```bash
seton                  # Open or focus the main window
seton capture          # Toggle the floating quick-capture overlay
seton capture --close  # Force-close the capture overlay (even if UI is unresponsive)
seton mcp              # Local MCP server for agents (started by them, not by hand)
seton --help           # Show all CLI flags
```

### Essential Shortcuts

| Shortcut | Action |
| --- | --- |
| `Ctrl/⌘ + Enter` | Save note and start a new one |
| `Ctrl/⌘ + S` | Save note in place |
| `Ctrl/⌘ + N` | New note |
| `Ctrl/⌘ + K` | Search notes |
| `Ctrl/⌘ + T` | Add a tag or link |
| `Ctrl/⌘ + M` | Show or hide the margin (links, images, related notes, tags) |
| `Ctrl/⌘ + E` | Toggle Markdown read mode (`Enter` to edit) |
| `Ctrl/⌘ + G` | Toggle concept graph |
| `Ctrl/⌘ + D` | Toggle calendar |
| `Ctrl/⌘ + ,` | Open settings |

### Data Directory

Seton stores its database and images in your OS data directory (`com.seton.thoughtinbox`). Override it with `SETON_DATA_DIR`.

## Letting Agents Tag Your Notes

New and edited notes are *unreviewed*. An agent can read them with their context, assign tags and mark them reviewed; the notes list has an **Unreviewed** filter so you can see what is left. You can still tag by hand with `#tag` in the text or `Ctrl/⌘ + T`.

`seton mcp` is a local [MCP](https://modelcontextprotocol.io) server. The agent starts it itself and talks to it over stdin/stdout, so nothing listens on the network. It works whether or not Seton is open. Register it once:

```bash
claude mcp add --scope user seton -- seton mcp   # Claude Code
codex mcp add seton -- seton mcp                 # Codex
```

In T3 Code, or any other app that runs local (stdio) MCP servers, add a server with the command `seton` and the argument `mcp`. Many apps take it as JSON:

```json
{ "mcpServers": { "seton": { "command": "seton", "args": ["mcp"] } } }
```

If the app can't find `seton`, use the full path shown in Settings → Agents.

Then ask, for example: *"Tag my unreviewed Seton notes. Reuse existing tags where they fit."*

Agents can only add tags and mark notes reviewed. They cannot create, edit or delete notes. The notes an agent reads are sent to that agent's model provider.

## Linking Highlights

Highlight text in Zen, Firefox, Chrome, or Zotero, then run `seton capture`. Seton attaches the passage as a quote with a link that reopens the source at that spot.

### Setup

Install Seton first, then run the setup script from a clone of this repo (Linux only, needs `python3`):

```bash
integrations/install.sh              # or pass a path: integrations/install.sh /path/to/seton
```

It packages the add-ons into `~/.local/share/seton-integrations/` (or under `$XDG_DATA_HOME`) and registers Seton with your browsers for the current user.

Next, install the add-on in each app you use:

- **Zen** — The add-on is not signed by Mozilla. In `about:config`, set `xpinstall.signatures.required` to `false`. Then paste `file:///home/<you>/.local/share/seton-integrations/seton-capture.xpi` into the address bar and accept the prompt. This turns the signature check off for every extension in that profile. Alternatively, have Mozilla sign the file as unlisted ("On your own") at [addons.mozilla.org/developers](https://addons.mozilla.org/developers/).
- **Firefox** — Regular Firefox release builds ignore that setting, so they need the signed file. Only Zen was tested, not Firefox.
- **Chrome** — Go to `chrome://extensions`, turn on Developer mode, click **Load unpacked**, and pick the `chrome` folder in `seton-integrations`.
- **Zotero** — Go to **Tools > Plugins**, click the gear icon, choose **Install Plugin From File**, and pick `seton-zotero.xpi`.

### Use

Highlight text, trigger `seton capture`, write, and save. Open the link in the note to go back to that spot.

In a browser's PDF viewer, and in Zen for local `file://` pages, only the page is linked, not the passage.

## Development

```bash
cargo run -p seton
cargo test
```

See [docs/gpui-architecture.md](docs/gpui-architecture.md) for the crate layout and UI architecture, and [docs/android-ndk-build.md](docs/android-ndk-build.md) for Android NDK cross-compilation instructions.
