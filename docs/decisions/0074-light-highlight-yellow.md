# ADR-0074: Light highlights are Essential Yellow with ink text

Status: Accepted (2026-12-12). Supersedes the Light values in
ADR-0071 (grey highlight), ADR-0072 (`greyStrong` fill) and
ADR-0073 (white ink). Maintainer direction ("give it the yellow
color instead"), with the ink pairing corrected on measurement.

## Context

Thread of maintainer262 direction on Light-mode highlighted
elements: black inversion → grey (`#CCCCCC`) → one level darker
(`#999999`, new `greyStrong` token) → white ink → yellow.

Measured pairings (WCAG luminance):
- White on Essential Yellow `#F5C400`: **1.64:1** — illegible for
  pill/tab text at 11–14sp.
- Ink `#111111` on `#F5C400`: **11.49:1** — the same pairing
  `essentialYellowInk` already uses on Execute buttons.

The maintainer chose yellow + black ink, Light only.

## Decision

- Light `highlightFill` = `#F5C400` (the `essentialYellow` value),
  Light `highlightInk` = `#111111` (the `essentialYellowInk`
  value). Dark/ExtraDark unchanged (`#EDEDED` fill, dark ink).
- Applies everywhere `highlightFill`/`highlightInk` are read:
  Primary buttons, selected pills, selected dock tab, switch-on
  track (track only; thumb already light).
- `greyStrong` (ADR-0072) remains in the palette as the strongest
  grey fill tier, now unused by highlights; no token is removed.

## Consequences

- **Execute distinction collapses in Light:** Primary buttons now
  render identically to Execute buttons (yellow + ink). The
  max-1-Execute budget remains the consistency rule for screens,
  but colour alone no longer separates Primary from Execute in
  Light. Accepted by the maintainer direction.
- Yellow selected states in Light join the other yellow voices
  (Execute, AI badge dot, progress/seek fills, processing orbit).
- ParityTest unaffected (mobile-only token values; Dark goldens
  unchanged).
