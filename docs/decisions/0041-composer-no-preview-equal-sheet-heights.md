# ADR-0041: Composer drops the screenshot preview; equal sheet heights

Status: Accepted (2026-12-12). Amends ADR-0040 (presentation).

## Context

With the ADR-0040 bottom sheet, the real screen stays visible
above the sheet — so the sheet's own screenshot preview is a
duplicate of the context already on display. It also made the two
modes different heights: text mode carried field + buttons, voice
mode only the recording row.

## Decision

- **No screenshot preview in the composer.** The capture is still
  resolved (existence check / error state unchanged); its image is
  no longer loaded or shown. The visible screen above the sheet is
  the preview.
- **Text and Voice sheets are the same height.** Voice mode gains
  an equaliser spacer under its title sized so both bottom-anchored
  sheets line up (titles at the same y), tuned on device. The
  spacer uses spacing tokens (`xxl + sm` at time of writing).
- Everything else from ADR-0039/0040 stands: standalone activity,
  translucent window, tap-visible-area cancels, save paths.
