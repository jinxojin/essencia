# ADR-0026: Grey icon transport at the left corner; player below SUMMARY

Status: Accepted (2026-12-11). Amends ADR-0025's transport styling
and the player placement from ADR-0022.

## Decision

- The yellow-dot transport (ADR-0025) is reverted to the regular
  grey SVG icon button (`ic_play`/`ic_pause`, `textMuted` tint —
  the readout's grey), kept at the left corner: the 48dp target
  sits at the row's start with the glyph flush to the content's
  left edge, aligned with the seek rail's start.
- The `MM:SS / MM:SS` readout stays at the row's right corner.
- The whole player moves below the SUMMARY section in the
  inspector (after the summary text, before body/transcript), so
  the AI summary reads first and the original audio follows it.
  With no summary, the player sits directly under the title/image
  at normal section spacing.

Device-verified: grey play/pause glyphs toggling flush-left,
readout at the right corner, player below SUMMARY.
