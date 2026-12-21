# ADR-0051: Composer motion — shrink-in, dock glide, slide-right exit

Status: Accepted (2026-12-12). Amends ADR-0049 presentation.

## Context

Maintainer direction (2026-12-12): reference Nothing's capture
choreography — the screen shrinks on capture, the composer glides
in, and on send the whole presentation is pushed to the right.

## Decision

Three in-window motions (the window transition itself stays
instant per ADR-0044; all movement is Compose-side):

- **Screen shrinking**: the fitted screenshot starts scaled to
  full screen width and springs (critically damped, medium
  stiffness) down to its inset fit — a scale about its own centre
  replaces ADR-0049's padding-inset animation, so the screen
  visibly shrinks into the black frame instead of reflowing.
- **Dock gliding**: the dock enters with a 48dp rise + fade on
  the same spring, alongside the shrink.
- **Slide-right exit**: on send success (both modes), the whole
  presentation (image + dock) animates `translationX` across the
  screen width with a slight fade (`tween(300ms,
  FastOutSlowInEasing)` via `Animatable`), and only then does the
  activity finish. Inputs are busy-guarded during the exit.

Crop geometry, heights, and all save paths are unchanged; the
shrink animation runs ~300ms once per entry (settled = static,
0% CPU, desktop `is_active_pulse` shape). Host-verified only —
on-device feel check pending.

## Amendment (2026-12-21): sequential send-exit + composer stabilization

- **Sequential send-exit** replaces the single slide-right layer:
  the dock glides out first (0–200ms), the shrunk screenshot slides
  right next (55–285ms), and the stationary black backdrop fades
  underneath last (115–285ms); the host finishes at 285ms. Per-layer
  `Animatable`s; inputs stay busy-guarded throughout.
- **Real viewport bounds**: the exit translation and the crop-area
  screen geometry use `WindowManager.currentWindowMetrics` (API 30+,
  minSdk 31) with max-latched `onSizeChanged`, so the adjustResize
  keyboard shrink can never shorten the exit. The viewport pixels are
  consolidated once above `startScale` in `CropImageArea`.
- **Frozen bottom inset**: the dock's bottom clearance freezes at its
  exit-start value so the IME hide cannot slide it mid-exit. Overlay
  hosts pass `respectNavigationBarInset = true` (their windows draw
  beside the live nav bar); the Activity host keeps the IME-only
  clearance (ADR-0058/0059).
- **Cancel hang fix**: no-image cancels finish on the dock leg alone
  (`shouldFinishCancel`) — the image leg never runs there, and the old
  gate hung until the 1200ms fallback. Tap-outside dismisses no-image
  entries; text entries auto-focus and take the IME Send action.
- **Send hardening**: the text save path runs under `NonCancellable`
  so a mid-save cancel cannot strand the busy guard or leak the temp
  JPEG; save failures toast honestly and keep the draft. Voice-start
  failures toast and fall back to text; mic-denied copy adapts to
  image presence and re-ask availability (`micDeniedMessage`).
- Crop drag is locked whenever the handles are hidden (entry
  unsettled, cancel reverse, or exit), and the overlay hosts no
  longer recycle bitmaps that may still be composed or mid-save on
  `Dispatchers.IO` (strictly local unshared recycles remain).
