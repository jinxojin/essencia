# ADR-0031: Collapsible pack cards, floppy glyph, stacked Active models

Status: Accepted (2026-12-11). Refines the embedded Models content
(ADR-0029) and Settings root glyphs (ADR-0028).

## Decision

- **Storage root glyph is a floppy disk** (`ic_floppy`: body with
  shutter window + label cutouts and a filled slider), replacing the
  hard-drive strip (`ic_storage` deleted).
- **Pack cards start collapsed.** Each pack header carries a 48dp
  chevron toggle (`ic_chevron_down`, rotated 180° when expanded,
  `Show/Hide models in <pack> pack` semantics) that reveals/hides
  the ingredient model rows to manage (Download / progress /
  Installed + Delete). Collapsed, the card is only header +
  description + actions, so both pack boxes stay small. Starting a
  pack download auto-expands that pack so progress is visible.
- **Selected pack is a disabled button, not a chip.** The selected
  pack renders a full-width, greyed-out, unclickable "Selected pack"
  `Secondary` button (disabled) at exactly the same size as the
  full-width "Download missing" `Primary` below it; unselected packs
  show the enabled "Use this pack" there instead.
- **Active models are stacked rows.** Each task is a mono
  `TEXT`/`SPEECH`/`VISION` section label over the resolved model's
  human display name at body size, full width, hairlines between.
  (Was label-left / mono-id-right in squeezed weighted columns that
  truncated unevenly; custom overrides resolve to the imported
  model's display name, falling back to the raw ref.)

Device-verified: floppy tile, stacked Active models with display
names, collapsed Lite/Standard cards, disabled Selected-pack button
sized like Download missing, chevron expand revealing ingredient
rows with rotation + semantics flip.
