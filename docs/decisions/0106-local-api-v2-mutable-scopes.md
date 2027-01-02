# ADR-0106: Local API v2 — opt-in mutable scopes (`write` / `update` / `delete`)

Status: implemented (2026-12-21) — landed with this commit set;
live device-verified the same day (12/12 executed wireless ADB
checks, see `docs/DEVICE_VERIFICATION.md` §Local API v2).

Extends ADR-0105 (read-only local HTTP + MCP endpoint). Supersedes
nothing; where the two disagree, this ADR wins for the mutable
surface only.

## Context

ADR-0105 shipped a strictly read-only loopback API so desktop/CLI/MCP
agents could read the vault. Real agent workflows also need to **act**:
create a capture or task, patch fields, rename a collection, move a
capture to Trash, restore it, or tombstone a task/collection. Every
such operation must stay inside the existing invariants: the engine is
the only writer (HLC stamps, sealed `sync_events` log, tombstones —
never hard deletes), `Workspace::with` never runs across an `.await`,
and the dependency graph grows by **zero new crates.io packages**.

Repo facts verified while writing this ADR:

- `SyncEngine` already exposes every needed operation:
  `save_capture`, `save_task`, `save_collection`, `trash_capture`
  (stamps `trashed_at` with `chrono::Local`), `restore_capture`,
  `delete_task`. `delete_capture` (permanent purge) stays **out** of
  the API: v2 deletes are tombstones/Trash only.
- `Database::list_collections(limit)` and
  `Database::list_trashed_captures(limit)` already exist
  (`deleted = 0 AND deleted_at IS NOT NULL`).
- `chrono 0.4.45` is a workspace dependency already locked via
  `essencia-core`'s `store` feature — adding it to
  `essencia-local-api` leaves `Cargo.lock` byte-identical.
- The Android shell owns Settings > Local API with exactly two cards;
  the permissions UI must fit inside the second card.

## Decision

1. **Three opt-in scopes, all default OFF.** `write`, `update`,
   `delete` (`scopes.rs`). The read scope is implicit and always on;
   the default configuration is byte-for-byte the v1 read-only
   contract. Scopes are decided once at start (persisted shell
   settings) and enforced in the shared mutation layer, so both the
   REST and MCP surfaces get identical enforcement.
2. **Operation matrix** (shared `mutate.rs` service methods; REST +
   MCP dispatch to the same code):

   | Scope | Operations |
   |---|---|
   | read (always) | the six v1 tools + `list_collections` (`GET /v1/collections?limit=100`) + `list_trashed_captures` (`GET /v1/trash?limit=50`); list responses are `{ "items": [...] }` |
   | write | `create_capture` (`POST /v1/captures`, 201), `create_task` (`POST /v1/tasks`, 201), `create_collection` (`POST /v1/collections`, 201) |
   | update | `update_capture` / `update_task` / `rename_collection` (`PATCH`), `restore_capture` (`POST /v1/captures/{id}/restore`) |
   | delete | `trash_capture` (`DELETE /v1/captures/{id}` → `{id, trashed, trashed_at}`), `delete_task` / `delete_collection` (`DELETE` → `{id, deleted: true}`) |

   No `delete_capture`/purge, no empty-trash, no AI-group field
   writes, no blob writes, no smart-rule edits, no vault/pairing/
   sync-preference writes. Capture kinds are `note`/`web` only.
3. **Scope errors are structured, never opaque.** REST: `403` with
   `{ "error": "scope_disabled", "message": "...", "required_scope":
   "write|update|delete" }`. MCP: a known tool whose scope is off is
   **never** `-32601` — it answers `isError: true` with
   `structuredContent.error = "scope_disabled"` + `required_scope`.
   `tools/list` advertises only authorized tools (eight read tools by
   default); `GET /v1/health` returns `read_only` + `scopes`; MCP
   `_meta[serverInfo]` (and legacy `initialize.serverInfo`) carry
   `scopes`.
4. **PATCH tri-state.** `PatchField<T>` distinguishes JSON `null`
   (clear where allowed: `body`, `tags`, `links`, `collection_ids`,
   task `due_label`/`due_at`) from an omitted key (preserve) from a
   value (overwrite). `title`/`status` cannot be cleared. At least one
   field must be present per patch.
5. **Input bounds** (validated before the engine sees anything):
   title ≤ 500 chars; body ≤ 64 KiB; tags ≤ 32 (trim, lowercase,
   dedupe, each ≤ 64 chars — overlong tags are rejected, never
   truncated); links ≤ 32 (trimmed non-empty URL ≤ 2048 chars, title
   ≤ 500 chars, domain ≤ 253 chars, display domain defaults to the
   URL host and is checked against the same bound); `collection_ids`
   ≤ 32 and must reference live collections; collection name ≤ 120
   chars; task `due_label` ≤ 120 chars; `created_at`/`due_at` are
   strict ASCII `YYYY-MM-DDTHH:MM:SS` (hand-rolled validator, no
   parser dep); task status accepts `upcoming`/`pending`/`done`/
   `completed`. Read filters are bounded too: `list_captures` `cursor`
   is an entity id, `tag` ≤ 64 chars, `since` is strict
   `YYYY-MM-DDTHH:MM:SS`; `list_tasks` `capture_id` is an entity id;
   `search` `q` is trimmed, non-blank, and ≤ 256 chars. Every rejected
   input carries a deliberate `BadRequest` code and safe message.
