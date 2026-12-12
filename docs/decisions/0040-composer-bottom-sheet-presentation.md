# ADR-0040: Composer presented as a bottom sheet, not full-screen

Status: Accepted (2026-12-12). Amends ADR-0039 (presentation only;
the standalone-activity decision stands).

## Context

ADR-0039's `CaptureComposerActivity` was a full-screen opaque
activity: after a screenshot gesture it covered whatever the user
was looking at, so the context the screenshot was taken from was
hidden while they added the text/voice input. Maintainer direction
(2026-12-12): the composer should not cover the whole screen.

## Decision

- **Translucent window theme** (`Theme.Essencia.Composer`,
  `android:Theme.Translucent.NoTitleBar`, transparent window
  background, no dim) on the composer activity, so the app behind
  stays visible.
- **Only the sheet is opaque**: a bottom-anchored `Column` with the
  app `background` fill and the top corners rounded at
  `EssenciaRadius.medium` (8dp, per the card-radius budget),
  full-width, hugging its content. The screenshot preview shrinks
  from 209dp to 144dp tall — it now confirms the capture while the
  real screen shows above the sheet.
- **Tapping the visible area cancels**, identically to Cancel/Back
  (bare screenshot stays; a recording in progress is discarded with
  the activity, as before). The cancelling area is ignored while a
  save is in flight, and hidden from accessibility traversal —
  Cancel/Back remain the labelled cancel paths. The sheet consumes
  its own taps so touches on the preview/labels never cancel.
- **Insets**: the sheet clears `max(IME, navigationBars)` bottom
  inset (padding applied outside the sheet's background, so the
  sheet sits flush on the keyboard / gesture bar with no strip).
  The full-screen `windowInsetsPadding(systemBars)` + `imePadding`
  pair is replaced accordingly.

No flow changes: service → screenshot → composer activity, save via
`setCaptureText` / `attach_audio_to_capture`, enqueue, finish.
