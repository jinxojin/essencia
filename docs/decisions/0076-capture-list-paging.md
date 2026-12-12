# ADR-0076: Capture list paging, workspace kind counts, hybrid search

Status: accepted (2026-12-12)

## Context

Every scaffold list load used a fixed `list_captures(50)`, so the
Library, Search results, and the inspector silently capped out at
the 50 most recent captures — on a phone already holding 100+.
Filter-pill counts described the loaded subset as if it were the
workspace, and search over transcript/tags could never reach older
captures at all.

## Decision

1. **Cursor paging in the store.** `Database::list_captures_page(limit, before)`
   continues after a capture id (its rowid is resolved inside the
   query; rowids are never exposed). Pages are stable under head
   inserts — a fixed `LIMIT` slice is not. This is display paging
   only; ordering authority for merges stays the HLC stamps
   (AGENTS.md rule 4). An unknown cursor yields an empty page and
   callers refresh from the first page.
2. **FFI:** `list_captures_page(limit, before_id)` (empty string =
   first page) and `capture_kind_counts()` returning per-kind
   active totals, so Library pills state workspace counts.
3. **Shell:** `CaptureProcessor` owns `CAPTURE_PAGE_SIZE`,
   `hasMoreNotes`, `loadingMoreNotes`, and `captureKindCounts`.
   `refreshNotes()` reloads at least one page and at least the
   loaded count, so mutations never collapse a deep-paged Library.
   `loadMoreNotes()` appends one deduplicated page.
4. **Library** infinite-scrolls (near-end snapshotFlow trigger,
   loading footer) and keeps loading while a kind filter matches
   nothing loaded yet.
5. **Search is hybrid:** whole-workspace FTS via
   `search_captures` (title/summary/body/caption/kind/links)
   merged ahead of the in-memory filter over loaded pages —
   the in-memory half still covers transcript and tags, which
   the FTS index does not carry.
6. **Inspector resolves by id:** loaded pages first, then
   `get_capture`, so For You task sources and FTS results beyond
   the loaded pages open correctly instead of silently not opening.

## Consequences

- The 50-capture ceiling is gone for Library/Search/inspector.
- Known remaining caps, deliberately out of scope here: For You
  tasks load `list_tasks(100)` and Trash counts use
  `list_trashed_captures(50)` (display count only). Sync's
  wanted-set cap (500) is unchanged.
- New store tests pin page disjointness/completeness, head-insert
  stability, empty/unknown-cursor behavior, and active-only
  kind counts.