6. **Observer fires strictly after the lock.**
   `MutationObserver::on_mutation(kind)` runs once per **committed**
   mutation, after `Workspace::with` has released the mutex — never on
   validation errors, scope denials, engine errors, or idempotent
   no-ops (restore/trash of an already-trashed capture, repeat trash
   reports the existing stamp without a second event). Kind is
   `Capture` / `Task` / `Collection`.
7. **FFI surface** (`essencia-mobile-ffi`): `LocalApiScopesFfi`
   record, `LocalApiMutationKindFfi` enum, `LocalApiMutationObserver`
   foreign callback trait (`#[uniffi::export(with_foreign)]`, the
   established in-repo pattern from `ExternalLlmDriver`),
   `start_with_scopes(...)` next to the unchanged read-only `start`,
   and `scopes` on `LocalApiStatusFfi`. The crate-side adapter
   (`ObserverBridge`) keeps `essencia-local-api` uniffi-free.
8. **Android shell.** `LocalApiStore` persists the three scope toggles
   (default off) and restarts the server on change; the service
   implements the observer and debounces (~250 ms) the drained batch:
   widget refresh + reminder reschedule + `AutoSync.schedule` once per
   batch, plus `LocalApiStateHolder.recordMutation` per distinct kind.
   `ScaffoldScreen` collects the mutation flow (Capture → notes +
   tasks + collections; Task → tasks; Collection → collections +
   notes). Settings > Local API Card 2 gains the Permissions toggles —
   still exactly two cards.
9. **Zero new crates.** `chrono = { workspace = true }` only (locked
   0.4.45 via core's `store`); `git diff Cargo.lock` stays empty.
   `created_at` defaults to the server's floating-local clock — the
   same `chrono::Local` format `SyncEngine::trash_capture` stamps.

## Alternatives considered

- **Per-request scope headers/tokens**: rejected — scope decisions
  belong to the owner's settings, decided once at start; per-request
  negotiation would widen the auth surface and complicate the
  constant-time Bearer invariant.
- **Hard-delete endpoints**: rejected — deletes must travel as
  tombstones (repo rule 4); Trash + tombstones are reversible and
  sync-safe.
- **`axum` extractors for validation**: rejected — ADR-0105's
  zero-new-deps rule stands; hand-rolled bounds + the ASCII timestamp
  validator keep the graph frozen.
- **Observer fired inside the lock**: rejected — deadlock risk and
  violated ordering; the post-lock fire point is the single
  enforceable seam (`run_mutation`).

## Consequences

- Both surfaces share one enforcement point: a scope bug cannot exist
  on only one surface.
- Idempotent operations (restore/trash) are quiet: no observer event,
  no duplicate sync events.
- The sealed-log invariant is preserved by construction — every write
  goes through `SyncEngine`, so HLC stamps and sealed events are
  identical to any in-app write (covered by integration tests that
  decrypt the logged payloads with a known vault key).
- Android restarts the server when a toggle changes; in-flight MCP
  sessions see the new tool catalog on their next `tools/list`.

## Implementation & verification (2026-12-21)

- Implemented as specified: `scopes.rs` + `mutate.rs` shared layer,
  REST/MCP dispatch to the same service methods, `PatchField`
  tri-state, post-lock observer, FFI surface, and the Android
  Permissions toggles — no deviations found while wiring the shell.
  Crate integration tests 27 → 34 (scope isolation, MCP mutation
  tools following the same rules, sealed-log decryption checks);
  `LocalApiStoreTest` 6 → 8.
- Live-verified 2026-12-21 on Nothing Phone 3a (A059, Android 17)
  over wireless ADB: 12/12 executed checks passed — default
  READ-ONLY 8 tools + structured `scope_disabled` denials, dynamic
  catalog 8→11→15→18→8, write/update/delete/restore E2E incl.
  `due_at: null` clear + tags patch, TASK_REMINDER alarm armed on
  create and cancelled on `delete_task`, cleanup with all scopes
  restored OFF, OpenCode connected. Widget dumpsys (no appwidgets
  service in this ROM) and desktop peer sync (Not paired) were
  honestly skipped — details in `docs/DEVICE_VERIFICATION.md`.
- Pass 1 hardening (`1872c8b`, 2026-12-21) fixed three semantics/
  validation gaps found while stabilizing: `collection_ids` patches
  **replace wholesale** (every id validated + deduped into a fresh
  list; `null`/`[]` clears) instead of appending to the stored list;
  timestamp bounds parse via `chrono::NaiveDateTime::parse_from_str`
  so impossible calendar dates (`2026-02-31`) and ISO-8601 leap
  seconds (`:60`) are rejected; the title fallback uses the first
  non-blank body line (leading newlines/whitespace stripped).
  `LocalApiService` teardown is serialized (no double-close across
  worker/`onTimeout`/`onDestroy` stop paths).
- Re-verified live 2026-12-21 on Nothing Phone 3a (A059, Android 17)
  over wireless ADB at `c0ffd62`: **9/9 executed checks** — default
  READ-ONLY 8 tools + `scope_disabled` denials, `resolve_title`
  leading-newline fallback, `collection_ids` replace/clear,
  `2026-02-31` → 400, `due_at: null` clear, trash/restore, READ-ONLY
  restored after cleanup, OpenCode MCP connected (same pass re-ran
  llama.cpp 7/7 + LiteRT-LM 6/6 bench suites — Results log row for
  `c0ffd62`). R8 keep coverage for the `uniffi.**` foreign-callback
  classes audited and verified via `:app:minifyReleaseWithR8`
  (`4e33a53`).