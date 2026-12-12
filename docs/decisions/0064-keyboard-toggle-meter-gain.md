# ADR-0064: Clean keyboard toggle glyph; meter gain 3×

Status: Accepted (2026-12-12). Amends ADR-0048/0055 (meter gain) and
the glyph half of ADR-0062 (text toggle).

## Context

Maintainer on-device feedback (2026-12-12): the ADR-0062 "Tt"
letterform toggle does not look good; a clean SVG keyboard/typing
icon is needed. Separately, the recording meter's 2× display gain
(ADR-0055) is not sensitive enough.

## Decision

- **Keyboard glyph**: `ic_type` (Tt) is deleted; `ic_keyboard`
  returns redrawn — stroked rounded body with chunky filled key
  blocks (two full 4-key rows + a spacebar row), sized to read at
  24dp, unlike the original dotted-key version. Both voice-mode
  toggle sites use it; semantics ("Text input") unchanged. The
  mic glyph in text mode is unchanged.
- **Meter gain 3×**: `RECORDING_LEVEL_GAIN` 2f → 3f (display layer
  only; recorder stays raw/no-gain per ADR-0048). Unit test
  updated (`displayGainTriplesSensitivity`).
