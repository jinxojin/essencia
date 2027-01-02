<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/banner-light.svg">
  <img alt="Essencia Mobile" src="docs/assets/banner-dark.svg" width="560">
</picture>

<h3>Capture screenshots, voice, text, and links. Run AI on-device.</h3>

<p>Built-in Essential Key remapper for captures, flashlight, sound mode, camera, Do not disturb, and any app.</p>

<p>No account. No Essencia cloud. No telemetry. Free and open source under GPL-3.0.</p>

<p>
  <a href="https://github.com/jinxojin/essencia/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/jinxojin/essencia?style=flat-square&color=111111&labelColor=262626"></a>
  <a href="https://github.com/jinxojin/essencia/releases"><img alt="Android 12+ arm64" src="https://img.shields.io/badge/Android-12%2B%20arm64-111111?style=flat-square&labelColor=262626"></a>
  <a href="LICENSE"><img alt="License GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-111111?style=flat-square&labelColor=262626"></a>
  <a href="#connect-ai-agents-mcp"><img alt="MCP Ready" src="https://img.shields.io/badge/Local%20API-MCP%20%2B%20REST-D71921?style=flat-square&labelColor=262626"></a>
  <a href="#support"><img alt="Bitcoin tip jar" src="https://img.shields.io/badge/Bitcoin-tip%20jar-FFD400?style=flat-square&labelColor=262626"></a>
</p>

<p>
  <a href="#download--install"><strong>Download APK</strong></a> ·
  <a href="#essential-key-remapper">Essential Key</a> ·
  <a href="#what-essencia-does">Features</a> ·
  <a href="#on-device-models">Local Models</a> ·
  <a href="#connect-ai-agents-mcp">MCP Agents</a> ·
  <a href="#build-from-source">Build from Source</a> ·
  <a href="#support">Support</a>
</p>

</div>

> Independent open-source app inspired by Nothing OS. Nothing Technology Ltd does not endorse, sponsor, or build Essencia.

## Demo

https://github.com/user-attachments/assets/5aa2899c-41d5-477a-9758-1a23a5e366b6

<sub>32-second 1080p 60fps demo · <a href="https://github.com/jinxojin/essencia/releases/download/v0.7.0/essencia-demo-16x9.mp4">Download MP4 (3.7 MB)</a></sub>

## Screenshots

Four core screens. Captures stay on your phone by default.

| Composer | For You | Ask Vault | Local Models |
| :---: | :---: | :---: | :---: |
| <img src="docs/assets/screen-composer.png" width="100%" alt="Capture composer with screenshot and text"> | <img src="docs/assets/screen-foryou.png" width="100%" alt="For You task list with Today and Upcoming tasks"> | <img src="docs/assets/screen-ask.png" width="100%" alt="Ask Vault answer with numbered source citations"> | <img src="docs/assets/screen-models.png" width="100%" alt="Local Models settings with semantic search status"> |

---

## Download & Install

