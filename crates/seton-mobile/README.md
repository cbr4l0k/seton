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
