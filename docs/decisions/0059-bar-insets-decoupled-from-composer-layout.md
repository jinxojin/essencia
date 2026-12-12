# ADR-0059: Composer layout decoupled from live bar insets

Status: Accepted (2026-12-12). Amends ADR-0058 implementation.
Supersedes its dock-clearance note.

## Context

Maintainer on-device report after ADR-0058 (2026-12-12): entry
shows the status bar disappearing and the screen resizing
first, then the image shrinking with a second resize — stacked
motions read as jank. Exit/submit are smooth. (Nothing's
Essential Space presentation does not resize: its geometry
never depends on the live bars.)

Root cause: the composer's layout fed on live bar insets —
top padding included `statusBars` top, bottom clearance
included `navigationBars` bottom. ADR-0058's hide animates
both insets to zero during entry, resizing the crop container
(fit rect change → effect restart → resume branch) and moving
the dock column simultaneously with the shrink spring.

## Decision

- **Fixed top padding**: crop area top padding is
  `EssenciaSpacing.sm`, no status-inset term. The bar is hidden
  for the presentation, so there is nothing to clear.
- **IME-only bottom clearance**: dock bottom inset is the IME
  only (settled nav inset is 0 once hidden; before the hide
  lands the dock is still invisible pre-midpoint, ADR-0057).
- The fit rect and alignment translation are therefore stable
  from the first frame: the hide animation plays out over the
  black surround / aligned screenshot bar without moving any
  layout, and the shrink spring runs uninterrupted. The
  ADR-0058 resume branch stays as a guard for genuine mid-entry
  fit changes (e.g. keyboard opening).
