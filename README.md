# Essencia Mobile

**Essencia Mobile** is a local-first, open-source capture, task, and sync client for Android inspired by Nothing's Essential Space. It runs **fully on-device** with local LLMs and Whisper. It pairs directly with **Essencia Desktop** (`open-essential`, Rust + Iced) over encrypted P2P LAN sync. No account, no cloud, no telemetry.

> Independent project inspired by the design language of Nothing OS. Not affiliated with, endorsed by, or sponsored by Nothing Technology Ltd.
> License: **GPL-3.0-or-later**.

## Highlights

- **Fast capture anywhere:** Essential Key press patterns (single, double, triple, press-and-hold), volume-down shortcut, assistant action, Quick Settings tile, launcher shortcuts, and share-sheet intake (`text/plain` & images). Clipboard suggestions add a **native system overlay composer** for screenshot, crop, and voice over whatever is on screen. Essencia hosts it in a `TYPE_ACCESSIBILITY_OVERLAY` window or the assistant's `TYPE_VOICE_INTERACTION` session, with zero-copy in-memory bitmap handoff (ADR-0103). The standalone composer activity stays the fallback for tiles, widgets, and share intents.
- **On-device local AI (Prompt v9c + 2-stage vision gate + dual engine):** An automatic foreground processing queue claims each capture before inference. Essencia falls back offline when no model exists. It imports GGUF v2/v3 and `.litertlm` custom models. The on-device **Engine check** benchmark calibrates split decode and prefill thread counts per model config. In-memory `SYSTEM_PROMPT` state-snapshot caching keeps the `llama.cpp` KV cache and Qwen 3.5 recurrent state.
  - **Settings → Local Models** shows four cards. **Active model** offers two tiers. **Lite** runs `Qwen3.5-0.8B-Q6_K.gguf` with an fp16 vision projector on `llama.cpp`. **Recommended** runs `Gemma 4 E2B` `.litertlm` on **LiteRT-LM** with GPU + MTP speculative decoding. Any imported custom file joins the list. **Speech recognition** runs Whisper. **Engine check & diagnostics** and **Custom import & storage** (`.gguf`/`.litertlm`/`.bin`) route the engine by extension. `ModelCatalog` still defines the **Standard** 2B pack for Desktop parity, and Settings no longer shows it as a card.
  - Mobile turns reasoning **off by default**. Configure it under *Settings → Local Models → Engine check & diagnostics → Details* for custom models, and Lite always stays off.
- **Desktop-parity organization:** Four-tab swipeable shell (**For You**, **Library**, **Search**, **Settings**) with overdue, today, tomorrow, and future task buckets. Edit task due-date and time by hand (`TaskDueSheet`), and opt in to 30-minute reminder alarms. Search runs expanded FTS5 plus optional hybrid semantic search (`0009_local_search_index.sql`), with an opt-in `multilingual-e5-small-gguf` Q8_0 384-dim embedder and RRF ranking over the FTS5 fallback. **Ask Vault** answers from the Search dock as an ephemeral 3-turn streaming session with `[n]`/`[Tn]` source citations (ADR-0109). Collections stay manual or smart, show live counts, and support swipe rename/delete plus shared-core Markdown **Collection Share**. Inline editing, Trash with 30-day retention and restore, and home-screen widgets round out the shell.
- **Compact first-install onboarding (ADR-0108):** The four-step tour covers Local Models tier pick, Capture, Sync, and Local API. Skip any step, or reopen the tour under *Settings → About*.
- **Encrypted Peer Sync (`ESSA2:`):** Direct device-to-device `iroh` QUIC sync with mDNS LAN discovery. QR pairing accepts `ESSA2:` and still decodes legacy `ESSA1:`. Resolve vault conflicts by merge or delete. Media blobs stay BLAKE3 content-addressed, and image, audio, and relay settings sync too. The foreground `SyncService` shows a cancelable notification, and opt-in background Wi-Fi sync runs through `JobScheduler` across reboot. Essencia verified real phone↔desktop LAN pairing and sync convergence on 2026-12-13 (108 captures / 37 tasks on the maintainer network).
- **Local API for agents (ADR-0105 + ADR-0106):** `crates/essencia-local-api` serves an opt-in HTTP + MCP endpoint on-device from the phone (hyper, zero new dependencies). Read-only mode exposes REST `/v1/{health,stats,captures,tasks,collections,trash,search,blobs}` and MCP Streamable HTTP `POST /mcp` with eight read tools. Three opt-in Permissions scopes live in Settings → Local API: **write**, **update**, and **delete** (all default OFF). They unlock create, patch, restore, trash, and delete tools on both surfaces, up to 18 tools. Bearer-token auth returns structured `scope_disabled` denials, and Settings shows a copyable MCP endpoint URL. The endpoint stays loopback-only or reaches the LAN. Essencia live-verified it with an MCP agent over Tailscale and a 12/12 wireless ADB scope smoke test (see `docs/DEVICE_VERIFICATION.md`).
- **Portable Backup & Self-Updater:** Export an import-merge directory with Markdown notes, lossless `backup.json`, and optional `media/<hash>` sidecars. Manual APK updates from GitHub Releases check the checksum first.

