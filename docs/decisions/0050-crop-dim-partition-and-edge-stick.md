# ADR-0050: Crop dims partition; dragged edges stick at limits

Status: Accepted (2026-12-12). Bugfix amendment to ADR-0049.

## Context

Maintainer on-device report (2026-12-12), two crop defects:

1. The dimmed leftover sections overlapped where the horizontal
   and vertical bands cross, double-darkening the corners. Root
   cause: the left/right dim overlays were centre-aligned with
   the crop's height, which only coincides with the crop's
   vertical band when the crop is vertically centred; otherwise
   they overlapped the top/bottom dims (and left a strip undimmed).
2. Dragging a crop edge to/past the image limit and keeping going
   flipped the crop to the opposite side. Root cause: a corner
   dragged past the opposite edge produced a negative-size rect,
   which `clampNormRect` coerced to minimum size anchored at the
   dragged (wrong-side) coordinate.

## Decision

- **Dims partition the plane**: top/bottom bands span the full
  width; left/right bands are explicitly offset+sized to the
  crop's vertical band only. The four regions are disjoint by
  construction — uniform single-alpha dimming everywhere outside
  the crop, at any crop position.
- **Edges stick at limits**: corner drags go through the pure
  `resizeCropRect`, which clamps the dragged edge to the image
  bounds and to minimum-size distance from the opposite edge —
  pushing further does nothing instead of flipping. As a second
  line of defence, `clampNormRect` now swaps inverted edges
  before sizing, so no caller can produce a flipped rect.

Both behaviours are unit-tested at the pure level
(`CropRectTest`); visual re-verification on device pending.
