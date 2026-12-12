# ADR-0049: Nothing-style capture presentation with cropping

Status: Accepted (2026-12-12). Amends ADR-0040/0042/0045/0046
presentation. Supersedes ADR-0045's partial-height window.

## Context

Maintainer direction (2026-12-12): reference Nothing's Essential
Capture flow — on capture, the screen shrinks slightly with black
space on all four sides, the composer sits underneath, and the
screen becomes an image the user can crop to help AI processing.

## Decision

- **Fullscreen black window** (opaque, `windowBackground` black;
  surround drawn with the ExtraDark token so it is pure black in
  every palette). The partial-height window of ADR-0045 is gone;
  its black-bar problem does not apply because the presentation
  *is* black now, bars included (light icons always).
  edge-to-edge restored for bar appearance; launch still uses
  `FLAG_ACTIVITY_NO_ANIMATION` (ADR-0044) and the shrink-in is an
  in-window Compose animation instead of a window transition.
- **Shrink-inset animation**: the screenshot starts full-bleed
  and animates (critically-damped spring) to inset margins —
  `md` sides, status-bar + `sm` top, `sm` above the dock —
  leaving black on all four sides.
- **Croppable image**: the fitted screenshot carries a crop
  rectangle (initially full frame): drag corners to resize,
  drag inside to move, drag outside to start a new selection;
  outside-crop dimming, yellow frame + corner handles, minimum
  size 10%. Pure normalised geometry (`CropRect.kt`) is
  JVM-tested.
- **Crop replaces the blob**: on send in either mode, a touched
  crop is rasterised and swapped in via the new core FFI
  `replace_capture_image` (hash-addressed like
  `save_image_capture`; the old blob file is collected when no
  live capture references it). Phone and desktop AI therefore
  both process exactly the cropped region; an untouched crop
  keeps the original full-frame blob byte-for-byte.
- Dismissal is Back (or send) — the fullscreen window has no
  tap-outside (the ADR-0045 `ACTION_OUTSIDE` machinery is
  removed). Everything else (message-row dock, mode toggle,
  yellow send, level dots, equal heights) is unchanged.
