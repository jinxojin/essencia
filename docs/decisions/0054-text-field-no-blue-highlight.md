# ADR-0054: Text fields drop the blue focus highlight

Status: Accepted (2026-12-12). Amends ADR-0042 composer field.

## Context

Maintainer report (2026-12-12): the composer text input highlights
blue when focused — out of design token. Two sources: the
`focusRing` token border (#2563EB/#3B82F6) on the composer's
`EssenciaTextField`, and the Material-default purple/blue text
selection colours (the design system sets no `colorScheme`, so
M3 defaults leak stock look into every field).

## Decision

- **Composer field**: `focusedBorderColor = dividerStrong` — the
  focused border is the strong monochrome hairline (one step up
  from the unfocused `dividerSubtle`), no blue anywhere.
- **`EssenciaTextField` selection colours are tokenised by
  default**: handle `textPrimary`, background
  `essentialYellowSurface` (was Material purple/blue). Applies
  to every field using the primitive (search dock, settings) —
  the primitive should never render stock M3 colours; per-field
  `selectionHandleColor`/`selectionBackgroundColor` overrides
  remain available.
- The `focusRing` token itself is untouched (other surfaces may
  still use it deliberately); this removes it from text fields.
