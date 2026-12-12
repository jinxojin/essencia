# ADR-0072: One darker grey level for highlights (`greyStrong`)

Status: Accepted (2026-12-12). Amends ADR-0071's Light value.
Maintainer direction: "one level of darker shade of grey … add it
to the color/design system and update highlighted elements."

## Context

ADR-0071 set Light's `highlightFill` to `#CCCCCC` (the
`dividerStrong` grey). On device it read too light against the
Light scaffold (`#F2F2F2` background, `#EAEAEA` dock, white cards) —
selected pills/tabs needed one more step of presence.

## Decision

- New palette token **`greyStrong`** — one neutral grey level darker
  than `dividerStrong`, defined in all three palettes:
  Light `#999999`, Dark `#555555`, ExtraDark `#4D4D4D`. It is the
  strongest grey *fill* tier in the system (text tiers remain
  separate tokens).
- Light `highlightFill` moves `#CCCCCC → #999999` (the `greyStrong`
  level); `highlightInk` stays `#1C1C1C` (contrast on `#999999` is
  ~6:1, AA for text). Dark/ExtraDark highlights are unchanged
  (light fill) — `greyStrong` there completes the palette ladder
  for future fills.
- No component code changes: every highlighted element already
  reads `highlightFill`, so Primary buttons, selected pills/tabs,
  and switch-on tracks all darken together.

## Consequences

- Same mobile-only status as ADR-0071's tokens: `greyStrong` is
  not yet in desktop `TOKENS.toml` (this lead does not edit the
  desktop repo); `TokensParityTest` is unaffected (it only asserts
  TOML-present fields). Desktop alignment remains a coordination
  item covering ADR-0071 + this ADR together.
- The Light grey ladder is now documented end-to-end in
  DESIGN_SYSTEM.md §1: `dividerSubtle #E2E2E2` →
  `dividerStrong #CCCCCC` → `greyStrong #999999` (fills), with
  `textMuted #8C8C8C` / `textSecondary #666666` as text tiers.
