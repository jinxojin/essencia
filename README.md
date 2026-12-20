# Essencia Mobile

**Essencia Mobile** is a local-first, open-source capture, task, and sync client for Android inspired by Nothing's Essential Space. It runs **fully on-device** with local LLMs/Whisper and pairs directly with **Essencia Desktop** (`open-essential`, Rust + Iced) over encrypted P2P LAN sync — no account, no cloud, no telemetry.

> Independent project inspired by the design language of Nothing OS. Not affiliated with, endorsed by, or sponsored by Nothing Technology Ltd.
> License: **GPL-3.0-or-later**.

## Highlights

- **Fast capture anywhere:** Essential Key press patterns (single, double, triple, press-and-hold), volume-down shortcut, assistant action, Quick Settings tile, launcher shortcuts, share-sheet intake (`text/plain` & images), clipboard suggestions, and a **native system overlay composer** — screenshot/crop/voice over whatever is on screen, hosted in a `TYPE_ACCESSIBILITY_OVERLAY` window or the assistant's `TYPE_VOICE_INTERACTION` session with zero-copy in-memory bitmap handoff (ADR-0103; the standalone composer activity remains the fallback for tiles/widgets/share intents).
- **On-device local AI (Prompt v9c + 2-stage vision gate + dual engine):** Automatic foreground processing queue with atomic claim-before-inference, deterministic offline fallback when no model is installed, GGUF v2/v3 & `.litertlm` custom model import, an on-device **Engine check** benchmark that calibrates split decode/prefill thread counts per model config, and in-memory `SYSTEM_PROMPT` state-snapshot caching for `llama.cpp` (preserving KV cache and Qwen 3.5 recurrent state).
  - **Lite** and **Standard** curated model packs (`Qwen 3.5` + fp16 vision projector + `Whisper` ggml), plus opt-in experimental **LiteRT-LM** (`Gemma 4 E2B` with MTP speculative decoding).
  - Reasoning is **off by default** on mobile (configurable under *Settings → Local AI → Engine configuration (Advanced)* for Standard/Custom; always disabled for Lite).
- **Desktop-parity organization:** Four-tab swipeable shell (**For You**, **Library**, **Search**, **Settings**) with overdue/today/tomorrow/future task buckets, 30-minute opt-in task reminder alarms, FTS5 full-text search, collections, inline editing, Trash with 30-day retention & restore, and home-screen widgets.
- **Encrypted Peer Sync (`ESSA2:`):** Direct device-to-device `iroh` QUIC sync with mDNS LAN discovery, QR pairing (`ESSA2:`, legacy `ESSA1:` still decodes), vault-conflict resolution (merge or wipe), BLAKE3 content-addressed media blobs, synced image/audio/relay preferences, foreground `SyncService` with cancelable notification, and opt-in periodic background Wi-Fi sync (`JobScheduler`, persisted across reboot). Real phone↔desktop LAN pairing + sync convergence verified 2026-12-13 (108 captures / 37 tasks on the maintainer network).
- **Portable Backup & Self-Updater:** Export/import-merge folders containing Markdown notes, lossless `backup.json`, and optional `media/<hash>` sidecars; manual checksum-verified APK updates from GitHub Releases.

## On-Device Model Packs

Downloaded on demand from *Settings → Local AI* (with HTTP `Range` resume and SHA-256 verification):

| Pack | Text / Vision LLM | Vision Projector | Speech-to-Text | Reasoning |
| :--- | :--- | :--- | :--- | :--- |
| **Lite** | `Qwen3.5-0.8B-Q6_K.gguf` | `mmproj-Qwen3.5-0.8B-F16.gguf` | `ggml-base-q5_1.bin` | Always off |
| **Standard** | `Qwen3.5-2B-Q4_K_M.gguf` | `mmproj-Qwen3.5-2B-F16.gguf` | `ggml-small-q5_1.bin` | Off by default (opt-in) |

Custom `.gguf` LLMs, vision projectors, and Whisper `.bin` files can also be imported (GGUF v2/v3 headers probed).

*(For comparison, **Essencia Desktop** shares Lite and Standard and upgrades Quality to `Qwen3.5-4B-Q4_K_M.gguf` + `mmproj-Qwen3.5-4B-F16.gguf` + `ggml-large-v3-turbo-q8_0.bin`.)*

## Download & Install

