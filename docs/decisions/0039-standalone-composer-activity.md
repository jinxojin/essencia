# ADR-0039: Standalone composer activity for screenshot+input

Status: Accepted (2026-12-12). Amends ADR-0038 (combo flows).
Presentation amended by ADR-0040 (bottom sheet, not full-screen).

## Context

ADR-0038's combos opened the full app (`MainActivity`) with a
composer sheet / recording chrome over it. Maintainer direction:
Text/Voice gestures (Essential Key and assistant power-hold alike)
should not open the app at all — they should open the composer
directly.

## Decision

- **New `CaptureComposerActivity`** (own task affinity, excluded
  from recents, exported=false): opened by the accessibility
  service after the screenshot saves, carrying mode + capture id.
  The full app never opens for Text/Voice.
- **Text mode**: screenshot preview + text field + Cancel/Save;
  Save writes title/body via `setCaptureText` and enqueues
  auto-processing (drained next foreground). Cancel/Back discards
  the input (bare screenshot stays, manual Process available).
- **Voice mode**: screenshot preview + recording row (red dot,
  mono timer, Stop); recording auto-starts (permission primed in
  context), Stop finalizes the WAV and attaches it via
  `attach_audio_to_capture`, then enqueues. Leaving without Stop
  discards the recording.
- The activity opens the workspace core per save (identity store →
  `CoreHandle.open`) and closes it — no transport needed; the
  queue drain in the main scaffold picks the work up next time
  Essencia is foreground.
- The in-app composer sheet and processor attach plumbing from the
  first ADR-0038 implementation are removed; the activity is the
  single combo path for gestures, notification actions, and the
  assistant entry. Open Essencia still opens `MainActivity`.
