# ADR-0047: Composer dock matches search-dock height, centred

Status: Accepted (2026-12-12). Amends ADR-0042/0046 presentation.

## Context

Maintainer feedback (2026-12-12): the elements in the composer
dock were not centred, the dock was taller than the search-input
dock, and the send glyph should be darker. The off-centre row came
from the ADR-0042 equaliser spacer (empty space below the text
row) and the voice hint line below its row; the dock stood ~104dp
tall vs the search dock's 64dp.

## Decision

- **Height = search dock, 64dp**: inner vertical padding drops
  `md` → `xs` (the search row's padding), around a single 56dp
  row — the text field's natural height in text mode, an explicit
  `height(56.dp)` row in voice mode. 56 + 4 + 4 = 64, the search
  dock's inner height (ADR-0019). The equaliser spacers are gone.
- **Centred**: every row is `CenterVertically` inside symmetric
  `xs` vertical padding, so toggle, field/timer block, and send
  sit on the dock's vertical centre in both modes.
- **Voice hint folds into the row**: timer + hint stack in the
  weighted middle column (hint ellipsized to one line), centred
  as a block within the 56dp row, instead of a line below it.
- **Send glyph solid ink in both states**: the translucent-ink
  disabled fade (ADR-0046) read too faint; the plane is
  `essentialYellowInk` on the yellow fill, enabled or not.

Text/Voice dock heights remain equal (single-row geometry in
both modes), now also equal to the search dock's.
