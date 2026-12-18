# ADR-0103: Native system overlay composer for gesture/assistant capture

Status: Accepted (2026-12-18). Supersedes ADR-0039 and ADR-0058 for
the hardware-key (Essential Key / volume / power) and assistant
capture entry points. ADR-0039's `CaptureComposerActivity` remains
the composer host for Quick Settings tiles, widgets/launcher
shortcuts, and Share-sheet intents, and as the fallback when
WindowManager rejects the overlay window.

## Context

ADR-0039 opens a standalone activity for screenshot+input combos.
On device this costs:

- **Task-switch overhead + starting-window flash.** A new task
  launch shows the black starting window before the first composer
  frame; the ADR-0043/0044 no-animation work only mitigated it.
- **SystemUI bar races.** The activity must hide the live status/navigation
  bars (ADR-0058/0059) while the frozen screenshot carries its own
  bars — during entry shrink the live bar folds against the
  screenshot's bar (double-bar), and ADR-0060's surface work exists
  largely to mask this handoff.
- **Decode stall.** The screenshot arrives as a `HardwareBuffer`, is
  JPEG-written to `cacheDir`, then pre-decoded with
  `runBlocking(Dispatchers.IO)` in `CaptureComposerActivity.onCreate`
  (~150–300 ms on device) before the first frame can draw.
- **Exit-fade lag.** Window-alpha fades driven per frame through
  `WindowManager.updateViewLayout` cost a Binder relayout IPC per
  frame (observed on the cancel exit).

## Decision

Host the composer in a native system overlay window — no task
switch, no starting window, no live-bar hiding:

- **Hardware-key path (Essential Key / volume / power):**
  `EssentialKeyService.captureScreen` → `takeScreenshot` →
  `Bitmap.wrapHardwareBuffer` + `copyToSoftwareBitmap` off the main
  thread → `OverlayComposeHost.show(...)` hosts `ComposerContent` in
  a `TYPE_ACCESSIBILITY_OVERLAY` window (no new permission; draws
  above all apps and system bars).
  - `OverlayComposeHost` owns a custom view-tree owner
    (`OverlayViewTreeOwner`: `LifecycleRegistry.createUnsafe` +
    `SavedStateRegistryController` + `ViewModelStore`) attached to
    the root and the `ComposeView`, so Compose lifecycle/savedstate/
    ViewModel plumbing works outside an Activity.
  - Window params: `MATCH_PARENT`, `PixelFormat.TRANSLUCENT`,
    `FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS`,
    `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` (API 28+),
    `SOFT_INPUT_ADJUST_RESIZE` (IME routes into the overlay).
  - Entry is gated invisible: root starts at `alpha = 0f` and is
    revealed via `onWindowAlpha(1f)` once `ComposerCropArea` reports
    `onEntryReady` (after snap-to-coverage + two frame waits), so the
    black surround never flashes before the aligned frame lands.
    `updateAlpha` drives **RenderThread view alpha** directly — no
    per-frame `WindowManager.updateViewLayout` Binder IPC on the
    entry/exit fades.
  - Back handling: `OverlayRootLayout` intercepts `KEYCODE_BACK`
    `ACTION_UP` into the animated cancel flow; API 33+ additionally
    registers an `OnBackInvokedCallback` (`PRIORITY_DEFAULT`).
    `ACTION_SCREEN_OFF` tears the overlay down; a Close button shows
    when the keyguard is locked.
  - **Zero-copy in-memory handoff:** the software `Bitmap` is held in
    memory until Send — no `cacheDir` JPEG on open;
    `resolveSendImageFile` compresses the (optionally cropped)
    bitmap to a temp JPEG only when the user sends.
  - **Fallback:** if `WindowManager.addView` rejects the window type,
    the service saves the JPEG to `cacheDir` and launches
    `CaptureComposerActivity` (the ADR-0039 path) unchanged.
- **Assistant path (power-button hold/home as default assistant):**
  `EssenciaAssistSession` is a `TYPE_VOICE_INTERACTION`
  `VoiceInteractionSession` hosting the same `ComposerContent` from
  `onCreateContentView` (system-supplied window, no task switch).
  It consumes `VoiceInteractionSession.onHandleScreenshot` (copied
  off the main thread), buffers an early screenshot delivered before
  `onShow`, and guards late copies with a `sessionGeneration` counter
  bumped on hide/destroy. If the system delivers null/omits the
  screenshot within 300 ms, it falls back to
  `EssentialKeyService.captureScreen` overlay capture (80 ms delay,
  tap-to-talk per ADR-0102).
- **Rendering:** the screenshot is a single GPU-composited Compose
  `Image` with a `graphicsLayer` clip/transform (replacing the CPU
  SurfaceView; `BitmapSurfaceView.kt` removed), with the static image
  layer isolated from the per-frame crop-border overlay so HWUI never
  re-records the clipped bitmap during fades.
- **Button-anchored pre-start outline wrap:**
  `resolveOutlineOrigin(source, model, device)` maps the pressed
  hardware button to a screen-edge anchor (per Nothing/CMF model y
  fractions, RIGHT/LEFT edge); the yellow outline wraps from that
  anchor (260 ms, 5 dp core + halo) before shrinking with the
  screenshot, with extra top clearance for the camera notch.

Tiles, widgets/launcher shortcuts (via `ShortcutTrampolineActivity`),
and Share-sheet intents keep opening `CaptureComposerActivity`
(file-path/no-screenshot branches) — the overlay is only for the
live screenshot gesture/assistant entries.

## Consequences

- Gesture/assistant capture appears instantly over any app: no task
  switch, no starting window, no SystemUI bar-hide/fold race for the
  composer entry (ADR-0058's hide machinery no longer applies to
  these entries; the activity fallback still uses it).
- No disk round-trip before Send; the screenshot lives in memory as
  an `ARGB_8888` copy (recycled on dismiss/send).
- Overlay windows need no permission beyond the already-granted
  AccessibilityService / VoiceInteractionService binding; the
  activity fallback covers hosts that reject `TYPE_ACCESSIBILITY_OVERLAY`.
- The composer chrome (motion, crop, dock, hold-to-talk, ADR-0094 bar)
  is unchanged — `ComposerContent` is shared by all three hosts
  (activity, overlay, assistant session).
- Open: beyond-LAN sync reachability and per-release re-verification
  remain tracked in `TASKS.md` §M3/§M4 (unrelated to this ADR).