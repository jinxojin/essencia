# ADR-0048: Recording indicator is the desktop yellow-dots level meter

Status: Accepted (2026-12-12). Amends ADR-0042 presentation.

## Context

Maintainer direction (2026-12-12): reference the desktop's
animation system and microphone recording indicator — yellow dots
— in the mobile composer. Desktop reference (read-only study of
`open-essential`): the Quick Capture recording strip shows a live
`MM:SS` and a 12-segment RMS meter (Essential Yellow lit cells
over `divider_strong`), level polled per frame from the recorder's
normalised RMS while springs animate; its motion engine is token
springs (SNAPPY 520 / DRAWER 380, settled = 0% CPU, reduced
motion snaps instantly).

## Decision

- **Recorder exposes live level**: `VoiceRecorder.inputLevel` —
  normalised RMS (`sqrt(mean((sample/32768)²))`, clamped `0..1`,
  no gain) of the latest captured buffer, updated per buffer on
  the recording thread, zeroed on stop. Same level semantics as
  the desktop meter (independently implemented; pure
  `frameRmsLevel` unit-tested).
- **`RecordingLevelDots`** (new shared composable): 12 dots
  (`sm` circles, `xs` spacing), lit = `ceil(level × 12)` —
  Essential Yellow lit, `dividerStrong` unlit. The level is
  smoothed with a critically-damped spring
  (`DampingRatioNoBouncy`, `StiffnessMedium` — the desktop
  token stiffness range without the desktop's underdamped
  overshoot, per the mobile motion law; system reduced-motion
  duration scaling snaps it). Pure `litRecordingDots` mapping
  unit-tested.
- **Composer voice mode**: the single Signal-Red dot is replaced
  by timer + dots (desktop order), polled at 20Hz while recording
  and smoothed by the spring — animation runs only while a
  recording is live (desktop's `is_active_pulse` shape). Colour
  semantics follow ADR-0022: yellow carries activity state; the
  scaffold's standalone-voice chrome keeps its red dot (recorded
  divergence, unchanged).