1. Download the signed `arm64` APK from [GitHub Releases](https://github.com/jinxojin/essencia/releases/latest).
2. Install the APK on Android 12 or newer.
3. Follow the 4-step tour to pick a model pack, capture trigger, sync, and Local API.
4. Check for future updates inside **Settings > About**. Essencia checks the SHA-256 checksum before installing.

<p>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22dev.essencia.mobile%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjinxojin%2Fessencia%22%2C%22author%22%3A%22jinxojin%22%2C%22name%22%3A%22Essencia%22%7D"><img alt="Get it on Obtainium" src="https://img.shields.io/badge/Obtainium-1--click%20import-111111?style=flat-square&labelColor=262626"></a>
</p>

### If Google Play Services blocks the APK

Some devices restrict direct APK installs downloaded from a browser through Google Play Services or Play Protect.

**Recommended: Install with Obtainium**

1. Install [Obtainium](https://github.com/ImranR98/Obtainium) on your phone.
2. Tap the [1-click Obtainium import link](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22dev.essencia.mobile%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjinxojin%2Fessencia%22%2C%22author%22%3A%22jinxojin%22%2C%22name%22%3A%22Essencia%22%7D). If the link does not open Obtainium, add `https://github.com/jinxojin/essencia` manually.
3. Download and install the signed APK from Obtainium.
4. Use Obtainium to receive signed APK updates automatically.

If Play Protect still shows a warning dialog, tap **More details**, then tap **Install anyway**. You can also verify the release SHA-256 checksum and install with `adb install essencia.apk`.

<details>
<summary><strong>Android 13+ sideloading note (Essential Key &amp; volume shortcut)</strong></summary>

Android locks Accessibility for sideloaded APKs, so Essential Key and volume shortcuts start off.

1. Open **Settings > Apps > Essencia**, or tap **Open Essencia App info** in *Settings > Capture*.
2. Open the **⋮** menu (or scroll to the bottom) and turn on **Allow restricted settings**.
3. Return to Accessibility settings and turn on Essencia.

You unlock this once. Future updates keep the permission.

</details>

---

## What Essencia Does

| Capability | How It Works |
| :--- | :--- |
| **Capture anywhere** | Open a capture overlay over any app with the Essential Key (Nothing phones), volume-down, Default Assistant, Quick Settings tile, widgets, or Android Share. Crop screenshots, add text, or hold to talk. |
| **Essential Key remapper** | Remap single, hold, double, and triple presses to captures or system shortcuts. Toggle flashlight, cycle sound mode, toggle Do not disturb, open the camera, or open any app. |
| **Tape Mode & Voice ID** | Capture long audio with crash-safe 5-second flushes and `[MM:SS]` markers. Import external audio files as Tapes, adjust playback from `1x` to `2x`, tap transcript lines to seek, and export `.md`, `.srt`, or `.txt`. On-device AI classifies meetings, lectures, interviews, or general notes. Optional offline speaker separation labels speakers and matches enrolled voices. |
| **On-device AI & Reprocess** | Extracts titles, summaries, tags, OCR text, and dated tasks on-device by default. Runs `llama.cpp` + `whisper.cpp` or `LiteRT-LM` (GPU + MTP). Opt-in custom endpoints work too. Tap **Reprocess** with one-time overrides inside any completed capture. |
| **Hybrid Search & Ask** | Searches titles, notes, transcripts, tags, captions, and links via FTS5. Add the optional embedding model for semantic search and **Ask Vault** Q&A. Open the **Ask** tab inside any Tape for speaker-cited answers that seek playback. |
| **Tasks & Collections** | Groups tasks into Overdue, Today, Tomorrow, Future, No date, and Past with manual due dates and 30-minute reminders. Organize captures in collections and export Markdown. |
| **Encrypted P2P Sync & Backup** | Pair with [Essencia Desktop](https://github.com/jinxojin/essencia-desktop) or another phone via `ESSA2:` QR code over encrypted `iroh` QUIC. Sync captures, tasks, Voice ID profiles, and Tape speaker turns directly on your LAN. Export, restore, or rotate a passphrase-protected `.essencia-key` vault backup in **Settings > Sync**. |
| **Local API & MCP** | Expose your phone's vault to desktop AI agents (`OpenCode`, `Claude Code`, `Codex`, `ChatGPT`, `Pi`, `Hermes`, `Antigravity`) over Streamable HTTP or REST. Read-only by default, with opt-in `write`, `update`, and `delete` scopes. |

---

## Essential Key Remapper

On Nothing phones, Essencia includes a built-in Essential Key remapper in **Settings > Capture**. Assign any press pattern to a capture action or a system shortcut with no capture.

<p align="center"><img src="docs/assets/screen-essential-key.png" width="300" alt="Essential Key remapper settings screen"></p>

On non-Nothing phones, trigger captures with Volume-down, Default Assistant, the Quick Settings tile, or homescreen widgets.

| Press pattern | Default action | Works without disabling Nothing apps |
| :--- | :--- | :--- |
| **Single press** | Screenshot + text | No (optional ADB step in **Settings > Capture**) |
| **Press and hold** | Screenshot + voice | Yes |
| **Double press** | Open Essencia | Yes |
| **Triple press** | None | Yes |

**Available shortcut actions:**

- **Flashlight:** Toggle the camera torch.
- **Sound mode:** Cycle normal, vibrate, and silent.
- **Do not disturb:** Toggle Do not disturb.
- **Camera:** Open the camera app.
- **Open app:** Pick any installed app to launch.
- **Screenshot + text / voice:** Open the composer with a screenshot.
- **Start tape:** Open Tape Mode and start capturing long audio.
- **Open Essencia:** Jump straight to the app.
- **Assistant:** Follow your configured Default Assistant action (single press only).
- **None:** Ignore the press silently.

Changes apply immediately. You do not need an extra remapper app.

---

## On-Device Models

Essencia downloads models on demand inside **Settings > Local Models** with HTTP `Range` resume and SHA-256 verification.

| Tier | Engine | Models | Recommended RAM | Best For |
| :--- | :--- | :--- | :--- | :--- |
| **Lite** | `llama.cpp` | `Qwen3.5-0.8B-Q6_K.gguf` + fp16 vision projector + Whisper base (~904 MB) | 6–8 GB | Fast setup, smaller download, older phones |
| **Standard** | `LiteRT-LM` (GPU + MTP) | `gemma-4-E2B-it.litertlm` + Whisper base (~2.4 GB) | 12 GB+ | Best OCR, summaries, and Ask Vault answers |
| **Semantic Search** *(optional)* | `llama.cpp` | `multilingual-e5-small-q8` (~132 MB, 384 dims) | Any | Cross-lingual semantic search and Ask Vault retrieval |

You can also import custom `.gguf`, `.litertlm`, and Whisper `.bin` files from device storage. Essencia selects the engine by file extension.

**Speaker models** in **Settings > Local Models** download the built-in Pyannote 3.0 + WeSpeaker ONNX pair, or accept custom `.onnx` segmentation and embedding files. A custom embedding model must output 256-dim vectors. Custom mode falls back to the built-in file for a slot that has no custom file.

Open a capture and tap **Stop processing** to cancel a capture in the queue or still in process. Essencia removes the capture from the queue, stops the engine, and leaves the capture unprocessed. Essencia writes nothing for a cancelled run.

Tag a capture **tape** for a long recording. Essencia transcribes the audio window by window and summarizes the transcript chunk by chunk (Map-Reduce). Your `[MM:SS]` time markers stay in the body. The transcript saves in its own field. Tap **Tape** in the Library filter row to see your tape captures. Captures tagged **meeting** in an older release also appear under **Tape**. The floating button starts a new one, or opens the live session: pause, resume, and add `[MM:SS]` markers while the recording runs. Save keeps your markers; the transcript lands in its own field. If the process dies mid-recording, Essencia offers to save the draft when you reopen the app. Tap a `[MM:SS]` marker in the inspector to jump the player to that moment. Four fast entries start a tape without opening the Library. They are the Tape Quick Settings tile, the Tape homescreen widget, the Essential Key tape gesture, and the long-press tape shortcut. The widget Stop button saves the capture and deletes the draft. The capture composer's voice mode shows a **Tape Mode** pill above the dock. Tap it and Essencia moves the current recording into the tape session without losing a word.

---

## Connect AI Agents (MCP)

Turn on **Settings > Local API** to connect external agents to your phone over USB (`adb forward tcp:8765 tcp:8765`), LAN, or Tailscale.

- **Read-only by default:** Exposes 8 MCP tools and REST `/v1/*` endpoints.
- **Explicit write scopes:** Turn on **write**, **update**, or **delete** in **Settings > Local API** to unlock up to 18 tools.
- **Authenticated only:** Every request checks `Authorization: Bearer <token>` and rejects cross-origin browser calls.
- **LAN uses plain HTTP:** Devices on the network can read the token and vault responses, even in read-only mode. Essencia accepts only local network addresses in LAN mode. Use trusted Wi-Fi or Tailscale only.

<details>
<summary><strong>Client config snippets (OpenCode, Claude Code, Codex, ChatGPT, Pi, Hermes, Antigravity)</strong></summary> <!-- ste100-ignore: external MCP client name -->

Copy the endpoint URL and bearer token from **Settings > Local API**. Replace `127.0.0.1` with your phone's Tailscale or LAN IP if you do not use `adb forward`.

**OpenCode** (`opencode.json`):

```json
{
  "mcp": {
    "servers": {
      "essencia": {
        "type": "remote",
        "url": "http://127.0.0.1:8765/mcp",
        "oauth": false,
        "headers": { "Authorization": "Bearer <token>" }
      }
    }
  }
}
```

**Claude Code** (`.mcp.json`):

```json
{
  "mcpServers": {
    "essencia": {
      "type": "http",
      "url": "http://127.0.0.1:8765/mcp",
      "headers": { "Authorization": "Bearer <token>" }
    }
  }
}
```

**Pi** (`~/.pi/agent/mcp.json`):

```json
{
  "mcpServers": {
    "essencia": {
      "url": "http://127.0.0.1:8765/mcp",
      "headers": { "Authorization": "Bearer <token>" }
    }
  }
}
```

You can also run:

```sh
pi mcp add essencia --url http://127.0.0.1:8765/mcp --bearer-token-env-var ESSENCIA_TOKEN
```

**Codex** (`~/.codex/config.toml`), with `export ESSENCIA_TOKEN="<token>"`:

```toml
[mcp_servers.essencia]
url = "http://127.0.0.1:8765/mcp"
bearer_token_env_var = "ESSENCIA_TOKEN"
```

**ChatGPT** (Web and Desktop Developer Mode): <!-- ste100-ignore: external MCP client name -->

ChatGPT custom MCP connectors require a remote HTTPS URL and OAuth (or no authentication). They cannot send a static bearer header to `127.0.0.1`. Expose Essencia through an HTTPS reverse proxy or OAuth-to-bearer shim (for example, Tailscale Funnel with an OAuth proxy that forwards `Authorization: Bearer <token>`). Then add your HTTPS `/mcp` URL under **Settings > Connectors > Add custom MCP server** (Developer Mode). <!-- ste100-ignore: external MCP client name -->

**Hermes** (`~/.hermes/config.yaml`):

```yaml
mcp_servers:
  essencia:
    url: "http://127.0.0.1:8765/mcp"
    headers:
      Authorization: "Bearer <token>"
```

**Antigravity** (`mcp_config.json`):

```json
{
  "mcpServers": {
    "essencia": {
      "serverUrl": "http://127.0.0.1:8765/mcp",
      "headers": { "Authorization": "Bearer <token>" }
    }
  }
}
```

</details>

---

## Privacy & Vault Security

- **Local-first storage:** Captures, tasks, transcripts, and embeddings stay in your phone's local SQLite vault.
- **Portable exports:** Export a directory with Markdown notes, lossless `backup.json`, and optional `media/<hash>` files anytime.
- **Trash protection:** Moved captures stay in Trash for 30 days so you can restore them before permanent deletion.
- **Vault key (ADR-0107, ADR-0110):** Android Keystore wraps your vault key on-device. Android backup and device transfer exclude it. Unpairing does not revoke a device key. Reinstalling requires pairing with another paired device to restore the vault key. You can also export a sealed `.essencia-key` recovery file behind a passphrase from Settings > Sync. Restore the file on a fresh install or from Settings > Sync. Rotation creates a new vault key. Paired devices must pair again. Essencia never logs or copies the passphrase. Exports in `backup.json` contain captures only. The key never enters `backup.json`.
- **Opt-in custom endpoint:** AI runs on-device by default. You can set a custom OpenAI-compatible endpoint instead. Essencia then sends each capture it processes to that endpoint. Screenshots go too when vision is on. Ask Vault sends its question and matching capture text too. A public provider sees that content if you set one. Essencia has no cloud of its own.

Read [`SECURITY.md`](SECURITY.md) for the full threat model and reporting process.

---

## Companion App & Roadmap

- **[Essencia Desktop](https://github.com/jinxojin/essencia-desktop)** (Rust + Iced): Pairs with Essencia Mobile over encrypted LAN or Tailscale sync. It shares the same Rust core and database schema.
- **Planned post-1.0:** Self-hosted `essencia-node` encrypted mailbox for offline async sync.

---

## Build from Source

Prerequisites: **JDK 21**, **Android SDK** (`platforms;android-36`, `build-tools;36.0.0`, `ndk;28.2.13676358`, `cmake;3.22.1`), **Rust** (`rust-toolchain.toml`), and `cargo-ndk`.

```sh
cargo install cargo-ndk --locked
export JAVA_HOME="$HOME/opt/jdk-21"
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"

cd android
./gradlew :app:assembleDebug -PessenciaAbis=arm64-v8a
```

Debug builds install side by side as **`dev.essencia.mobile.debug` (Essencia Dev)** next to the signed release app (`dev.essencia.mobile`).

<details>
<summary><strong>Workspace tree &amp; host/device checks</strong></summary>

```text
Cargo.toml                     Rust workspace (crates/*)
crates/essencia-core/          Shared Rust core (SQLite, FTS5, crypto, sync, UniFFI)
crates/essencia-transport/     Sealed-byte transports (iroh P2P, mDNS LAN, blobs)
crates/essencia-inference/     On-device AI (llama.cpp + whisper.cpp, Prompt v9)
crates/essencia-local-api/     Local HTTP + MCP server (hyper, ADR-0105/0106 scopes)
crates/essencia-mobile-ffi/    Android cdylib bridge
crates/essencia-whisper-ffi/   dlopen whisper.cpp facade
android/                       Kotlin + Jetpack Compose app
docs/                          Principles, architecture, sync protocol, ADR index
scripts/                       Release gate, ADB smoke, STE100 linter, token generator
tools/device_bench/            Headless ADB fixture benchmark suite (debug builds)
```

**Host & device checks:**

```sh
scripts/release-gate.sh --host
python3 scripts/check-ste100-docs.py
python3 tools/device_bench/run_fixtures.py            # llama.cpp suite (debug build)
python3 tools/device_bench/run_fixtures.py --suite litert
python3 tools/device_bench/run_fixtures.py --suite tape   # transcript-fed Map-Reduce suite
```

</details>

---

## Documentation & Contributing

- [`CONTRIBUTING.md`](CONTRIBUTING.md) — build setup, PR checks, and release signing
- [`android/README.md`](android/README.md) — Android toolchain and ADB reference
- [`CHANGELOG.md`](CHANGELOG.md) — release history
- [`docs/DEVICE_VERIFICATION.md`](docs/DEVICE_VERIFICATION.md) — hardware test log
- [`docs/decisions/README.md`](docs/decisions/README.md) — architecture decision index
- [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) — open-source licenses and notices

---

## Support

Essencia is free and open source with no ads, accounts, or paid features. If you find it useful and want to support development voluntarily, you can buy me a coffee on [Ko-fi](https://ko-fi.com/essencia) or send a Bitcoin tip.

> [!TIP]
> Bitcoin (on-chain) tip jar — copy the address exactly:

```text
bc1qzl5k6fcvt8ddu87gcuz34vhrfs0yzym0mnxhqf
```
