# Contributing to Essencia Mobile

Thanks for helping build Essencia Mobile — a local-first, GPL-3.0-or-later Android capture, on-device AI, and encrypted P2P sync client.

## Quickstart: Compiling From Source

### 1. Prerequisites

Install the JDK and Android SDK under your home directory, and you need no `sudo`.

- **JDK 21** (Temurin 21 recommended; matches CI)
- **Android SDK** (`platform-tools`, `platforms;android-36`, `build-tools;36.0.0`, `ndk;28.2.13676358`, `cmake;3.22.1`)
- **Rust** via `rustup` — `rust-toolchain.toml` automatically installs `stable`, `rustfmt`, `clippy`, and the `aarch64-linux-android` + `x86_64-linux-android` targets (MSRV `1.94`, edition `2024`)
- **`cargo-ndk`**:
  ```sh
  cargo install cargo-ndk --locked
  ```

### 2. Environment Variables

```sh
export JAVA_HOME="$HOME/opt/jdk-21"                  # or your system JDK 21 path
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
export PATH="$HOME/.cargo/bin:$PATH"
```

### 3. Build & Install on a Device

Debug builds install side by side as **`dev.essencia.mobile.debug` (Essencia Dev)** next to the signed release app (`dev.essencia.mobile`). Testing local changes never overwrites your daily workspace.

```sh
cd android
./gradlew :app:assembleDebug                         # arm64-v8a + x86_64
# Fast single-ABI build for physical phones (matches CI):
./gradlew :app:assembleDebug -PessenciaAbis=arm64-v8a
# Install over USB or wireless ADB:
./gradlew :app:installDebug -PessenciaAbis=arm64-v8a
```

Gradle cross-compiles `essencia-mobile-ffi` / `essencia-whisper-ffi` with `cargo-ndk`, and it regenerates the UniFFI Kotlin bindings.

## Required Verification Gates

Run all relevant gates before opening a pull request.

### Rust Workspace

```sh
cargo fmt --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo test -p essencia-inference --features native-llama
cargo test -p essencia-transport --features iroh
cargo test -p essencia-transport --features lan-discovery
cargo test -p essencia-core --no-default-features
```

*(Note: `essencia-core --no-default-features` keeps the shared core buildable by Essencia Desktop without SQLite/UniFFI dependencies.)*

### Android Shell

```sh
cd android
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug
```

If an intentional UI change alters Paparazzi screenshot goldens, re-record them and inspect the image diffs before committing. <!-- ste100-ignore: Paparazzi task name recordPaparazziDebug -->

```sh
cd android
./gradlew :app:recordPaparazziDebug
```

For hardware-only behaviors (Essential Key gestures, microphone, camera torch, LAN discovery, thermal/battery), see [`docs/DEVICE_VERIFICATION.md`](docs/DEVICE_VERIFICATION.md).

### Automated On-Device Capture Testing (Debug Only)

Use the debug-only headless `adb` capture harness to test real on-device inference without tapping the phone ([`tools/device_bench/README.md`](tools/device_bench/README.md)). It covers Stage 1 vision-gate verdicts, Whisper seeding, and cross-capture leakage. It also checks `SYSTEM_PROMPT` prefix-cache hits in RAM and in the disk tier that survives `am force-stop`.

```sh
# Install the debug build and open Essencia Dev once (initializes device identity):
python3 tools/device_bench/run_fixtures.py              # llama.cpp suite (fixtures.json) + Markdown scoreboard
python3 tools/device_bench/run_fixtures.py --suite litert  # LiteRT-LM suite (fixtures_litert.json, Gemma 4 E2B)
python3 tools/device_bench/run_fixtures.py --self-test  # offline assertion self-test (no device required)
```

The harness starts at `DebugCaptureReceiver`, and the foreground `DebugCaptureService` runs each case strictly in order. Both live strictly under `android/app/src/debug/`, and release builds never compile them.

Each run calls the real `CaptureProcessor.resolveSelection` pipeline through the top-level `engineForModelFile` helper. llama.cpp runs go through `TransportHandle.processAndApplyCapture`. `.litertlm` bundles use `processAndApplyCaptureWithDriver` with the process-scoped `LiteRtDriverHolder.acquire` driver. That driver comes from `CaptureProcessor`, never a second engine instance.

The harness writes atomic JSON results under the app-owned `<filesDir>/debug_harness/results/`. `run-as` transfers each file as raw binary with `engine`/`model` metadata. It reads real telemetry with `lastDebugRunTelemetry()`, including `prefix_cache_source`: `ram`, `disk`, or `miss`. LiteRT rows report `n/a`. The harness deletes its temporary capture and blobs afterward, so test sweeps leave your Library clean.

## Conventions & Architecture Guardrails

- **Cross-repo parity:** Essencia Mobile and **Essencia Desktop** (`open-essential`) share `essencia-core`, `migrations/0001..0007`, the sync wire protocol, extraction prompts, and design tokens. Never edit `0001..0007` migrations — add new numbered migrations instead — and call out any shared contract or prompt change in your PR description.
- **No warning suppression:** Fix lint and compiler warnings directly rather than adding `@Suppress` or `#[allow(...)]`.
- **Minimal dependencies:** Do not add new Cargo or Gradle dependencies without discussing the trade-off first.
- **Commits:** Use concise Conventional Commits (`feat(...)`, `fix(...)`, `refactor(...)`, `test(...)`, `docs(...)`, `build(...)`). Keep changes focused and exclude generated/local artifacts (`dist/`, `__pycache__/`, `.keystore`).
- **Agent rules:** See [`AGENTS.md`](AGENTS.md) for the full architecture map and coding rules.

## Releasing & Signing (Maintainers)

Essencia releases follow tags through [`.github/workflows/release.yml`](.github/workflows/release.yml):

1. **Versioning:** Releases on the `0.x` line increment the patch/minor digit (`v0.3.1`, `v0.3.2`, …). CI computes:
   ```text
   versionCode = 10000 + MAJOR * 10000 + MINOR * 100 + PATCH
   ```
   This keeps codes strictly ahead of the historical `v1.0.0` (`10000`). Pre-release suffixes (e.g., `v0.4.0-rc.1`) publish as GitHub prereleases.
2. **Signing secrets:** Configure all four GitHub Actions secrets to produce signed release APKs:
   - `ESSENCIA_KEYSTORE_BASE64`
   - `ESSENCIA_KEY_ALIAS`
   - `ESSENCIA_STORE_PASSWORD`
   - `ESSENCIA_KEY_PASSWORD`
   
   On forks without secrets, the workflow still builds and publishes an unsigned release APK, so packaging changes stay testable.
3. **Update `CHANGELOG.md`**, then create and push an **annotated tag** with `--cleanup=verbatim` (otherwise Git strips `###` Markdown heading lines):
   ```sh
   git tag -a --cleanup=verbatim vX.Y.Z -m "Release vX.Y.Z

   ### Features
   - ...

   ### Bug Fixes
   - ..."
   git push origin master vX.Y.Z
   ```
   The release workflow reads the annotated tag body directly into the GitHub Release notes.

## License

Contributing to Essencia Mobile means your contributions carry **GPL-3.0-or-later** (see [`LICENSE`](LICENSE)).