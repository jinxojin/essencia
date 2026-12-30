---
name: essencia-mobile
description: Use when working in the Essencia mobile repo or on essencia-core/essencia-transport: sync schema, HLC, dual-stamp captures, crypto envelopes, UniFFI, Android capture/sync. Pair with essencia-compose-design for any Android Compose UI work.
---

# Essencia Mobile — core & platform skill

Loaded for Rust core, transport, FFI, and Android platform work in
`~/Projects/essencia-mobile`. For **any** Jetpack Compose UI work, also load
`.agents/skills/essencia-compose-design/SKILL.md`.

## Triggers

- Editing anything under `crates/essencia-core/` or `crates/essencia-transport/`.
- Changing `migrations/*.sql`, the sync wire format, HLC, dual-stamp logic, or crypto.
- Adding UniFFI exports (`src/ffi.rs`) or regenerating Kotlin bindings.
- Working on Android capture entry points, the Essential Key remapper, or foreground sync plumbing.
- Reviewing whether a change affects desktop compatibility (`../essencia-desktop`).

## Hard rules

1. **Schema is desktop-owned.** `migrations/0001..0009` are byte copies; re-copy
   from `../essencia-desktop/migrations/` instead of editing. `0008_sync_columns.sql`
   holds the shared sync schema (ADR-0001 & ADR-0005); `0009_local_search_index.sql`
   is the additive local search index (ADR-0109) — desktop adopted it
   2026-12-28, so all nine are shared again. `migrate()` respects
   `_sqlx_migrations` max version as a read-only floor. Entity + `sync_events`
   writes always commit in one transaction (`*_logged` store methods).
2. **Pure-core feature isolation.** `store` (`rusqlite`) and `ffi` (`uniffi`)
   MUST stay behind optional Cargo features so desktop can depend on
   `essencia-core` with `default-features = false` and zero SQLite/UniFFI link
   conflicts. Always verify `cargo test -p essencia-core --no-default-features`.
3. **Wire format discipline.** `docs/SYNC_PROTOCOL.md` is normative. Changing a
   wire field requires bumping the version and shipping a test proving old
   envelopes still open.
4. **Ciphertext only on the wire.** No transport, relay, node, log line, or
   error message may contain plaintext entity data or key material. Errors are
   secret-free strings (`CoreError`).
5. **HLC & dual-stamp authority.** Never use `ORDER BY created_at` for merge
   decisions, never do wall-clock conflict resolution, and never hard-delete
   synced rows (tombstones + unpair GC quorum per ADR-0005 §5). Keep USER
   fields (including `tags` and `links`) under `stamp` and AI fields under
   `ai_stamp`. Never re-introduce tag union-merge (it breaks tag deletion).
6. **FFI is plain data.** `src/ffi.rs` exports strings/bytes/records only; no
   `rusqlite` types, no panics on user input, every error becomes `CoreError`.
   After changing `src/ffi.rs`, regenerate bindings and rebuild Android `.so`
   libraries cleanly. Native-engine entry points (`essencia-mobile-ffi`
   inference/transport calls, the calibration bench) run under `catch_unwind`
   because llama.cpp/ggml can panic instead of returning `Err` (ADR-0101);
   report the reason via `essencia_inference::panic_payload_message` and keep
   the workspace `[profile.release] panic = "unwind"` — `abort` disarms them.
7. **Capture never waits on AI or network.** The phone captures and enqueues
   instantly; desktop runs heavy AI. `essencia-inference`'s `datetime.rs`
   is a port of the desktop module with one recorded divergence: untimed
   "today" dues take the next predefined slot (ADR-0069) — do not
   "re-sync" it back to verbatim without a new ADR.
8. **No telemetry, no cloud SDK, no `allowBackup`.** Privacy hardening is
   mandatory; any dependency that phones home fails review.
