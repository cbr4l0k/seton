# Seton for Android

Kotlin and Jetpack Compose, Android 10 to 16 (SDK 29–36).

![Empty list, a saved note, and the editor](docs/shell.png)

## Build

You need JDK 21 and an Android SDK with platform 36. Point `ANDROID_HOME` at the
SDK, or set `sdk.dir` in `local.properties`.

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

The UI tests run on the JVM with Robolectric, on SDK 29 and 36, and write
screenshots to `app/build/outputs/screenshots`.

## How it reaches seton-core

`NoteRepository` → `SetonCoreClient` → `SetonCoreBridge`

- `SetonCoreClient` owns the one core instance, opens it in `filesDir` on first
  use, and runs every call on `Dispatchers.IO`.
- `SetonCoreBridge` is the interface the UniFFI bindings will implement.
- `LocalCoreBridge` fills in until then. It stores notes in SQLite and follows
  the core's rules for soft deletes and stable context IDs. It has no search.

To connect the real core (#62), implement `SetonCoreBridge` over the generated
bindings and pass its factory to `SetonCoreClient` in `AppContainer`. Then delete
`LocalCoreBridge` and its file, `local-bridge.sqlite`. Notes written with the
stand-in are not migrated.

## Rules

- **No proprietary Google libraries.** Seton ships on F-Droid. The build fails if
  ML Kit, Play services or Firebase appears in any configuration.
- **No network before pairing.** The app has no `INTERNET` permission. Whoever
  adds sync adds the permission, and must keep `syncState()` answering from local
  state.
- **No committed `.so` files.** See [the NDK guide](../docs/android-ndk-build.md).
