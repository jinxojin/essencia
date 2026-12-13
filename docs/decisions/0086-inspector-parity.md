# ADR-0086: Inspector parity — links, linked tasks, smart rows, inline edit

Status: accepted (2026-12-13)

## Context

The mobile capture inspector (`CaptureInspectorSheet`) had drifted
from desktop `inspector.rs`: it showed title/image/summary/voice/
body/tags/manual-collection pills, but not the extracted **links**,
**linked tasks**, smart-collection membership
with live counts, or **inline title/body editing** that desktop
has. The data largely already existed — `CaptureFfi.links` crossed
the FFI unused in the UI, and `essencia-core::derive` already owns
the shared auto-related ranker and smart-rule interpreter
(ADR-0008 Phase A3) — but nothing on mobile called them, and there
was no task deletion anywhere in the core.

## Decision

1. **One whole-workspace FFI context call.**
   `CoreHandle.inspector_context(id) -> InspectorContextFfi` loads
   active captures by paging and resolves, in the core:
   - tasks whose `capture_id` is this capture,
   - this capture's smart-collection memberships and every smart
     collection's live member count via
     `derive::smart_rule_matches_capture`.
   Counts are workspace totals from the store, never the shell's
   loaded page (the ADR-0076 lesson).
2. **Task tombstone deletion.** `Engine::delete_task` +
   `CoreHandle.delete_task(id)` stamp `deleted=true`, log the
   upsert, and return the stamped record — mirroring
   `delete_capture`. Active lists already exclude tombstones;
   merge treats them as deletes. (Desktop hides task-delete while
   MCP-connected because those tasks are MCP-owned; mobile has no
   MCP ownership, so delete is always available.)
3. **Sheet content (mobile form, no section headers per
   ADR-0027):** extracted-link rows (`domain — title`, mono URL
   beneath, http(s) tappable to the browser); tag chips now tap
   through to Search prefilled with the tag (desktop
   `SearchByTag`); linked-task rows with a 48dp checkbox toggle
   (complete/reopen, live-derived due label per ADR-0069), title
   strikethrough when completed, and a 48dp × delete; smart
   collections as read-only rows
   (`name` + `rule · N live`, SemiBold when this capture is a
   derived member) under the existing manual pills.
4. **Inline edit.** An Edit ghost button swaps the body block for
   Title/Body fields with Save (Primary) / Cancel (Ghost) —
   Process/Trash hide while editing so the sheet never carries
   two primary actions. Save calls the existing
   `set_capture_text` (blank title keeps the stored title, exactly
   desktop's save semantics); the scaffold refreshes the note,
   notes list, and inspector context.

## Amendment note (2026-12-13, pre-commit)

Desktop's **related captures** block was implemented and then cut
at maintainer request: on the phone it bloated the sheet (a full
extra block on every tagged capture) for the least value — the
same captures are one tag-tap away in Search. The mobile sheet
and `inspector_context` therefore carry no related data. The
core `derive::auto_related_captures_for` ranker is untouched and
remains the shared desktop/mobile policy if a future surface
(e.g. Search) wants it.

## Consequences

- Inspector content parity with desktop; presentation stays
  mobile (bare blocks, dock-era actions row).
- ADR-0079's recorded gaps shrink: smart membership/counts now
  derive live **in the inspector**. Library smart filtering and
  member counts in the Library sheet remain future work.
- New FFI surface is additive (`inspector_context`,
  `delete_task`, two records); desktop is unaffected (pure-core
  additions behind the existing `ffi` feature).
