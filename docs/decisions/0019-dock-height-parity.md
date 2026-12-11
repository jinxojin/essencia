# ADR-0019: Search dock and tab dock occupy identical bounds

Status: Accepted (2026-12-11). Amends ADR-0016's fixed-field-height
consequence; the search-input mode itself is unchanged.

## Context

With search active and the keyboard dismissed (ADR-0016 keeps the
search-input dock pinned in place), the dock did not match the regular
tab dock: same bottom edge, but ~7dp taller, so its top edge sat higher
and the stadium visibly resized when toggling search. Measured on
device (density 2.625): tab content 128px vs search field 147px.

The obvious fix — shrink the search field to 48dp — clips its text:
Material3's `OutlinedTextField` decoration lays out for a 56dp field
(and this Material3 version exposes no `contentPadding` parameter to
adjust it), so at exactly 48dp the placeholder/typed text is pushed
partly outside the field bounds. Verified on device before rejecting
this route.

## Decision

Keep the regular dock exactly as-is (48dp tab content + `sm` row
padding). In search-input mode only:

- The field keeps its natural height, capped with `heightIn(max =
  56.dp)` (the ADR-0016 empty-vs-typed stability rationale stands).
- The search row's vertical padding drops from `sm` to `xs`.

Inner height becomes 56 + 4 + 4 = 64dp vs the tab row's ~48.8 + 8 + 8
≈ 64.8dp — the stadiums match within ~2px on device in both
keyboard-hidden and keyboard-raised states, with no text clipping and
no change to the tab dock or its goldens. The `searchInputDock`
golden was re-recorded.

## Consequences

- Toggling search (tap, drag-end, back-arrow, system Back, keyboard
  show/hide) never resizes or moves the dock stadium itself.
- `docs/COMPONENTS.md` search-mode entry updated (field height note).
