# ADR-0061: More air around the shrunk image; rounded crop frame

Status: Accepted (2026-12-12). Amends ADR-0060 presentation.

## Context

Maintainer on-device feedback after ADR-0060 (2026-12-12):
overall smoother, but (1) the cropper's corner radius was not
increased enough, and (2) the shrunk image is too cramped
against the screen edges/dock — more padding/spacing outside
it, even at the cost of a smaller image.

## Decision

- **Padding**: crop area insets go `md/sm` → `xl` sides (24dp),
  `lg` top/bottom (16dp). The fit rect (and alignment math via
  matched pad tokens) absorbs this; the image sits smaller with
  black breathing room on all sides.
- **Frame radius**: the yellow crop frame is now a rounded rect
  — 38dp at full-frame (matching the image clip), 24dp for
  partial crops, clamped to half the smaller dimension. The
  image-surface clip stays at the 38dp display radius: it is
  the largest radius whose circle still covers the screenshot's
  SysUI corner-fill (clip centre == display corner centre);
  larger radii would re-expose grey fill along the edges.
  Corner handles remain outside the clip (ADR-0060).
- **Opaque surface corners**: the surface canvas now fills
  black (opaque format) instead of clearing transparent —
  with the transparent window background (ADR-0060), cleared
  corners let the underlying app leak through at the image
  corners.
- **Gesture layer**: the crop drag detector moved from the
  outer box to the topmost overlay box (the AndroidView surface
  sits between them in touch dispatch order). adb synthetic
  drags (`input swipe`/`draganddrop`) do not register on the
  cropper either way — touches reach the window (transient bars
  reveal), so this may be a synthetic-event limitation;
  **physical-finger drag verified working** by the maintainer
  (2026-12-12).
- **Handles on the arc**: with rounded frame corners, handles
  at the square corners floated off the border. Handle centers
  now sit at each corner arc's midpoint (inset
  `r·(1 − 1/√2)` along the diagonal, radius clamped like the
  frame stroke), so the dots ride the border line. (A dashed
  connector from dot to border was considered and rejected —
  unnecessary once the dots sit on the line.)
