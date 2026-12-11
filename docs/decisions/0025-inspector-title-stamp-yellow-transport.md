# ADR-0025: Inspector title-side timestamp, no memo cue, yellow-dot transport

Status: Accepted (2026-12-11). Refines ADR-0022 (player) and
ADR-0024 (inspector header removal).

## Decision

- The inspector's date stamp moves to the right side of the title
  row (same anatomy as the Library card, ADR-0023), closing the
  separate meta line. The AI-processing badge keeps its own row
  above the title while (and only while) processing.
- The `MM:SS voice memo · saved locally` cue above the player is
  removed altogether — including the "not on this device" variant;
  a voice capture without a local file simply shows no player.
- The transport is a yellow dot at the left corner: a 40dp
  `essentialYellow` circle with a 1dp `essentialYellowInk` outline
  (the seek handle's language, enlarged) carrying the ink
  play/pause glyph, in a 48dp touch target flush with the content's
  left edge — its left edge aligns with the seek rail's start.
  This replaces the grey icon transport from ADR-0024 per
  maintainer direction.

Device-verified: stamp beside the title, cue-free player,
yellow-dot play/pause toggling with advancing readout/seek.
