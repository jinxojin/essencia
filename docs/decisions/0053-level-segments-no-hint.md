# ADR-0053: Square level segments; no voice hint label

Status: Accepted (2026-12-12). Amends ADR-0048/0049 presentation.

## Context

Maintainer direction (2026-12-12): remove the voice-mode hint
label ("Recording attaches to this screenshot when you send.")
from the composer, and make the level indicator squares like the
desktop's meter segments instead of round dots.

## Decision

- **Square segments**: `RecordingLevelDots` becomes
  `RecordingLevelMeter` — 12 sharp-cornered squares
  (`sm` × `sm`, no shape clip, mirroring the desktop cells'
  `radius::NONE` segment style) with the same pure
  `ceil(level × 12)` mapping (renamed `litRecordingSegments`),
  colours, and spring smoothing as ADR-0048.
- **Hint label removed**: the voice row is now just timer +
  segments in the centred 56dp row (ADR-0047 geometry
  unchanged: the segments row replaces the timer+hint column).
  The send button's meaning (stop + attach) is carried by the
  recording state itself, as on desktop's strip.