Signed APKs are published on [GitHub Releases](https://github.com/jinxojin/essencia/releases) from tag-driven builds (ADR-0077). See `docs/DEVICE_VERIFICATION.md` for hardware-only verification items.

## Repository Layout

```text
Cargo.toml                     Rust workspace (crates/*)
crates/essencia-core/          Shared Rust core (UniFFI-exposed)
  src/ids.rs                   UUIDv7 entity ids, 16-hex device ids
  src/hlc.rs                   Hybrid logical clock
  src/domain.rs                Capture / Task / Event / Collection + tags
  src/crypto.rs                X25519 identity, vault key, ChaCha20-Poly1305
  src/sync.rs                  Append-only events, LWW conflict rules
  src/store.rs                 rusqlite schema + FTS5 (shared migrations)
  src/pairing.rs               ESSA2 QR pairing payload (ESSA1 decode retained)
  src/ffi/                     UniFFI boundary for Kotlin
  migrations/                  0001..0007 shared with desktop, 0008 sync
crates/essencia-transport/     Sealed-byte transports (iroh P2P, mDNS LAN, blobs)
crates/essencia-inference/     On-device AI (llama.cpp + whisper.cpp, Prompt v8c)
crates/essencia-mobile-ffi/    Android bridge cdylib (records, whisper_dlopen, inference, transport)
crates/essencia-whisper-ffi/   whisper.cpp facade cdylib (dlopened, ADR-0008)
android/                       Kotlin + Jetpack Compose shell
  app/src/main/java/dev/essencia/mobile/
    capture/                   Composer (overlay + activity hosts), OverlayComposeHost, AutoProcessQueue, VoiceRecorder, Share
    components/                Shared tokens, cards, TabSwipeContainer, Feedback
    essentialkey/              Accessibility gestures & system actions
    home/                      For You, CaptureProcessor, reminders, inspector
    library/                   Library grid, collections, Trash, VoiceMemoPlayer
    models/                    ModelCatalog, ModelDownloader, ModelsController, Import
    setup/                     Drill-down Settings pages (Appearance/Local AI/Capture/Storage/Sync/About)
    sync/                      AutoSync, SyncService, BackgroundSyncScheduler, QR pairing
    widget/                    Next Task & Capture Shortcuts widgets, app shortcuts
docs/                          Principles, architecture, sync protocol, ADR index
```

## Quickstart (Build from Source)

Prerequisites: **JDK 21**, **Android SDK** (`platforms;android-36`, `build-tools;36.0.0`, `ndk;28.2.13676358`, `cmake;3.22.1`), **Rust** (`rust-toolchain.toml` installs `stable` + Android targets), and `cargo-ndk`:

```sh
cargo install cargo-ndk --locked
export JAVA_HOME="$HOME/opt/jdk-21"           # or your system JDK 21
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"

cd android
./gradlew :app:assembleDebug -PessenciaAbis=arm64-v8a
```

Debug builds install side-by-side as **`dev.essencia.mobile.debug` (Essencia Dev)** alongside the signed release app (`dev.essencia.mobile`), so you can test local builds over ADB without uninstalling or wiping your daily data. See [`CONTRIBUTING.md`](CONTRIBUTING.md) for the full contributor guide and [`android/README.md`](android/README.md) for toolchain details and ADB commands.

## Verify

Rust workspace gates:

```sh
cargo fmt --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo test -p essencia-inference --features native-llama
```

Android gates (regenerates UniFFI Kotlin bindings automatically):

```sh
cd android
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug
```

Automated headless device capture testing (debug builds only — absent from release builds):

```sh
# Open Essencia Dev once so device identity exists, then:
python3 tools/device_bench/run_fixtures.py            # streams fixtures via run-as, broadcasts DEBUG_CAPTURE, prints scoreboard
python3 tools/device_bench/run_fixtures.py --suite litert  # LiteRT-LM suite (fixtures_litert.json, Gemma 4 E2B)
python3 tools/device_bench/run_fixtures.py --self-test  # offline assertion check, no device required
```

See [`tools/device_bench/README.md`](tools/device_bench/README.md) for fixture format, telemetry fields, and assertions.

Manual UniFFI binding generation (if inspecting generated Kotlin outside Gradle):

```sh
cargo build -p essencia-mobile-ffi
cargo run -p essencia-mobile-ffi --bin uniffi-bindgen -- generate \
  --library target/debug/libessencia_mobile.so \
  --language kotlin --out-dir /tmp/essencia-bindings
```

See [`CONTRIBUTING.md`](CONTRIBUTING.md) (compiling, PR checks, releases & signing), [`CHANGELOG.md`](CHANGELOG.md), [`SECURITY.md`](SECURITY.md), `TASKS.md` for milestone history, `docs/decisions/README.md` for ADRs, and `AGENTS.md` for repository conventions.
