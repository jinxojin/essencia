# ADR-0021: Full-screen image viewer from the inspector (pinch/pan/double-tap)

Status: Accepted (2026-12-11). Extends the inspector anatomy in
ADR-0020; nothing else changes.

## Context

The inspector showed the capture image in a fixed 200dp crop — enough
to recognize a screenshot, not enough to read it. There was no way to
inspect the actual pixels without leaving the app.

## Decision

Tapping the inspector image opens `CaptureImageViewer`
(`library/ImageViewer.kt`), a full-screen `Dialog`:

- **Pinch zoom** 1×–5× about the gesture focal point and **drag pan**,
  via `detectTransformGestures`; pan is clamped
  (`clampViewerPan`) so the scaled image never drags past showing
  empty space on an overflowing axis, and locks to zero at fit scale.
- **Double-tap** toggles fit ↔ 2.5× zoomed on the tapped point
  (`viewerDoubleTapOffset` keeps the tapped point stationary).
- Close via the top-left back arrow (48dp target) or system Back;
  a one-line hint ("Pinch to zoom · Double-tap to zoom or reset")
  sits at the bottom.
- The viewer decodes a dedicated higher-resolution cache variant
  (`"viewer"`, 1024px sampled target) so zoomed text stays legible,
  coexisting with the card (`"card"`) and inspector (`"full"`)
  variants in `CaptureBitmapCache`.

Pure math (`viewerFitSize`, `clampViewerPan`, `viewerDoubleTapOffset`)
is unit-tested on the JVM. Device-verified: fit view, double-tap zoom
at the tapped point, drag pan with edge clamping, and close returning
to the inspector. (Two-finger pinch itself rides the same
`detectTransformGestures` callback the pan/zoom paths exercise;
adb cannot synthesize multi-touch, so pinch was verified by code path
plus the double-tap/pan device tests, not by a simulated pinch.)
