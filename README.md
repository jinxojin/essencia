# Essencia Mobile — GPLv3 companion & sync client

Essencia is a local-first, privacy-respecting alternative and companion to
Nothing's Essential Space. **Essencia Desktop** (Rust + Iced, in
`~/Projects/open-essential`) is the brain: it runs local AI (Gemma 4 E2B / Qwen
3.5, Whisper `large-v3-turbo`) and owns the workspace. **Essencia Mobile** is the
fast capture-and-sync client you carry.

This repository is the mobile team's home: the shared `essencia-core` crate, the
Android shell, and the sync transports.

License: **GPL-3.0-or-later** for the whole combined work. No affiliation with
Nothing Technology Ltd.

## Layout

```
Cargo.toml                     workspace (crates/*)
crates/essencia-core/          shared Rust core (uniffi-exposed)
  src/ids.rs                   UUIDv7 entity ids, 16-hex device ids
  src/hlc.rs                   hybrid logical clock
  src/domain.rs                Capture/Task/Event/Collection + tags
  src/crypto.rs                X25519 identity, vault key, ChaCha20-Poly1305
  src/sync.rs                  append-only events, LWW conflict rules
  src/store.rs                 rusqlite schema + FTS5 (shared .sql migrations)
  src/pairing.rs               ESSA1: QR pairing payload + fingerprint
  src/ffi.rs                   UniFFI boundary for Kotlin
  migrations/                  0001..0004 copied verbatim from desktop, 0005 sync
android/                       Kotlin + Compose shell (scaffolding milestone)
docs/                          architecture, sync protocol, ADRs
.agents/skills/                agent rules for this repo
```

## Status

- **M0 shared core — done and verified** (`cargo test`: 36 passed).
  Migrations, HLC, crypto envelopes, pairing QR, sealed event log, FTS5 search,
  and generated Kotlin bindings all exercised by tests.
- **M1 Android shell — scaffold only**: Gradle/Compose/capture entry points and
  the Essential Key remapper need an SDK/NDK install (none on this machine yet).
- **M2 transport**: `iroh` LAN/QUIC + self-hosted Essentia node (not built).

## Verify

```sh
cargo fmt --check
cargo check
cargo clippy --all-targets --all-features -- -D warnings
cargo test
cargo build --release
```

Binding generation (validated; `.so` is produced by the `cdylib` crate type):

```sh
cargo build
cargo run --bin uniffi-bindgen -- generate \
  --library target/debug/libessencia_core.so \
  --language kotlin --out-dir /tmp/essencia-bindings
```
