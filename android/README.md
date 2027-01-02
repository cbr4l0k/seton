# Seton for Android

Kotlin and Jetpack Compose, Android 10 to 16 (SDK 29–36).

![The Notes feed: Recent, Unreviewed, Recent in dark mode, and both empty states](docs/notes-feed.png)

![A note: read mode, its attachments, edit mode, dark mode, and an image full screen](docs/note-editor.png)

![Quick-Capture over another app, in the dark and light themes](docs/quick-capture.png)

![What was captured, text being read from an image, and that text being corrected, in both themes](docs/quick-capture-chips.png)

![The most used tags, tags matching what is being typed, and related tags next to an attached one, in both themes](docs/quick-capture-tags.png)

![Search results with matches marked in text, quotes, links and tags, then narrowed by a tag, in both themes](docs/search.png)

![A month shaded by how many notes each day has, with one day's notes below, and a day without notes, in both themes](docs/calendar.png)

![Every tag with its note count and related tags, and one being renamed, in both themes](docs/tags.png)

![The Digital Assistant card above the notes, then Settings before and after Seton is the assistant, in both themes](docs/assistant-onboarding.png)

![The background guide open in the Digital assistant card, with battery use limited, then with no restrictions, in both themes](docs/assistant-background.png)

![The Media timestamps card in Settings, off with the restricted settings guide open, then enabled, in both themes](docs/media-session-settings.png)

![Pairing: asking for the camera, scanning, pasting a code, filling in a server by hand, and confirming a WebDAV server with its private certificate](docs/sync-pairing.png)

![Sync: the card in Settings, up to date, syncing, and a server that can't be reached with the error details open, in both themes](docs/sync-status.png)

## Build

You need JDK 21 and an Android SDK with platform 36. Point `ANDROID_HOME` at the
SDK, or set `sdk.dir` in `local.properties`.

```bash
./gradlew :app:assembleDebug
./gradlew :app:assembleDebug -Pseton.rustAbis=arm64-v8a,x86_64
./gradlew :app:testDebugUnitTest
```

`assembleDebug` compiles `crates/seton-mobile` from source with `cargo ndk --locked`
(defaulting to `arm64-v8a` for debug and `arm64-v8a,armeabi-v7a,x86_64` for release)
and generates Kotlin UniFFI bindings into `app/build/generated/source/uniffi`.

The UI tests run on the JVM with Robolectric, on SDK 29 and 36, and write
screenshots to `app/build/outputs/screenshots`. Tests of pairing call the real
seton-core, which `generateUniffiBindings` leaves in `target/debug` for this computer.

## How it reaches seton-core

`NoteRepository` → `SetonCoreClient` → `SetonCoreBridge`

- `SetonCoreClient` owns the one core instance, opens it in `filesDir` on first
  use, and runs every call on `Dispatchers.IO`.
- `UniFfiCoreBridge` is the production `SetonCoreBridge` wired into `AppContainer`,
  delegating to the generated `crates/seton-mobile` UniFFI bindings.
- `LocalCoreBridge` remains available for Robolectric/JVM unit tests where the
  Android `.so` is not loaded (`TestSetonApplication`).

## Quick-Capture

`QuickCaptureSheet` is the one capture UI. `SetonVoiceInteractionSession` and
`ShareCaptureActivity` each turn what they captured into a `CaptureDraft` and show
it. Nothing is written until the user taps Save: `saveCapture` is the only path to
storage, and it copies only the images the user kept.

Each `CaptureItem` is a card the user can keep, drop or, if it has a quote, edit.
`CaptureItem.Reading` holds the place of text that is still being recognized. Save
waits for it only while it is ticked.

`TagStrip` offers tags above the buttons. While the cursor is in a `#tag`, tapping
one completes it in the text. Otherwise, or if the tag has a space in it, tapping
attaches it as a chip. `saveCapture` stores attached and written tags together,
once each. The vocabulary is read once per sheet, and seton-core ranks it in memory.

## Digital assistant setup

`AssistantCard` sits above the notes in Recent until it is dismissed, and
`AssistantSetup` is always in Settings. New settings go in `SettingsScreen` as cards,
with `SetupCard` for anything turned on in Android's settings and `SetupGuide` for steps
that only some phones need.

- **`AssistantStatus` asks whether Seton's voice interaction service is active.** That is
  what lets it see the screen. Both screens ask again on `ON_RESUME`.
- **Opening Android's settings tries three screens,** from assistant settings to the main
  page, since some phones leave out the specific ones.
- **Dismissing the card is stored in `SharedPreferences`,** not with the notes.
- **The background guide is only in Settings.** Xiaomi phones, and some others, freeze Seton
  seconds after it is left, and then the assistant can't open. `BatteryOptimizationStatus`
  asks whether the battery limits are lifted, again on `ON_RESUME`. Nothing says whether
  autostart is on, so the guide always lists it.
- **Never add `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.** The guide opens App info instead.

## Media timestamps

`MediaSessionSetup` is a card in Settings and nowhere else. Capture works without it and
never asks for it.

- **`MediaSessionStatus` asks whether `SetonMediaTokenService` has notification access.**
  Android requires that to say what is playing. The service reads no notifications. The
  screen asks again on `ON_RESUME`.
- **The restricted settings guide is shown only while this is off.** Android 13 and later
  can block notification access for a sideloaded APK until the user allows it in App info.

## Sync

`SyncSetup` is the card in Settings, `SyncScreen` shows how sync is going, and `PairScreen`
pairs or changes the server. All of them go through `SyncManager`.

- **The pairing code is `seton-sync://v1?…`,** defined in
  [the mailbox spec](../docs/sync-mailbox-spec.md) §5.1. The QR code and the pasted code
  are the same text, and only seton-core reads it. `PairingForm` checks what is typed.
- **Nothing is contacted until the user confirms the server.** `SyncScreen` then runs the
  first sync, so a wrong address or password shows at once.
- **The camera is asked for by a button,** and pairing works without it. CameraX supplies
  the frames and ZXing reads them in memory.
- **A new address drops the old server's password, certificate and fingerprint.** Each has
  to be entered again, so none of them reaches or vouches for another server.
- **A different server or mailbox starts over.** The core keeps its place in one mailbox, so
  `SyncManager.pair` resets that, keeps the notes, and lets the next sync merge them.
- **The form is never in saved instance state,** since it holds the sync key. If Android
  closes Seton while pairing, the user starts again.

## Search

`SearchViewModel` waits 120 ms after a key, then cancels any search still running.
Tapping a tag or clearing the field doesn't wait.

- **Highlights are UTF-16 offsets.** seton-core counts UTF-8 bytes and
  `seton-mobile` converts them. `HighlightedText.annotated` still cuts spans to the
  text and never splits an emoji, since Compose crashes on a span that doesn't fit.
- **seton-core returns its best 24 matches and can't filter them by tag.**
  `UniFfiCoreBridge` filters them itself. If the page was full, it adds the tags to
  the query first, so that tagged notes aren't cut off.
- **Matches in quotes are marked in Kotlin.** seton-core finds them but doesn't say
  where. `SearchWords` follows the same rules as the FTS5 index, and is also how
  `LocalCoreBridge` searches.

## Calendar

- **Days come from seton-core.** A note belongs to the day it was created on in the
  phone's time zone, and editing it later doesn't move it. `UniFfiCoreBridge` passes
  plain dates. `LocalCoreBridge` does the same grouping with `java.time`.
- **Shades have fixed steps:** 0, 1, 2–3, 4–7 and 8 or more notes, as in `density` in
  seton-core, so a shade means the same in every month.
- **Changing the month keeps the chosen day** and its notes. Today changes both.
- **seton-core lists at most 200 notes for a day.** The header says so when it cuts.

## Tags

- **Counts come from stored tags,** the ones seton-core can rename and delete. A tag no
  note has any more stays in the list, without notes, until it is deleted.
- **Renaming never merges.** seton-core can merge a tag into an existing one, but that
  can't be undone, so a taken name is an error in the dialog.
- **`#tags` written in a note's text stay as they are.** Renaming and deleting change only
  the tags attached to notes.
- **Tapping a tag opens a search of its own,** apart from the Search tab, so Back returns
  to the list and the tab keeps its search.

## Rules

- **No proprietary Google libraries.** Seton ships on F-Droid. The build fails if
  ML Kit, Play services or Firebase appears in any configuration.
- **No network before pairing.** `INTERNET` is only for sync, and `syncState()` must keep
  answering from local state. `PrePairingNetworkGuardTest` checks this.
- **No unsaved captures on disk.** A dismissed draft or screenshot leaves nothing behind.
- **No committed `.so` files.** See [the NDK guide](../docs/android-ndk-build.md).
