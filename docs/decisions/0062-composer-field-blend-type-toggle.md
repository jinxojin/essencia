# ADR-0062: Composer field blends into the dock; Tt text toggle

Status: Accepted (2026-12-12). Amends ADR-0042/0046/0054 composer details.

## Context

Maintainer on-device feedback (2026-12-12): (1) the composer text
field's background reads as a nested box inside the floating dock —
it should match the dock's own background; (2) the keyboard toggle
glyph is not readable at 24dp — a letterform toggle (e.g. "Tt")
would be legible.

## Decision

- **Field blend**: the composer `EssenciaTextField` passes
  `containerColor = surfaceRaised` (the dock fill) and
  `unfocusedBorderColor = surfaceRaised`, mirroring the search
  dock's blend (ADR-0016). Unfocused, the field is invisible — the
  dock's yellow hairline is the only chrome. Focused, the border
  remains the monochrome strong divider hairline (ADR-0054; never
  the blue focus ring). Text/cursor/selection colors unchanged.
- **Tt toggle**: new bundled `ic_type` vector — stroked capital T
  and lowercase t letterforms (round caps/joins, system-tinted) —
  replaces `ic_keyboard` (deleted) in both voice-mode toggle sites
  ("Text input"). The mic glyph in text mode is unchanged; the
  pair now reads "type vs voice" at a glance. Semantics
  ("Text input" / "Voice input") unchanged.
