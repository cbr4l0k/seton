# Android NDK Cross-Compilation for `seton-core`

`crates/seton-core` cross-compiles from source for Android ABIs using `cargo-ndk` and the Android NDK LLVM toolchain, with bundled SQLite 3 and FTS5 enabled via `sqlx` (`libsqlite3-sys/bundled`).

No prebuilt `.so` binaries are committed to this repository; Android builds always compile `seton-core` from source.

## Tested Toolchain Versions

- **Rust**: `1.95+` (verified with `rustc 1.100.1`)
- **Android NDK**: `28.2.13676358` (NDK r28c LTS, with 16 KB page alignment support)
- **Android API level**: `26` (Android 8.0+)
- **`cargo-ndk`**: `4.1.2`

## Prerequisites

### 1. Install Rust Android targets

```bash
rustup target add \
  aarch64-linux-android \
  armv7-linux-androideabi \
  x86_64-linux-android
```

### 2. Install Android NDK (`28.2.13676358`)

Using the Android SDK CLI (`sdkmanager` or `android sdk`):

```bash
# Android CLI cmdline-tools (1.1+)
sdkmanager "ndk/28.2.13676358"

# Classic sdkmanager
sdkmanager "ndk;28.2.13676358"
```

Export `ANDROID_NDK_HOME` so `cargo-ndk` picks the pinned NDK version:

```bash
export ANDROID_NDK_HOME="$HOME/Android/Sdk/ndk/28.2.13676358"
```

### 3. Install `cargo-ndk`

```bash
cargo install cargo-ndk --locked
```

## Building `seton-core` for Android

For Android builds, disable desktop default features (`url-title-worker` / `reqwest`):

```bash
cargo ndk \
  -t arm64-v8a \
  -t armeabi-v7a \
  -t x86_64 \
  -P 26 \
  build -p seton-core --no-default-features
```

With the `sync-net` feature enabled:

```bash
cargo ndk \
  -t arm64-v8a \
  -t armeabi-v7a \
  -t x86_64 \
  -P 26 \
  build -p seton-core --no-default-features --features sync-net
```

> **Note (`cargo-ndk` v4)**: `-P 26` (`--platform 26`) sets the Android API level for `cargo-ndk`, while `-p seton-core` after `build` is forwarded to Cargo.

### Building without `cargo-ndk` (manual linker configuration)

If invoking `cargo build --target <triple>` directly (for example in custom CI or F-Droid recipes), point `cc` and Cargo at the NDK LLVM toolchain (`$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin`):

```bash
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"

# Example: aarch64-linux-android (API 26)
export CC_aarch64_linux_android="$TOOLCHAIN/aarch64-linux-android26-clang"
export AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android26-clang"

cargo build --target aarch64-linux-android -p seton-core --no-default-features
```

Use `armv7a-linux-androideabi26-clang` for `armv7-linux-androideabi` and `x86_64-linux-android26-clang` for `x86_64-linux-android`.

## Runtime Paths on Android

`crates/seton-core` does not depend on the desktop `dirs` crate on `target_os = "android"`. Android callers must pass the app-private `Context.filesDir` explicitly via `AppPaths::from_root(&files_dir)` (or set `SETON_DATA_DIR` for CLI/test harnesses). Calling `AppPaths::resolve_default()` without `SETON_DATA_DIR` returns an explicit runtime error on Android.

## Bundled SQLite + FTS5 Verification

`sqlx` enables `sqlx-sqlite/bundled` -> `libsqlite3-sys/bundled`, which compiles SQLite 3 from source with:

- `-DSQLITE_ENABLE_FTS5` (full-text search)
- `-DSQLITE_TEMP_STORE=3` (in-memory temp store on Android, avoiding `/tmp` assumptions)

### Inspect compiled Android artifacts

Verify FTS5 symbols and compile options in the cross-compiled `libsqlite3.a` archives:

```bash
LLVM_NM="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"

for target in aarch64-linux-android armv7-linux-androideabi x86_64-linux-android; do
  lib=$(find "target/$target/debug/build" -name "libsqlite3.a" | head -n 1)
  echo "=== $target ==="
  "$LLVM_NM" --defined-only "$lib" | grep -E 'sqlite3Fts5Init'
  strings "$lib" | grep -E '^ENABLE_FTS5$|^TEMP_STORE=' | sort -u
done
```

Expected output per target includes `sqlite3Fts5Init`, `ENABLE_FTS5`, and `TEMP_STORE=3`.

### On-device / emulator smoke test

With an Android device or emulator connected via `adb`, you can compile and run the `bundled_sqlite_enables_fts5` test binary on-device:

```bash
cargo ndk -t arm64-v8a -P 26 test -p seton-core --no-default-features --no-run --lib
```

Push the resulting test executable from `target/aarch64-linux-android/debug/deps/seton_core-*` to `/data/local/tmp/` with `adb push` and run it via `adb shell /data/local/tmp/<test-bin> bundled_sqlite_enables_fts5`.
