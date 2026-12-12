# ADR-0056: Screen-aligned deshrink; draw-phase animatable reads

Status: Accepted (2026-12-12). Amends ADR-0051/0052/0055 motion.

## Context

Maintainer on-device report on the ADR-0055 build (2026-12-12):
entry animation works but still lags; on cancel the dock hides
well and the image deshrinks to original size, but then the image
visibly slides before the underlying (identical) screen is
revealed — janky.

Root causes:

- **Misaligned expansion endpoint**: the reverse scaled the image
  about its fit centre, but the fit centre is offset from the
  screen centre (container is inset and the dock occupies the
  bottom), so at full-coverage scale the expanded image sat
  tens of px away from where the live screen is. Finishing the
  activity snapped it into place — perceived as a slide. Frame
  captures showed the doubled image/black band mid-reverse.
- **Per-frame recomposition**: `shrinkAnim.value` and
  `dockAnim.value` were read in composition
  (`val imageScale = …`, `val dockProgress = …`), so every
  animation frame recomposed the whole crop area and the dock
  (text field included) — the entry lag.

## Decision

- **Alignment translation**: alongside the scale, interpolate a
  translation from 0 (at fit) to
  `screenCentre − fitCentreInScreenCoords` (at coverage scale),
  ramped by the same `(scale−1)/(startScale−1)` fraction inside
  the layer transform. The expanded fit rect (screenshot aspect
  == screen aspect) then maps exactly onto the full screen
  rect: cancel's final frame is pixel-aligned with the live
  screen (finish is invisible), and entry starts seamlessly
  from the actual screen as it shrinks away.
- **Draw-phase reads**: both animatables are now read inside
  their `graphicsLayer {}` blocks, so animation frames only
  invalidate the layers — no recomposition of the crop area or
  dock during entry/exit. Springs unchanged (ENTRY_SPRING,
  ADR-0055).
