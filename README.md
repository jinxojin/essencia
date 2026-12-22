<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/banner-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/banner-light.svg">
  <img alt="Essencia Mobile" src="docs/assets/banner-dark.svg" width="560">
</picture>

<h3>Capture screenshots, voice, text, and links. Run AI on-device.</h3>

<p>No account. No cloud. No telemetry. Free and open source under GPL-3.0.</p>

<p>
  <a href="https://github.com/jinxojin/essencia/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/jinxojin/essencia?style=flat-square&color=111111&labelColor=262626"></a>
  <a href="https://github.com/jinxojin/essencia/releases"><img alt="Android 12+ arm64" src="https://img.shields.io/badge/Android-12%2B%20arm64-111111?style=flat-square&labelColor=262626"></a>
  <a href="LICENSE"><img alt="License GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-111111?style=flat-square&labelColor=262626"></a>
  <a href="#connect-ai-agents-mcp"><img alt="MCP Ready" src="https://img.shields.io/badge/Local%20API-MCP%20%2B%20REST-D71921?style=flat-square&labelColor=262626"></a>
</p>

<p>
  <a href="#download--install"><strong>Download APK</strong></a> ·
  <a href="#what-essencia-does">Features</a> ·
  <a href="#on-device-models">Local Models</a> ·
  <a href="#connect-ai-agents-mcp">MCP Agents</a> ·
  <a href="#build-from-source">Build from Source</a>
</p>

</div>

> Independent open-source app inspired by Nothing OS. Nothing Technology Ltd does not endorse, sponsor, or build Essencia.

---

## Download & Install

1. Download the signed `arm64` APK from [GitHub Releases](https://github.com/jinxojin/essencia/releases/latest).
2. Install the APK on Android 12 or newer.
3. Follow the 4-step tour to pick a model pack, capture trigger, sync, and Local API.
4. Check for future updates inside **Settings > About**. Essencia checks the SHA-256 checksum before installing.

> **Track releases with Obtainium:** Add `https://github.com/jinxojin/essencia` in Obtainium to receive signed APK updates automatically.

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
| **Capture anywhere** | Trigger a system overlay over any app using Essential Key presses (Nothing phones), volume-down, Default Assistant, Quick Settings tile, widgets, or Android Share. Crop screenshots, add text, or hold to talk. |
| **On-device AI** | Extracts titles, summaries, tags, OCR text, and dated tasks completely offline. Runs `llama.cpp` + `whisper.cpp` or `LiteRT-LM` (GPU + MTP) with zero cloud calls. |
| **Hybrid Search & Ask Vault** | Searches titles, notes, transcripts, tags, captions, and links via FTS5. Add the optional multilingual embedding model for semantic search and 3-turn **Ask Vault** Q&A with tappable `[1]` source citations. |
| **Tasks & Collections** | Groups tasks into Overdue, Today, Tomorrow, and Upcoming with manual due dates (`TaskDueSheet`) and 30-minute reminders. Organize captures in manual or rule-based Collections and export clean Markdown. |
| **Encrypted P2P Sync** | Pair with **Essencia Desktop** (`open-essential`) or another phone via `ESSA2:` QR code. Syncs directly over encrypted `iroh` QUIC on LAN or Tailscale with no central server. |
| **Local API & MCP** | Expose your phone's vault to desktop AI agents (`OpenCode`, `Claude Code`, `Hermes`, `Antigravity`) over Streamable HTTP or REST. Read-only by default, with opt-in `write`, `update`, and `delete` scopes. |

---

## On-Device Models

Essencia downloads models on demand inside **Settings > Local Models** with HTTP `Range` resume and SHA-256 verification.

| Tier | Engine | Models | Recommended RAM | Best For |
| :--- | :--- | :--- | :--- | :--- |
| **Lite** | `llama.cpp` | `Qwen3.5-0.8B-Q6_K.gguf` + fp16 vision projector + Whisper base (~904 MB) | 6–8 GB | Fast setup, smaller download, older phones |
| **Standard** | `LiteRT-LM` (GPU + MTP) | `gemma-4-E2B-it.litertlm` + Whisper base (~2.4 GB) | 12 GB+ | Best OCR, summaries, and Ask Vault answers |
| **Semantic Search** *(optional)* | `llama.cpp` | `multilingual-e5-small-q8` (~132 MB, 384 dims) | Any | Cross-lingual semantic search and Ask Vault retrieval |

You can also import custom `.gguf`, `.litertlm`, and Whisper `.bin` files from device storage. Essencia selects the engine by file extension.

---

## Connect AI Agents (MCP)

Turn on **Settings > Local API** to connect external agents to your phone over USB (`adb forward tcp:8765 tcp:8765`), LAN, or Tailscale.

- **Read-only by default:** Exposes 8 MCP tools and REST `/v1/*` endpoints.
- **Explicit write scopes:** Turn on **write**, **update**, or **delete** in **Settings > Local API** to unlock up to 18 tools.
- **Authenticated only:** Every request checks `Authorization: Bearer <token>` and rejects cross-origin browser calls.

<details>
<summary><strong>Client config snippets (OpenCode, Claude Code, Hermes, Antigravity)</strong></summary>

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
- **Vault-key lifecycle (ADR-0107):** Android Keystore wraps your vault key on-device. Android backup and device transfer exclude it. Unpairing does not revoke a device key. Reinstalling requires pairing with another paired device to restore the vault key. Exports in `backup.json` contain captures only, not key backups.

Read [`SECURITY.md`](SECURITY.md) for the full threat model and reporting process.

---

## Companion App & Roadmap

- **Essencia Desktop** (`open-essential`, Rust + Iced): Pairs with Essencia Mobile over encrypted LAN or Tailscale sync and shares the same Rust core and database schema.
- **Planned post-1.0:** Self-hosted `essencia-node` encrypted mailbox for offline async sync, and long-form Meeting Mode transcription.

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

```text
Cargo.toml                     Rust workspace (crates/*)
crates/essencia-core/          Shared Rust core (SQLite, FTS5, crypto, sync, UniFFI)
crates/essencia-transport/     Sealed-byte transports (iroh P2P, mDNS LAN, blobs)
crates/essencia-inference/     On-device AI (llama.cpp + whisper.cpp, Prompt v9c)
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
```

---

## Documentation & Contributing

- [`CONTRIBUTING.md`](CONTRIBUTING.md) — build setup, PR checks, and release signing
- [`android/README.md`](android/README.md) — Android toolchain and ADB reference
- [`CHANGELOG.md`](CHANGELOG.md) — release history
- [`docs/DEVICE_VERIFICATION.md`](docs/DEVICE_VERIFICATION.md) — hardware test log
- [`docs/decisions/README.md`](docs/decisions/README.md) — architecture decision index
- [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) — open-source licenses and notices
