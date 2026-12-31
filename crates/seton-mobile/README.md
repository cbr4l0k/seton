# Seton mobile bindings

Generate Kotlin from the host library at the workspace root on Linux. The
optional CLI feature keeps the generator out of Android builds.

```sh
cargo build -p seton-mobile
cargo run -p seton-mobile --features bindgen --bin uniffi-bindgen -- \
  generate --language kotlin --no-format --out-dir target/kotlin \
  target/debug/libseton_mobile.so
```

For Android use the [NDK toolchain](../../docs/android-ndk-build.md) with
`-p seton-mobile`. The mobile dependency disables the core desktop defaults.

Open one `MobileCore.startWithPaths(context.filesDir.absolutePath)` per
workspace. Run startup and `shutdown()` on an IO dispatcher. Await outstanding
operations before shutdown. Database methods are Kotlin suspend functions.

Pass a null note ID to create a note. To edit, pass the saved ID and the
complete context list. Core assigns stable context IDs and reuses them for
unchanged inputs. Use `ImageManaged` with the returned managed path to retain
an image. Search highlights use Kotlin string offsets with an exclusive end.

Deletion hides a note from live queries. Only `getNoteForSync` exposes the
tombstone and its original deletion time. Starting sync reports `UNPAIRED`
without launching a network client.

Use `extractInlineTags` for draft text and pass the bootstrap snapshot's
`knownTextContexts` and `textContextRelationships` to
`rankTextContextSuggestions`. Refresh the snapshot after edits. Use
`renameOrMergeTextContext` for explicit merges and `assignTags` with the
note's last observed `updatedAt` for review queue edits.

Calendar queries use local ISO dates (`YYYY-MM-DD`). Counts include both
endpoints and omit empty days. Day and review totals include matches outside
the returned page. Pass null to `listNotesByReview` for all live notes.

Image contexts expose `contentHash` as lowercase SHA-256 of the managed file.
It is null for non-images and unreadable files. A missing attachment leaves
the note readable. Review state is available as `reviewedAt` on sync records.
`triggerSync()` returns the current status without starting a transport.