9. **Battery honesty.** No polling loops, no alarms/wakelocks without an
   explicit user-visible foreground session, and every sync session is visible
   and cancellable.
10. **Tape Mode invariants (ADR-0111 §9).** A `tape`-tagged capture (the
    legacy `meeting` spelling stays read-compatible through `is_tape_tag` —
    never write it on a new capture) or a transcript over
    `MEETING_SINGLE_PASS_CHARS` runs classifier + Map-Reduce
    (`crates/essencia-inference/src/meeting.rs` + `pipeline.rs`), never one
    Stage 2 pass. The classifier (`TAPE_CLASSIFY_PROMPT`, marker-agnostic
    excerpt) fails open to `TapeKind::General`; the four prompt variants
    share one `key_points` schema (legacy `decisions`/`key_decisions` parse
    as aliases). The user's `[MM:SS]` body markers are never overwritten by
    the transcript (it travels in its own field) and reach the model only
    as the per-chunk `Marked moments:` header — never prepended to
    Highlights or the summary. The canonical `tape` tag always survives tag
    normalization, and a cancelled/failed run falls back with the full
    transcript + markers intact. Whisper cancel crosses the dlopen
    boundary only via the chunked symbol's `cancel_cb` (the facade has its
    own process state); keep `catch_unwind` on every new C ABI symbol and
    never edit the legacy `essencia_whisper_transcribe*` signatures. Tape
    Ask grounding (ADR-0113) is separate and pure: `essencia_core::tape_ask`
    scores tape turns and builds `TAPE_ASK_SYSTEM_PROMPT` with inline
    `[MM:SS]` citations — it never touches the Map-Reduce pipeline above,
    and an unmatched tape never claims a seek anchor.
11. **Verify before claiming done (all applicable gates, 0 warnings):**
    ```sh
    cargo fmt --check
    cargo check --workspace
    cargo clippy --workspace --all-targets -- -D warnings
     # (not --all-features: vulkan/opencl spike features, ADR-0101,
     # need host Vulkan/OpenCL headers; Android-cross only.)
    cargo test --workspace
    cargo test -p essencia-core --no-default-features
    cargo test -p essencia-transport --features iroh
    cargo build --release
    ```
    And when touching `ffi.rs`, UniFFI bindings, or `android/`:
    ```sh
    cd android && ./gradlew assembleDebug lintDebug testDebugUnitTest
    ```
    Never claim a build or test passed unless you ran it in this turn and saw
    exit code 0.

## Reference index

- `AGENTS.md` — always-loaded repo rules & OpenCode execution guardrails.
- `docs/SYNC_PROTOCOL.md` — normative wire format (identity, pairing, event log,
  conflict rule, batches, transports, media).
- `docs/ARCHITECTURE.md` — crate graph, module import table, storage rationale.
- `docs/PRINCIPLES.md` — cross-repo framework and coordination protocol.
- `docs/DESIGN_SYSTEM.md` & `docs/COMPONENTS.md` — mobile visual language and
  Compose component catalog (synced to desktop `design/TOKENS.toml`).
- `docs/DESKTOP_HANDOFF.md` — itemized desktop coordination list (D1–D12).
- `docs/DESIGN_SYNC.md` — living mobile↔desktop parity register
  (same / different-form / open-gap / divergence / platform-only);
  update its row in the same commit as any feature crossing platforms.
- `docs/decisions/` — accepted ADRs (`0001`–`0110`, index:
  `docs/decisions/README.md`; latest: `0110` vault-key recovery envelope
  (ESSAKEY1), `0109` local search index, `0108`
  onboarding, `0105`/`0106` Local API + MCP scopes, `0104` LiteRT-LM,
  `0103` native overlay composer, `0102` power-button tap-to-talk,
  `0101` GPU spike, `0100` MPL-2.0 uniffi review).
- `../essencia-desktop/design/TOKENS.toml` — canonical visual tokens (read-only
  reference; never edit desktop files from this repo).
