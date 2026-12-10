---
name: essencia-mobile
description: Use when working in the Essencia mobile repo or on essencia-core: sync schema, HLC, crypto envelopes, UniFFI, Android capture. Pairs with the desktop's essential-design skill.
---

# Essencia Mobile — agent skill

This skill is loaded for any work in `~/Projects/essencia-mobile` (shared Rust
core, Android shell, transports). It is the mobile half of the two-repo brain:
the desktop repo's `AGENTS.md` and `.agents/skills/essential-design/` still
apply for product identity and visual language.

## Triggers

- Editing anything under `crates/essencia-core/`.
- Changing `migrations/*.sql`, the sync wire format, HLC, or crypto.
- Adding UniFFI exports or Kotlin interop.
- Working on Android capture entry points, the Essential Key remapper, or the
  pairing/sync UI.
- Reviewing whether a change would break desktop compatibility.

## Hard rules

1. **Schema is desktop-owned.** `migrations/0001..0004` are byte copies; re-copy
   from `~/Projects/open-essential/migrations/` instead of editing. New sync
   needs a new additive migration (`0006_...`), never a rewrite of 0005.
2. **Wire format is frozen at v1.** Changing a field means a version bump in
   `docs/SYNC_PROTOCOL.md` and a new envelope version, with a test that old
   envelopes still open.
3. **Ciphertext only on the wire.** No transport, relay, node, log line, or
   error message may contain plaintext entity data or key material. Errors are
   secret-free strings.
4. **HLC is the only order.** No `ORDER BY created_at` for merge decisions, no
   wall-clock arithmetic for conflicts, no hard deletes of synced rows.
5. **FFI is plain data.** `src/ffi.rs` exports strings/bytes/records; no
   rusqlite types, no panics on user input, every error is `CoreError`.
6. **Capture never waits on AI.** The phone enqueues; desktop infers. On-device
   inference is strictly optional and never a prerequisite.
7. **No telemetry, no cloud SDK, no `allowBackup`.** This is a privacy product;
   a dependency that phones home fails review regardless of convenience.
8. **Battery honesty.** No polling loops, no alarms without user intent, and a
   sync session is visible and cancellable.
9. **Mobile UI mirrors the desktop tokens.** Monochrome surface tiers, red only
   as a signal, radius ≤ 8dp on cards/panels, one dot-matrix texture per screen,
   no shadows/gradients/glassmorphism, no hardcoded hex in composables.
10. **Validate before claiming done:** `cargo fmt --check`, `cargo check`,
    `cargo clippy --all-targets --all-features -- -D warnings`, `cargo test`,
    `cargo build --release`; Android `./gradlew lintDebug testDebugUnitTest` when
    an SDK is installed. Do not claim an Android build you did not run — this
    machine currently has no SDK/NDK.

## Reference index

- `docs/SYNC_PROTOCOL.md` — the normative wire format (identity, pairing, event
  log, conflict rule, batches, transports, media).
- `docs/ARCHITECTURE.md` — crate graph, module import table, storage rationale.
- `docs/decisions/0001-shared-core-and-storage.md` — why one core, two engines,
  transport outside.
- `../open-essential/AGENTS.md` — desktop rules, layer graph, validation gate.
- `../open-essential/.agents/skills/essential-design/` — visual language
  (tokens, components, hard don'ts) to mirror in Compose.

## Known environment gaps (as of M0)

- No Android SDK/NDK, no `cargo-ndk`, no Gradle on this machine; M1 scaffolding
  can be written but not built until they are installed.
- `uniffi-bindgen` prints a harmless warning when `ktlint` is absent.
- Desktop still uses `sqlx`; the shared-migration adoption is M4 and needs a
  desktop-side ADR.
