# Seton for Android

Kotlin and Jetpack Compose, Android 10 to 16 (SDK 29–36).

![The Notes feed: Recent, Unreviewed, Recent in dark mode, and both empty states](docs/notes-feed.png)

![Empty list, a saved note, and the editor](docs/shell.png)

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
screenshots to `app/build/outputs/screenshots`.

## How it reaches seton-core

`NoteRepository` → `SetonCoreClient` → `SetonCoreBridge`

- `SetonCoreClient` owns the one core instance, opens it in `filesDir` on first
  use, and runs every call on `Dispatchers.IO`.
- `UniFfiCoreBridge` is the production `SetonCoreBridge` wired into `AppContainer`,
  delegating to the generated `crates/seton-mobile` UniFFI bindings.
- `LocalCoreBridge` remains available for Robolectric/JVM unit tests where the
  Android `.so` is not loaded (`TestSetonApplication`).

## Rules

- **No proprietary Google libraries.** Seton ships on F-Droid. The build fails if
  ML Kit, Play services or Firebase appears in any configuration.
- **No network before pairing.** The app has no `INTERNET` permission. Whoever
  adds sync adds the permission, and must keep `syncState()` answering from local
  state.
- **No committed `.so` files.** See [the NDK guide](../docs/android-ndk-build.md).
