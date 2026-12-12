# ADR-0071: Light-mode highlights are grey, not black

Status: Accepted (2026-12-12), Light value amended by ADR-0072
(`#CCCCCC → #999999` via new `greyStrong` token). Maintainer direction.

## Context

Maintainer (2026-12-12): "in light mode, highlighted elements are
always black and nothing else, I want it to be mostly grey."

Selected/highlighted states were monochrome inversions drawn from
`textDisplay`/`textPrimary`: in Light that is a near-black block
(`#111111`/`#1C1C1C`) with near-white ink — the most saturated,
heaviest shape on every Light screen (selected dock tab, Library
filter pill, theme/assistant pills, every Primary button, switch-on
tracks).

## Decision

- New semantic tokens `highlightFill` / `highlightInk` on
  `EssenciaColorPalette`, replacing the scattered
  `textDisplay`/`textPrimary`/`background` inversion sites:
  Primary buttons, selected `EssenciaPill`s (compact and regular),
  the selected dock tab, and the switch-on track.
  - **Light:** fill `#CCCCCC` (the existing `dividerStrong` grey — a
    mid grey already in the tier system), ink `#1C1C1C`.
  - **Dark:** fill `#EDEDED`, ink `#111111` — the previous light-fill
    inversion, unchanged in character.
  - **ExtraDark:** fill `#EDEDED`, ink `#000000`.
- Execute (Essential Yellow) and Signal Red semantics are untouched;
  this only retires the black inversion as the "selected" voice.

## Consequences

- `highlightFill`/`highlightInk` are **mobile-only additions** to
  `Tokens.kt`: desktop `TOKENS.toml` has no such keys yet, and this
  repo's lead does not edit the desktop repo. `TokensParityTest`
  only asserts fields present in the TOML, so parity is unaffected;
  aligning desktop (adding the tokens there and mirroring) is a
  coordination item. Token values that *do* exist in the TOML are
  unchanged.
- Dark-mode selected fills shift `#FFFFFF → #EDEDED` at the Pill/
  Primary sites (BottomBar already used `#EDEDED`). Paparazzi
  verification passes unchanged (the shade delta is within the
  goldens' tolerance/no golden pins a Pill/Primary fill); Light
  golden coverage did not previously exist for these controls —
  device-verified in Light instead.
