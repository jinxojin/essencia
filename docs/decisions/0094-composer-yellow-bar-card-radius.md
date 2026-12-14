# ADR-0094: Official-reference visual rework (1) — yellow composer bar, 20dp card radius

Status: accepted (2026-12-14)

## Context

The maintainer supplied official Nothing Essential Space
screenshots as design references and asked for a rework against
them. The salient deltas from our current design: the capture
composer is a **full-width Essential Yellow stadium bar** (ink
text/glyphs, ink send circle with a yellow arrow, like the
official "Noting"/voice bars) instead of our grey dock with a
yellow send circle; cards use a **large ~20-24dp corner radius**
instead of the desktop-synced 8dp; library/inspector/tasks
surfaces have their own chrome (segmented pills, red due labels,
dot-matrix summaries).

Scope decision (maintainer, 2026-12-14): **composer first**, the
global card-radius change adopted with this ADR, and the bottom
dock stays frozen. Other surfaces (Library pills/cards, task
lists, inspector) are later candidates, not this change.

## Decision

1. **Composer bar is yellow, ink-on-yellow in every palette.**
   The dock container fill is `essentialYellow` (the 1dp yellow
   hairline goes away — same colour as the fill); mode-toggle
   glyphs, the text field (container/borders blended yellow,
   ink text/cursor/selection/placeholder via new
   `EssenciaTextField` ink overrides), the voice timer, and the
   recording meter (ink lit segments over ink-alpha unlit,
   official waveform style) all render in
   `essentialYellowInk`. The send button inverts: ink circle,
   yellow forward-arrow glyph (`ic_arrow_forward`). Behaviour
   is unchanged: shrink-in/glide motion (ADR-0051–0061),
   deferred save on send (ADR-0052), in-sheet text↔voice toggle,
   hold-to-talk submit on key lift (ADR-0065), 3× meter gain
   (ADR-0064), blank-text send. The capture-design freeze is
   lifted for the composer bar's *appearance* only.

2. **Card radius 20dp, mobile-only token.** New
   `EssenciaRadius.card = 20.dp`; `EssenciaCard` (and the ADR-0066
   processing orbit, which traces the card outline) use it.
   `EssenciaRadius.medium` stays 8.dp — desktop parity test
   untouched — and still serves icon tiles, the back-header
   tile, banners, and the modal sheet's top corners. This is a
   **deliberate divergence** from desktop `TOKENS.toml`
   (register rule 5): desktop remains 8.dp until/unless desktop
   adopts its own change; revisit if desktop moves.

## Consequences

- Every card app-wide visibly rounds (Settings, Library,
  For You, pairing, trash); capture-card Paparazzi goldens
  re-recorded deliberately for the new corners.
- The composer in all three palettes reads as one yellow bar
  over the black crop surround; in Dark/ExtraDark the ink
  overrides are what make the field legible (theme
  `textPrimary` is near-white there).
- `DESIGN_SYNC.md` row "Design tokens" now records this
  divergence. No behaviour, geometry (dock height/margins,
  spacing rhythm ADR-0093), or token colours change.
