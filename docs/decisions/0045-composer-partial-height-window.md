# ADR-0045: Composer is a partial-height window (no black bar)

Status: Accepted (2026-12-12). Supersedes the bar-colour parts of
ADR-0044; ADR-0044's no-animation launch stands. Amends
ADR-0040/0042 presentation.

## Context

ADR-0044 fixed the rising black launch surface
(`FLAG_ACTIVITY_NO_ANIMATION` against Nothing OS's `AppZoomOut`
shell transition — verified gone frame-by-frame), but a black
status bar remained over light apps. Reproduced with Essencia in
Light mode: with the composer open, the top 48dp is solid black
(dark icons invisible on it). Every bar-colour lever was tried —
theme attrs, programmatic `statusBarColor`/`navigationBarColor`,
light-bar appearance, and opting out of enforced edge-to-edge —
with no effect. The reason: for a **fullscreen translucent** top
window, SystemUI paints its own translucent-window bar background
(black) for icon readability over arbitrary content. App bar
colours are not consulted (enforced edge-to-edge, targetSdk 36).

Window dumps during launches also confirmed no splash/starting
window is involved (ADR-0043's diagnosis was wrong).

## Decision

- **The composer window no longer covers the display.** It is a
  bottom-anchored, wrap-content-height window
  (`window.setLayout(MATCH_PARENT, WRAP_CONTENT)` +
  `window.setGravity(Gravity.BOTTOM)`, translucent theme, no
  dim). SystemUI's fullscreen check is frame-based, so bar
  appearance falls back to the app behind — transparent bar,
  that app's own icon appearance — over any app, light or dark.
- **Not `windowIsFloating`**: floating windows get large system
  side margins on this OEM (~45dp), inseting the sheet. A
  non-floating window with an explicit wrap-content frame has
  none (verified: bounds back to edge-to-edge).
- **Tap-outside preserved without a scrim**:
  `FLAG_WATCH_OUTSIDE_TOUCH | FLAG_NOT_TOUCH_MODAL` (the dialog
  pairing); outside touches arrive as `ACTION_OUTSIDE` on the
  activity and finish it (ignored while a save is in flight,
  mirrored via `onBusyChanged`). The full-screen scrim Box and
  its selection semantics are gone; Cancel remains Back /
  outside-tap as before.
- No `enableEdgeToEdge()` in the composer (decor fits system
  windows by default for this window shape); the sheet's manual
  `max(IME, navigationBars)` bottom inset is unchanged and
  verified against the keyboard in the new window shape.

Verified on device (Light mode, assistant-triggered launches,
screencap loops): zero black-band frames before/during/after
launch; keyboard, mode toggle, voice send, and tap-outside all
behave as before.
