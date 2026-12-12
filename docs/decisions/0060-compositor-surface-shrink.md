# ADR-0060: Compositor-surface shrink (draw-once SurfaceView + pre-decode)

Status: Accepted (2026-12-12). Amends ADR-0051/0052/0056 motion
implementation; geometry/springs unchanged.

## Context

Maintainer comparison (2026-12-12): Nothing's Essential Space
capture animation is very smooth; ours still janks
fundamentally even after ADR-0055…0059. Evidence gathered:

- On this device, Nothing OS's shell intercepts activity
  launches with an `AppZoomOut` OPEN transition
  (`NtStartingWindowManagerImpl`, ADR-0044) — a window-surface
  (leash) animation: content drawn once, SurfaceFlinger scales
  the texture. Essential Space's presentation almost certainly
  rides that mechanism with a system-captured screenshot
  surface ready at frame 1.
- Our entry/cancel gfxinfo: GPU p99 7ms (compositor idle) but
  8.8% janky frames, p99 65ms — hitches are CPU-side frame
  production in our process: async bitmap decode landing
  mid-entry, and per-frame draw re-recording of the full-res
  image + crop overlay inside the scaled layer.

An unprivileged app cannot run a shell transition, but it can
put its animated content on its own surface:

## Decision

- **Draw-once bitmap surface**: the screenshot is rasterized
  once into a `SurfaceView` (rounded corners clipped in the
  canvas). The shrink/cancel springs transform the *view*, so
  SurfaceFlinger scales the surface texture per frame with no
  app redraws — the in-app equivalent of the leash animation.
  The crop overlay (dims/frame/handles) is a sibling Compose
  layer under the identical transform; its per-frame
  re-recording is a few rects, and the ADR-0057 border thinning
  (draw-phase read) still works.
- **Pre-decode before first frame**: `onCreate` decodes the
  temp screenshot at full resolution on IO (`runBlocking`)
  while the window is still the black starting window
  (windowBackground == surround, so the wait is invisible).
  The async `produceState` path remains as fallback when the
  pre-decode fails; the surface view is keyed on the bitmap so
  a late arrival redraws once.
- Springs, alignment translation (ADR-0056), dock sequencing
  (ADR-0057), bar hiding (ADR-0058/0059) unchanged.

Verification protocol: same gfxinfo scenario before/after
(reset → trigger → 3s → Back → 2s): baseline 136 frames,
8.8% janky, p99 65ms.

Device results (2026-12-12): surface transform verified —
screenrecord frames show the bitmap surface expanding in sync
with the overlay during cancel reverse (late frame: surface
full-screen aligned, dock faded, border thinned out).
Cancel-only gfxinfo: 81 frames, 8.6% janky, p99 38ms
(improved). Entry-only: 38 frames, 15.8% janky, p99 150ms —
few large early hitches remain (pre-decode block + first
surface draw on the main thread land in the first frames);
per-frame cost after that is compositor-side.

Follow-up findings (same day, maintainer-reported end slide):

- **Surface translation**: `graphicsLayer` translation is not
  honored reliably for a SurfaceView's surface placement; the
  surface's alignment translation moved to a layout-phase
  `Modifier.offset` (reads the animatable in layout — no
  recomposition), scale stays in the layer. Landing measured
  within ~2px of live.
- **Corner fill**: a11y screenshots fill the area outside the
  display curve with SysUI grey; the canvas clip radius is now
  the display corner radius (100px ≈ 38dp, same for the overlay
  clip; handles moved outside the clip so they aren't
  swallowed).
- **Teardown frame**: the surface outlives its transform into
  window destruction and flashes one doubled/shifted frame.
  A layer-alpha fade only exposed the opaque window background
  (black blink — WM hides windows below a fullscreen opaque
  one). Final mechanism: **window alpha**
  (`LayoutParams.alpha`) driven over the last 10% of the
  reverse fraction — WM blends the whole window over the
  activity below; narrower than 25% after a 25% fade produced
  visible double-imaging while the surface was still
  travelling. Verified: frame-diff vs live is monotonic
  (18.1 → 16.5 → 11.7 → 8.9 → 0.7) with no black frames and no
  teardown spike. Window background is transparent (surround
  is content-drawn); entry starting window now shows the app
  during decode, identical to the aligned screenshot.
