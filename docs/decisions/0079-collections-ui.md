# ADR-0079: Collections on mobile — filter pills, create/manage sheet, inspector membership

Status: accepted (2026-12-12)

## Context

Collections existed everywhere except the mobile UI: the domain
record, the `collection_captures` join, sync payloads,
`list_collections`/`save_collection` FFI, and backup export counts
all shipped, but the phone offered no way to see, create, or assign
collections — desktop-created collections were invisible on mobile
beyond a backup count. Membership was already USER-group state in
the capture payload (`collection_ids`, ADR-0005), so no wire or
schema change was needed.

Desktop reference (`open-essential/src/ui/views/collections.rs`,
read-only study): a dedicated collections view (draft name field,
rows with member counts, smart collections showing their rule,
delete via context menu) plus an inspector collections panel where
manual membership toggles and smart collections render read-only.

## Decision

1. **Core FFI (narrow door, as usual):**
   - `set_capture_collections(id, collection_ids)` — parse +
     existence validation for every id, dedupe keeping order,
     written through `engine.save_capture` so the edit stamps and
     logs a USER-group sync event. Unknown captures/collections
     reject whole.
   - `delete_collection(id)` — tombstone through
     `engine.save_collection` with `stamp.deleted = true`;
     member captures keep their stored ids (desktop semantics),
     the collection stops listing.
   - Store gains a `collection(id)` getter (tombstones read as
     absent), mirroring `task(id)`.
2. **Library:** a collections pill row under the kind pills —
   manual collections as toggle filter pills (AND-combined with
   the kind filter; feeds the same paging load-more loop), then a
   trailing **New collection** pill. Pills carry **no counts**:
   honest per-collection totals would need another store
   aggregate, and loaded-page counts would lie (ADR-0076 lesson).
3. **Create/manage sheet** (the New collection pill): name field +
   full-width Primary create (blank disabled); below, existing
   collections — manual ones with a Destructive Delete opening a
   confirm sheet ("captures stay in your library untouched"),
   smart ones listed with an `auto` marker and no delete button
   in this version.
4. **Inspector:** manual collections render as compact pills
   (selected = member) in a FlowRow after tags, no section header
   (ADR-0027 style); tapping toggles membership through
   `processor.setCaptureCollections` + refresh. Smart collections
   are **not** rendered as chips: smart membership is derived from
   rules desktop-side and is not stored in `collection_ids`, so a
   chip would mislabel membership. Smart collections remain
   visible in the manage sheet as `auto`.
5. **State:** scaffold-owned `collections` list, loaded on
   workspace open and reloaded after create/delete/backup-import;
   membership edits refresh the notes list through the processor.

## Consequences

- Phone↔desktop collection parity for manual collections:
  create/assign/filter/delete on mobile, membership syncs via the
  existing USER-group payload.
- Known gaps, recorded not hidden: smart-collection membership
  derivation (rules evaluated desktop-side) stays desktop-only —
  mobile can list smart collections as `auto` but cannot filter
  by them or show membership; no per-collection member counts on
  mobile pills; no rename/reorder UI (desktop owns those today).
- Rust FFI test pins set/clear membership, unknown-id rejection,
  and tombstone delete semantics.
