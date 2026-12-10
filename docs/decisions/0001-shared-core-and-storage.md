# ADR-0001: Shared Rust core, shared SQL schema, per-platform SQL engine

- **Status:** Accepted
- **Date:** 2026-12-09
- **Scope:** Essencia Mobile M0 — workspace layout, storage choice, FFI, and
  transport split.

## Context

Essencia Desktop (`~/Projects/open-essential`) is a Rust + Iced app with a
strict five-layer boundary and SQLx (`sqlx 0.9`) persistence. The mobile app must
not duplicate domain, crypto, ordering, or schema logic, or the two sides will
drift within weeks. But the phone has different constraints: no Tokio runtime
wanted under every FFI call, small binary, battery-sensitive, and a Kotlin UI.

Three questions had to be answered:

1. Does `essencia-core` own the database?
2. Which SQL engine does it use?
3. Does the network transport live inside the core?

## Decision

**1. One shared crate, `essencia-core`, at the workspace root of this repo.**

It contains `ids`, `hlc`, `domain`, `crypto`, `sync`, `store`, `pairing`, and the
UniFFI surface. Desktop will consume it as a path/git dependency once its own
sync work starts; nothing in the desktop repo is modified by this ADR.

**2. Schema is shared text; the engine is per platform.**

* `migrations/0001..0004` are byte-for-byte copies of the desktop migrations and
  are re-copied (never hand-edited) whenever desktop revises them.
* `essencia-core` applies them with `rusqlite` (bundled SQLite, FTS5) because it
  is synchronous, runtime-free, and builds for all Android ABIs.
* Desktop keeps `sqlx` for its async pool. Both apply the same `.sql` text and
  the same `PRAGMA user_version` numbering, so a migration is a shared artifact.

**3. The transport is a separate crate, not part of the core.**

`essencia-core` produces/consumes `EventBatch` and never opens a socket. `iroh`
(1.6 + `iroh-blobs` 0.105) and the future self-hosted `axum` Essentia node live
in `essencia-transport`. This keeps the core testable offline and makes the
transport replaceable without touching the wire format.

**4. FFI via UniFFI proc-macros (uniffi 0.33), no hand-written JNI.**

The crate builds `cdylib`/`staticlib`; `cargo-ndk` produces per-ABI `.so` files;
`uniffi-bindgen generate --library` emits Kotlin. Verified on this machine:
`libessencia_core.so` builds and `essencia_core.kt` is generated.

## Consequences

- The core compiles and tests on desktop with no Android toolchain
  (36 tests green today).
- Desktop's `sqlx` code is untouched; adopting the shared migrations is its own
  follow-up ADR on the desktop side.
- Two SQL engines means two places to run a migration against — mitigated by the
  core's migration test asserting `user_version == 5` on a fresh database and by
  keeping every sync migration additive.
- Any dependency added to the core needs a new ADR (per AGENTS.md rule 6). The
  M0 dependency set is: `rusqlite` (bundled), `chacha20poly1305`, `x25519-dalek`,
  `blake3`, `uuid` (v7), `serde`/`serde_json`, `base64`, `getrandom`, `zeroize`,
  `thiserror`, `uniffi`. All MIT/Apache-2.0 or dual, GPL-compatible.

## Rejected alternatives

- **Fork `X0D4N/Open-Essential`** (Kotlin/Compose + C++ NDK llama.cpp/whisper.cpp
  monolith): forces ~928 MB of CPU inference onto the phone, shares no code with
  Rust, and drags MIT-upstream obligations into a GPLv3 project. We adopt its UX
  ideas (multi-entry capture, backup hardening, review-before-commit trash), not
  its architecture.
- **`sqlx` everywhere:** pulls Tokio into every Kotlin call path and complicates
  cross-compilation for Android.
- **`rusqlite` on desktop too:** would force a rewrite of working SQLx code for
  no user-visible gain.
- **Inlining iroh in the core:** makes unit tests network-bound and pins the core
  to one transport.
