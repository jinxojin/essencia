# Contributing to Essencia Mobile

Thanks for helping build Essencia Mobile — a local-first, GPL-3.0-or-later Android capture, on-device AI, and encrypted P2P sync client.

## Where things live

Essencia Mobile shares one core with Essencia Desktop. Read this map before
you change a shared contract.

### Rust crates (`crates/`)

| Crate | Role |
| --- | --- |
| `essencia-core` | Pure domain, HLC, crypto, sync, and the SQLite schema. |
| `essencia-transport` | Sealed-byte transport: iroh relay and LAN discovery. |
| `essencia-inference` | Prompts, pipeline, postprocess, WAV, and native engines. |
| `essencia-local-api` | Local HTTP and MCP endpoint (Local API). |
| `essencia-mobile-ffi` | Android bridge cdylib (UniFFI). |
| `essencia-whisper-ffi` | whisper.cpp facade cdylib. |

### Android packages (`android/app/src/main/java/dev/essencia/mobile/`)

| Package | Role |
| --- | --- |
| `EssenciaActivity.kt`, `ScaffoldScreen.kt` | Thin host, workspace-open, and tab shell. |
| `onboarding/` | First-install onboarding flow (ADR-0108). |
| `home/` | ForYou home tab and capture processing. |
| `library/` | Library list and capture inspector. |
| `search/` | Search results. |
| `capture/` | Quick settings tile, share sheet, and voice recorder. |
| `models/` | Model packs, downloader, and registry. |
| `pairing/` | QR show/scan and fingerprint confirm. |
| `settings/` | Settings menu and sub-screens. |
| `localapi/` | Local API service and state. |
| `identity/` | Keystore device identity and vault cipher. |
| `assistant/` | Voice interaction service. |
| `trash/` | Trash restore and delete permanently. |
| `sync/` | Foreground sync service. |
| `essentialkey/` | Accessibility service and Shizuku gate. |
| `widget/` | Home-screen widgets. |
| `update/` | Self-update checker. |
| `theme/`, `components/` | Design tokens and Compose primitives. |

## Good first contributions and ADR-first changes

Start with a small, clear task. Good first contributions:

- Fix a typo, a label, or a doc sentence.
- Add or correct a test.
- Improve a comment or a `README.md` section.
- Fix a lint or compiler warning.

These changes need an accepted ADR in `docs/decisions/` first:

- Any new Cargo or Gradle dependency.
- A new shared contract, migration, prompt, or model preset.
- A change to `essencia-core`, `essencia-transport`, or the sync protocol.
- A new permission, background behaviour, or transport.

Read `AGENTS.md` and the relevant ADR before you start. Keep the slice small.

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

Run the host gate first. It covers Rust, tokens, and copy:

```sh
scripts/release-gate.sh --host
python3 scripts/check-ste100-docs.py
```

`scripts/release-gate.sh --host` runs the cargo checks, `gen_tokens.py --check`,
and the STE100 copy linter. It skips the token check when the desktop
checkout is absent (see below). The pull request template lists the same
gates.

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
python3 tools/device_bench/run_fixtures.py --suite tape     # transcript-fed tape suite (fixtures_tape.json)
python3 tools/device_bench/run_fixtures.py --self-test  # offline assertion self-test (no device required)
```

The harness starts at `DebugCaptureReceiver`, and the foreground `DebugCaptureService` runs each case strictly in order. Both live strictly under `android/app/src/debug/`, and release builds never compile them.

Each run calls the real `CaptureProcessor.resolveSelection` pipeline through the top-level `engineForModelFile` helper. llama.cpp runs go through `TransportHandle.processAndApplyCapture`. `.litertlm` bundles use `processAndApplyCaptureWithDriver` with the process-scoped `LiteRtDriverHolder.acquire` driver. That driver comes from `CaptureProcessor`, never a second engine instance.

The harness writes atomic JSON results under the app-owned `<filesDir>/debug_harness/results/`. `run-as` transfers each file as raw binary with `engine`/`model` metadata. It reads real telemetry with `lastDebugRunTelemetry()`, including `prefix_cache_source`: `ram`, `disk`, or `miss`. LiteRT rows report `n/a`. The harness deletes its temporary capture and blobs afterward, so test sweeps leave your Library clean.

### Contributing without a Nothing Phone or a sibling checkout

You do not need a Nothing Phone to build or test most changes. The
debug build runs on any Android device or emulator. Hardware-only checks need
a physical device. These cover Essential Key gestures, microphone, camera
torch, and LAN discovery. See `docs/DEVICE_VERIFICATION.md`.

`python3 scripts/gen_tokens.py --check` reads the desktop sibling checkout at
`../essencia-desktop/design/TOKENS.toml`. The check fails when that file is
missing. CI and `scripts/release-gate.sh --host` skip the check cleanly when
the file is missing and `ESSENCIA_DESKTOP_REPO` is unset. Point the script at
another copy with `ESSENCIA_DESKTOP_REPO` or `--input` if you keep the
desktop repo elsewhere.

## Conventions & Architecture Guardrails

- **Cross-repo parity:** Essencia Mobile and **Essencia Desktop** (`essencia-desktop`) share `essencia-core`, the sync wire protocol, extraction prompts, and design tokens. Migrations `0001..0007` are byte copies of the desktop files. Never edit them. `0008_sync_columns.sql` adds sync columns. `0009_local_search_index.sql` builds a local-only search index. Add a new numbered migration for schema changes, and call out any shared contract or prompt change in your PR description.
- **No warning suppression:** Fix lint and compiler warnings directly rather than adding `@Suppress` or `#[allow(...)]`.
- **Minimal dependencies:** Do not add new Cargo or Gradle dependencies without discussing the trade-off first.
- **Commits:** Use concise Conventional Commits (`feat(...)`, `fix(...)`, `refactor(...)`, `test(...)`, `docs(...)`, `build(...)`). Keep changes focused and exclude generated/local artifacts (`dist/`, `__pycache__/`, `.keystore`).
- **Agent rules:** See [`AGENTS.md`](AGENTS.md) for the full architecture map and coding rules.

## Releasing & Signing (Maintainers)

Essencia releases follow tags through [`.github/workflows/release.yml`](.github/workflows/release.yml):

1. **Versioning:** Releases on the `0.x` line increment the patch/minor digit (`v0.6.3`, `v0.6.4`, …). CI computes:
   ```text
   versionCode = 10000 + MAJOR * 10000 + MINOR * 100 + PATCH
   ```
   This keeps codes strictly ahead of the historical `v1.0.0` (`10000`). Pre-release suffixes (e.g., `v0.7.0-rc.1`) publish as GitHub prereleases.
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