> **Vault-key lifecycle (ADR-0107):** The vault key lives only in Android Keystore-wrapped on-device storage. Platform backup and device transfer exclude it. Unpairing does **not** revoke a device's key. A reinstall recovers the key only by re-pairing with a paired device. The `backup.json` export carries captures only, not key recovery. ADR-0107 proposes encrypted recovery export and rotation UX, and the maintainer has not approved it yet.

## On-Device Models (Settings → Local Models)

Essencia downloads models on demand from *Settings → Local Models*, with HTTP `Range` resume and SHA-256 verification:

| Tier / card | Text / Vision LLM | Vision Projector | Speech-to-Text | Reasoning |
| :--- | :--- | :--- | :--- | :--- |
| **Lite** (`llama.cpp`) | `Qwen3.5-0.8B-Q6_K.gguf` | `mmproj-Qwen3.5-0.8B-F16.gguf` | `ggml-base-q5_1.bin` | Always off |
| **Recommended** (`LiteRT-LM`, GPU + MTP) | `gemma-4-E2B-it.litertlm` (UI copy: best accuracy & OCR) | — | — | — |

You can import custom `.gguf` LLMs, vision projectors, Whisper `.bin`, and LiteRT-LM `.litertlm` files, and the tool probes GGUF v2/v3 headers. The engine routes by extension: `.gguf` goes to `llama.cpp`, `.litertlm` goes to `LiteRT-LM`. `ModelCatalog` still defines the **Standard** 2B pack (`Qwen3.5-2B-Q4_K_M.gguf` + `mmproj-Qwen3.5-2B-F16.gguf` + `ggml-small-q5_1.bin`) for Desktop parity, and Settings does not show it as a card.

*(For comparison, **Essencia Desktop** shares Lite and Standard and upgrades Quality to `Qwen3.5-4B-Q4_K_M.gguf` + `mmproj-Qwen3.5-4B-F16.gguf` + `ggml-large-v3-turbo-q8_0.bin`.)*

## Download & Install

Essencia publishes signed APKs on [GitHub Releases](https://github.com/jinxojin/essencia/releases) from tag-driven builds (ADR-0077). Read `docs/DEVICE_VERIFICATION.md` for hardware-only verification items.

**Android 13+ sideloading note:** Android locks Accessibility for any sideloaded APK, so Essential Key and volume shortcuts stay off. If the Accessibility row for Essencia appears grey, open **Settings → Apps → Essencia**, or tap **Open Essencia App info** in *Settings → Capture*. Then enable **Allow restricted settings** in the **⋮** menu or at the bottom of App info, and return to Accessibility settings. The unlock is one-time and survives updates.

<details>
<summary><strong>Connecting MCP clients to Local API (ADR-0105/0106)</strong></summary>

Copy the endpoint URL and bearer token from **Settings → Local API**, then send `Authorization: Bearer <token>` over Streamable HTTP. For `adb forward tcp:8765 tcp:8765`, use `http://127.0.0.1:8765/mcp`, or use your phone's LAN/Tailscale IP. The tool catalog follows the enabled Permissions scopes, read-only by default. The `write`, `update`, and `delete` toggles unlock create, patch, restore, trash, and delete tools:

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

Debug builds install side by side as **`dev.essencia.mobile.debug` (Essencia Dev)** next to the signed release app (`dev.essencia.mobile`). Test local builds over ADB without removing your daily data. Read [`CONTRIBUTING.md`](CONTRIBUTING.md) for the contributor guide and [`android/README.md`](android/README.md) for toolchain details and ADB commands.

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

Read [`tools/device_bench/README.md`](tools/device_bench/README.md) for fixture format, telemetry fields, and assertions.

Manual UniFFI binding generation (if inspecting generated Kotlin outside Gradle):

```sh
cargo build -p essencia-mobile-ffi
cargo run -p essencia-mobile-ffi --bin uniffi-bindgen -- generate \
  --library target/debug/libessencia_mobile.so \
  --language kotlin --out-dir /tmp/essencia-bindings
```

Read [`CONTRIBUTING.md`](CONTRIBUTING.md) (compiling, PR checks, releases & signing), [`CHANGELOG.md`](CHANGELOG.md), [`SECURITY.md`](SECURITY.md), `TASKS.md` for milestone history, `docs/decisions/README.md` for ADRs, and `AGENTS.md` for project conventions.