# ADR-0058: Hide the status bar during the composer presentation

Status: Accepted (2026-12-12). Amends ADR-0049 presentation.

## Context

Maintainer on-device report (2026-12-12): during the composer's
entry shrink — and again at cancel-finish — a black Android
status bar shows at the top and feels janky. The captured
screenshot already contains its own (frozen) status bar, aligned
to the screen rect by ADR-0056, so the live SysUI bar is pure
duplication: during shrink/expand the live icons sit over the
black surround *above* the screenshot's own shrunken bar, and at
finish the live bar's black window background swaps against the
screenshot's bar background (which varies with the underlying
app's theme) in one frame.

## Decision

- **Hide `statusBars` for the composer window's lifetime**
  (`WindowInsetsControllerCompat.hide`), with
  `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` so an edge swipe can
  still reveal it temporarily. The system restores the bar when
  the composer window finishes and the underlying activity
  resumes — at which point the screenshot's bar (cancel/send
  aligned to the same screen rect) hands over in place.
  Device finding: hiding from a decorView `post{}` in `onCreate`
  is a no-op (controller needs an attached window), so the hide
  is (re-)applied in `onWindowFocusChanged` on every focus gain.
  Second device finding: the status inset animating to zero
  resized the crop container mid-entry, restarting the shrink
  `LaunchedEffect` (keyed on fit size) and cancelling the spring
  with the primed flag set — image stranded expanded. The entry
  effect gained a resume branch (`primed && value != 1f` →
  animate from current value to fit).
- Both bars are hidden, not just the status bar: a
  status-only hide was ignored by Nothing OS SysUI on device
  (bar still presented in settled captures), while the
  both-bars hide took effect (nav inset → 0). Consequences
  absorbed by existing layout math: the dock's bottom
  clearance (`max(IME, nav)`) loses its nav term when the
  keyboard is down, so the dock rests `sm` above the screen
  edge for the presentation's duration; transient swipe
  reveals both bars.
- Insets-driven layout (fit rect, alignment translation,
  ADR-0056) reads the live insets, so the status inset dropping
  to zero is absorbed by the existing recomputation.
