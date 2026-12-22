# Essencia Mobile

**Essencia Mobile** is a local-first, open-source capture, task, and sync client for Android inspired by Nothing's Essential Space. It runs **fully on-device** with local LLMs/Whisper and pairs directly with **Essencia Desktop** (`open-essential`, Rust + Iced) over encrypted P2P LAN sync — no account, no cloud, no telemetry.

> Independent project inspired by the design language of Nothing OS. Not affiliated with, endorsed by, or sponsored by Nothing Technology Ltd.
> License: **GPL-3.0-or-later**.

## Highlights

- **Fast capture anywhere:** Essential Key press patterns (single, double, triple, press-and-hold), volume-down shortcut, assistant action, Quick Settings tile, launcher shortcuts, share-sheet intake (`text/plain` & images), clipboard suggestions, and a **native system overlay composer** — screenshot/crop/voice over whatever is on screen, hosted in a `TYPE_ACCESSIBILITY_OVERLAY` window or the assistant's `TYPE_VOICE_INTERACTION` session with zero-copy in-memory bitmap handoff (ADR-0103; the standalone composer activity remains the fallback for tiles/widgets/share intents).
- **On-device local AI (Prompt v9c + 2-stage vision gate + dual engine):** Automatic foreground processing queue with atomic claim-before-inference, deterministic offline fallback when no model is installed, GGUF v2/v3 & `.litertlm` custom model import, an on-device **Engine check** benchmark that calibrates split decode/prefill thread counts per model config, and in-memory `SYSTEM_PROMPT` state-snapshot caching for `llama.cpp` (preserving KV cache and Qwen 3.5 recurrent state).
  - **Settings → Local Models** four cards: **Active model** tiers — **Lite** (`Qwen3.5-0.8B-Q6_K.gguf` + fp16 vision projector on `llama.cpp`) and **Recommended** (`Gemma 4 E2B` `.litertlm` on **LiteRT-LM**, GPU + MTP speculative decoding) plus any imported custom file — **Speech recognition** (Whisper), **Engine check & diagnostics**, and **Custom import & storage** (`.gguf`/`.litertlm`/`.bin`, engine routed automatically by extension). The **Standard** 2B pack definition remains in `ModelCatalog` for Desktop parity but is no longer a Settings card.
  - Reasoning is **off by default** on mobile (configurable under *Settings → Local Models → Engine check & diagnostics → Details* for custom models; always disabled for Lite).
- **Desktop-parity organization:** Four-tab swipeable shell (**For You**, **Library**, **Search**, **Settings**) with overdue/today/tomorrow/future task buckets, manual task due-date/time editing (`TaskDueSheet`), 30-minute opt-in task reminder alarms, **expanded FTS5 + optional hybrid semantic search** (`0009_local_search_index.sql`, opt-in `multilingual-e5-small-gguf` Q8_0 384-dim embedder, RRF ranking with FTS5 fallback), grounded **Ask Vault** Q&A from the Search dock (ephemeral 3-turn streaming session with `[n]`/`[Tn]` source citations, ADR-0109), collections (manual + smart, live counts, swipe rename/delete, and shared-core Markdown **Collection Share**), inline editing, Trash with 30-day retention & restore, and home-screen widgets.
- **Compact first-install onboarding (ADR-0108):** Four-step tour (Local Models tier pick → Capture → Sync → Local API) with step-by-step Skip and a revisit entry under *Settings → About*.
- **Encrypted Peer Sync (`ESSA2:`):** Direct device-to-device `iroh` QUIC sync with mDNS LAN discovery, QR pairing (`ESSA2:`, legacy `ESSA1:` still decodes), vault-conflict resolution (merge or wipe), BLAKE3 content-addressed media blobs, synced image/audio/relay preferences, foreground `SyncService` with cancelable notification, and opt-in periodic background Wi-Fi sync (`JobScheduler`, persisted across reboot). Real phone↔desktop LAN pairing + sync convergence verified 2026-12-13 (108 captures / 37 tasks on the maintainer network).
- **Local API for agents (ADR-0105 + ADR-0106):** an opt-in HTTP + MCP endpoint served on-device from the phone (`crates/essencia-local-api`, hyper, zero new dependencies) — read-only by default (REST `/v1/{health,stats,captures,tasks,collections,trash,search,blobs}` + MCP Streamable HTTP `POST /mcp`, eight read tools), with three opt-in Permissions scopes in Settings → Local API (**write** / **update** / **delete**, all default OFF) that unlock create/patch/restore/trash/delete tools on both surfaces (up to 18) — bearer-token auth, structured `scope_disabled` denials, and a copyable MCP endpoint URL. Loopback-only or reachable on the LAN; live-verified with an MCP agent over Tailscale and a 12/12 wireless ADB scope smoke test (see `docs/DEVICE_VERIFICATION.md`).
- **Portable Backup & Self-Updater:** Export/import-merge folders containing Markdown notes, lossless `backup.json`, and optional `media/<hash>` sidecars; manual checksum-verified APK updates from GitHub Releases.

> **Vault-key lifecycle (ADR-0107):** the vault key lives only in Android Keystore-wrapped on-device storage; platform backup and device transfer are fully excluded. Unpairing does **not** revoke a device's key, and a reinstall recovers the key only by re-pairing with a paired device. The `backup.json` export is records-only — not key recovery. Encrypted recovery export + rotation UX are proposed in ADR-0107 and pending maintainer approval.

