# ADR-0057: Sequenced dock entry; crop border thins out on exit

Status: Accepted (2026-12-12). Amends ADR-0049/0051/0055/0056 motion.

## Context

Maintainer on-device direction after ADR-0055/0056 (2026-12-12):

1. Entry should start with the shrink alone; the dock should
   appear mid-way / just before the shrink finishes — not both
   at t=0.
2. On the cancel exit, the yellow crop border should slowly
   lose width so the expansion lands smoother. (The frame is
   drawn inside the scaled layer, so its displayed stroke
   *thickened* with the expansion — 1dp × scale — then popped
   off entirely when the activity finished.)

## Decision

- **Sequenced dock entry**: `CropImageArea` reports
  `onShrinkMidway` when the entry spring crosses the scale
  midpoint (a `snapshotFlow` on the shrink animatable, keyed on
  the primed flag so it starts after the snap-to-coverage). The
  dock glide starts then, overlapping the shrink's second half.
  A 900ms fallback starts the dock anyway for the
  bitmap-never-arrives/error path. Cancel before the midpoint
  simply never starts the dock (its reverse animates from 0).
- **Thinning crop border**: the frame is drawn via `drawBehind`
  in the draw phase (no per-frame recomposition, ADR-0056),
  with stroke width `1dp × (1 − alignFraction) / scale` — full
  1dp displayed at the settled fit, ramping to zero exactly as
  the expansion completes and the image lands on the screen
  rect. Entry mirrors it (no border at full-screen start, full
  border at settle). Corner handles unchanged.
