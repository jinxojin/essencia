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
  migrations/                  0001..0007 copied verbatim from desktop, 0008 sync
android/                       Kotlin + Compose shell (not yet created — M1)
docs/                          principles, architecture, sync protocol, ADRs
.agents/skills/                agent rules for this repo
```

## Status

- **M0 shared core — done and verified** (`cargo test` + clippy green;
  see CI — counts rot in prose, so they are not restated here).
  Migrations, HLC, crypto envelopes, pairing QR, sealed event log, FTS5 search,
  and generated Kotlin bindings all exercised by tests.
- **Framework — adopted** (`docs/PRINCIPLES.md`, ADR-0003): P2P-first sync
  with optional self-hosted `essencia-node` mailbox; internet relay opt-in.
- **M1 Android shell — scaffold builds**: `android/` exists (Gradle 8.13 /
  AGP 8.13.2 / Kotlin 2.2.20, SDK 36, NDK r28c, rustup + cargo-ndk);
  debug+release APKs assemble with the Rust core for arm64-v8a/x86_64.
  In-memory proof-of-path activity only — persistent identity, capture
  entry points, pairing, and sync sessions are next (see `android/README.md`).
- **M3 transport — in progress**: `EventBatch`/`Ack` framing and the
  role-symmetric `iroh` session are implemented and tested behind the
  `iroh` feature; LAN discovery, blob frames, and the node are not built.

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
