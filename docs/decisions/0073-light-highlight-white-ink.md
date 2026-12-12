# ADR-0073: White ink on the Light highlight grey

Status: Accepted (2026-12-12). Amends ADR-0071/0072's Light ink.
Maintainer direction, with measured trade-off recorded.

## Context

Maintainer (2026-12-12), after ADR-0072 darkened Light's
`highlightFill` to `#999999`: "change the inner text to be white,
contrast is being lost here."

Measured pairings on `#999999` (WCAG relative luminance):
white `#FFFFFF` = **2.85:1**; previous ink `#1C1C1C` = **5.98:1**.
White therefore *lowers* measured contrast and sits below the
WCAG AA 4.5:1 target for small text (pills/tabs at 11–14sp). The
maintainer was offered the contrast-safe alternatives (darken the
fill to `#595959` for ~7:1 with white, or `#737373` for ~4.7:1)
and chose to keep `#999999` with white ink.

## Decision

- Light `highlightInk`: `#1C1C1C → #FFFFFF`. Fill unchanged
  (`#999999`, ADR-0072). Applies everywhere `highlightInk` is read:
  Primary button labels, selected pill text, selected dock-tab
  icon/label. (The switch thumb already renders the light
  `background` token and is unchanged.)
- Dark/ExtraDark (`#EDEDED` fill, dark ink) unchanged — white ink
  there would be illegible.
- This is a recorded maintainer override of the AA target for
  selected-state text in Light, not a claim that white-on-grey
  has better measured contrast. If readability on device proves
  poor in practice, the fallback already identified is darkening
  the fill one further level (`#737373` or `#595959`) rather than
  reverting the ink.

## Consequences

- ParityTest unaffected (mobile-only token values; no TOML fields
  changed). Goldens unaffected (Dark unchanged).
