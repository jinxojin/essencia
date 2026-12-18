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
  src/pairing.rs               ESSA2: QR pairing payload (ESSA1 decode retained) + fingerprint
  src/ffi/                     UniFFI boundary for Kotlin (mod/identity/records/handle)
  migrations/                  0001..0007 copied verbatim from desktop, 0008 sync
crates/essencia-transport/     sealed-byte transports (iroh P2P, mDNS LAN, blobs)
crates/essencia-inference/     on-device AI (llama/whisper native, pure pipeline)
crates/essencia-mobile-ffi/    Android bridge cdylib (UniFFI TransportHandle)
crates/essencia-whisper-ffi/   whisper.cpp facade cdylib (dlopened, ADR-0008)
android/                       Kotlin + Compose shell (desktop-IA tabs, capture
                               accessibles, standalone composer, Settings)
docs/                          principles, architecture, sync protocol, ADRs
                               (index: docs/decisions/README.md)
.agents/skills/                agent rules for this repo
```

## Status

- **M0 shared core — done and verified** (`cargo test` + clippy green;
  see CI — counts rot in prose, so they are not restated here).
  Migrations, HLC, crypto envelopes, pairing QR, sealed event log, FTS5 search,
  and generated Kotlin bindings all exercised by tests.
- **Framework — adopted** (`docs/PRINCIPLES.md`, ADR-0003): P2P-first sync
  with optional self-hosted `essencia-node` mailbox; internet relay opt-in.
- **M1/M2 Android shell + capture accessibles — done**: desktop-IA shell
  (For You / Library / Search / Settings, ADR-0013), Keystore-wrapped
  persistent identity, share/tile/assistant intake, Essential Key /
  volume / power gestures opening the standalone screenshot composer
  (ADR-0039–0065), QR pairing UI (ADR-0007/0035), foreground sync
  service, and on-device AI processing (Lite/Standard packs, automatic
  foreground queue, ADR-0008/0010) — all exercised on a physical phone.
  Remaining: Vulkan A/B, thermal/battery validation.
- **M3 transport — in progress**: `EventBatch`/`Ack` framing, the
  role-symmetric `iroh` session, mDNS LAN discovery, and framed blob
  transfer are implemented and tested; desktop has adopted the shared
  core and shipped peer-sync ingress/UI (open-essential Phases A/B).
  LAN phone↔desktop sync verified on real hardware 2026-12-13;
  open: the self-hosted `essencia-node` mailbox (spec ADR
  pending) and beyond-LAN reachability.
- **Releases**: tag-driven release workflow (ADR-0077; signing needs
  the four `ESSENCIA_*` CI secrets, otherwise the APK is unsigned);
  physical-only verification rows live in
  `docs/DEVICE_VERIFICATION.md` (ADR-0078).

See `TASKS.md` for the milestone ledger and `docs/decisions/README.md`
for the ADR index.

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
cargo build -p essencia-mobile-ffi
cargo run -p essencia-mobile-ffi --bin uniffi-bindgen -- generate \
  --library target/debug/libessencia_mobile.so \
  --language kotlin --out-dir /tmp/essencia-bindings
```

(Android builds regenerate bindings automatically — debug builds install
side-by-side as `dev.essencia.mobile.debug` / **Essencia Dev** alongside the
signed release app; see `android/README.md` for device testing and the full gate.)