## On-Device Models (Settings → Local Models)

Downloaded on demand from *Settings → Local Models* (with HTTP `Range` resume and SHA-256 verification):

| Tier / card | Text / Vision LLM | Vision Projector | Speech-to-Text | Reasoning |
| :--- | :--- | :--- | :--- | :--- |
| **Lite** (`llama.cpp`) | `Qwen3.5-0.8B-Q6_K.gguf` | `mmproj-Qwen3.5-0.8B-F16.gguf` | `ggml-base-q5_1.bin` | Always off |
| **Recommended** (`LiteRT-LM`, GPU + MTP) | `gemma-4-E2B-it.litertlm` (UI copy: best accuracy & OCR) | — | — | — |

Custom `.gguf` LLMs, vision projectors, Whisper `.bin`, and LiteRT-LM `.litertlm` files can also be imported (GGUF v2/v3 headers probed) — the engine routes automatically by extension: `.gguf` → `llama.cpp`, `.litertlm` → `LiteRT-LM`. The **Standard** 2B pack (`Qwen3.5-2B-Q4_K_M.gguf` + `mmproj-Qwen3.5-2B-F16.gguf` + `ggml-small-q5_1.bin`) remains defined in `ModelCatalog` for Desktop parity but is not a Settings card.

*(For comparison, **Essencia Desktop** shares Lite and Standard and upgrades Quality to `Qwen3.5-4B-Q4_K_M.gguf` + `mmproj-Qwen3.5-4B-F16.gguf` + `ggml-large-v3-turbo-q8_0.bin`.)*

## Download & Install

Signed APKs are published on [GitHub Releases](https://github.com/jinxojin/essencia/releases) from tag-driven builds (ADR-0077). See `docs/DEVICE_VERIFICATION.md` for hardware-only verification items.

**Android 13+ sideloading note:** Android locks Accessibility (needed for Essential Key and volume shortcuts) on any APK installed outside Google Play. If Essencia is greyed out in Accessibility settings, open **Settings → Apps → Essencia** (or tap **Open Essencia App info** in *Settings → Capture*), enable **Allow restricted settings** (in the **⋮** menu or at the bottom of App info), then return to Accessibility settings. This is a one-time unlock that persists across updates.

<details>
<summary><strong>Connecting MCP clients to Local API (ADR-0105/0106)</strong></summary>

Copy the endpoint URL (`http://127.0.0.1:8765/mcp` for `adb forward tcp:8765 tcp:8765`, or your phone's LAN/Tailscale IP) and bearer token from **Settings → Local API**, then send `Authorization: Bearer <token>` over Streamable HTTP. The tool catalog follows the enabled Permissions scopes (read-only by default; `write`/`update`/`delete` toggles unlock create/patch/restore/trash/delete tools):

- **OpenCode** (`opencode.json`):
  ```json
  { "mcp": { "servers": { "essencia": { "type": "remote", "url": "http://127.0.0.1:8765/mcp", "oauth": false, "headers": { "Authorization": "Bearer <token>" } } } } }
  ```
- **Hermes** (`~/.hermes/config.yaml`):
  ```yaml
  mcp_servers:
    essencia:
      url: "http://127.0.0.1:8765/mcp"
      headers:
        Authorization: "Bearer <token>"
  ```
- **Antigravity** (`mcp_config.json`):
  ```json
  { "mcpServers": { "essencia": { "serverUrl": "http://127.0.0.1:8765/mcp", "headers": { "Authorization": "Bearer <token>" } } } }
  ```
- **Claude Code** (`.mcp.json`):
  ```json
  { "mcpServers": { "essencia": { "type": "http", "url": "http://127.0.0.1:8765/mcp", "headers": { "Authorization": "Bearer <token>" } } } }
  ```

</details>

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
  migrations/                  0001..0007 shared with desktop, 0008 sync, 0009 local search index
crates/essencia-transport/     Sealed-byte transports (iroh P2P, mDNS LAN, blobs)
crates/essencia-inference/     On-device AI (llama.cpp + whisper.cpp, Prompt v8c)
crates/essencia-local-api/     Local HTTP + MCP endpoint (hyper, ADR-0105 + ADR-0106 scopes)
crates/essencia-mobile-ffi/    Android bridge cdylib (records, whisper_dlopen, inference, transport, LocalApiHandle)
crates/essencia-whisper-ffi/   whisper.cpp facade cdylib (dlopened, ADR-0008)
android/                       Kotlin + Jetpack Compose shell
  app/src/main/java/dev/essencia/mobile/
    capture/                   Composer (overlay + activity hosts), OverlayComposeHost, AutoProcessQueue, VoiceRecorder, Share
    components/                Shared tokens, cards, TabSwipeContainer, Feedback
    essentialkey/              Accessibility gestures & system actions
    home/                      For You, CaptureProcessor, LiteRtDriverHolder, clipboard capture, reminders
    library/                   Library grid, collections, Trash, VoiceMemoPlayer
    models/                    ModelCatalog, ModelDownloader, ModelsController, Import
    localapi/                  LocalApiService/Store/StateHolder (ADR-0105/0106)
    onboarding/                4-step first-install tour (ADR-0108)
    search/                    Hybrid/FTS5 search & grounded Ask Vault (ADR-0109)
    setup/                     Drill-down Settings pages (Appearance/Local Models/Capture/Storage/Sync/Local API/About)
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
