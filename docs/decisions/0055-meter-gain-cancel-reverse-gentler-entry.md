# ADR-0055: 2× meter gain; cancel reverses entry; gentler entry spring

Status: Accepted (2026-12-12). Amends ADR-0048/0051/0052 motion.

## Context

Maintainer on-device report on r8 (2026-12-12): the shrink-in and
square meter now show. Three follow-ups:

1. Meter sensitivity doubled (raw RMS lights too few segments for
   normal speech).
2. Cancel had no animation — Back finished instantly. Dismiss
   should play the entry backwards.
3. Entry felt slightly abrupt; smooth it a touch.

## Decision

- **Meter gain at the display layer**: `RecordingLevelMeter`
  applies `RECORDING_LEVEL_GAIN = 2f` to the level before its
  spring/clamp. The recorder's `frameRmsLevel` stays the honest
  no-gain normalised RMS (ADR-0048 desktop parity); only the
  mobile display doubles. `litRecordingSegments` mapping
  unchanged.
- **Cancel = reverse entry**: Back (routed from the activity
  dispatcher into the content via a registered handler; ignored
  while saving/exiting) and the error-state Close set
  `cancelling`, which animates the dock back down
  (`dockAnim 1→0`, reusing the entry graphicsLayer) while the
  image expands from fit back to full-coverage scale — one
  `LaunchedEffect` keyed on the reverse flag owns the scale in
  both directions, animating from its current value (a mid-entry
  cancel reverses smoothly from wherever the spring is). The
  activity finishes when both legs complete, with a 1200ms
  fallback for the no-bitmap case. Send's slide-right exit
  (ADR-0051) is unchanged; the temp screenshot is still deleted
  and nothing saved (ADR-0052) — recording stops on destroy as
  before.
- **Gentler entry spring**: shrink-in, dock glide, and the cancel
  reversal share `ENTRY_SPRING` — critically damped, stiffness
  `StiffnessMediumLow` (was `StiffnessMedium`). Same no-overshoot
  law; just a smoother settle.
