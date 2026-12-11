# ADR-0022: Inline voice-memo player in the inspector + Essential Yellow restoration for AI/Execute surfaces

Status: Accepted (2026-12-11). Extends ADR-0020 (inspector anatomy) and
ADR-0013 (desktop IA parity); no wire/schema change.

## Context

The mobile inspector showed voice captures as a dead `VOICE <duration>`
chip — the memo could not be listened to in-app at all. The desktop
inspector (`open-essential/src/ui/views/inspector.rs`
`voice_memo_player`) has an inline player for exactly this: Play/Pause,
a mono `MM:SS / MM:SS` readout, and a full-width seek slider, rendered
only when the capture has a locally saved WAV.

Separately, the Essential Yellow applications the desktop design
system codes for AI-activity and execution surfaces had drifted out
of the mobile UI: the tokens exist (`essentialYellow`,
`essentialYellowText`, `essentialYellowSurface` in all three
palettes) but mobile rendered the AI-processing badge monochrome,
the download progress fill monochrome, and the inspector Process
button as Ghost — yellow appeared only on the pairing Execute.

## Decision

**Voice memo player** (`library/VoiceMemoPlayer.kt`, desktop parity):

- Gated on a locally playable file, resolved by
  `resolvePlayableAudio`: the device-local `audio_path` when it
  exists, else the synced `audio_asset` blob under `files/blobs/`.
  The cue line mirrors desktop copy — `<duration> voice memo · saved
  locally`; with no local file the cue reads `not on this device`
  and no player is offered (never fabricate playback).
- Row 1: **Play** (`Primary`) / **Pause** (`Secondary`, desktop's
  exact variant mapping) + spacer + mono muted tabular
  `MM:SS / MM:SS` readout (desktop `format_mm_ss` semantics:
  truncated seconds, minutes count past an hour; live MediaPlayer
  duration wins, the stored `audio_duration` label is the fallback
  total before prepare completes).
- Row 2: full-width seek bar in desktop `audio_seek_style` geometry
  — 4dp pill rail, Essential Yellow passed portion, 14dp round
  handle with a 1dp `essentialYellowInk` outline. Drawn directly
  (tap jumps, drag scrubs, release commits) because M3 1.3's stock
  slider thumb is a vertical dash that does not match the handle
  language; the unpassed rail uses `dividerStrong` since the sheet
  background itself is `surfaceRaised`. EOF auto-pauses with the
  cursor held at the end (desktop behavior); play-at-end restarts.
- Playback is framework `MediaPlayer` (no new dependency), released
  when the sheet leaves composition.

**Essential Yellow restoration** (desktop style map, mobile surfaces):

- New `EssenciaAiBadge` (`components/Feedback.kt`) = desktop
  `ai_processing_badge`: `essentialYellowSurface` fill,
  `essentialYellowText` hairline + semibold label, solid
  `essentialYellow` 6dp dot. Used for the card + inspector
  "AI PROCESSING" states (inspector only while actually processing —
  ADR-0020's no-standing-chip rule is unchanged) and the Models
  "DOWNLOADING" state.
- `EssenciaProgressBar` fill: monochrome → `essentialYellow`
  (desktop `download_progress_fill_style`) over the existing
  `surfaceRaised` hairline track.
- Inspector **Process** (shown only while needed, ADR-0020): Ghost →
  `Execute` — the sheet's single Execute fill, "AI-proceed" per the
  compose-design reservation. Trash stays Ghost.
- Deliberate divergences kept: desktop's Execute on "+ Quick
  capture" / quick-capture Process has no mobile counterpart (no
  in-app capture, ADR-0017), and the scaffold recording chrome keeps
  the Signal Red live dot sanctioned by mobile DESIGN_SYSTEM §0.2
  (desktop's yellow RECORDING badge lives in its capture modal,
  which mobile does not have). Pairing's Execute already matches.

Pure player math (`formatAudioClock`, `audioFraction`, `audioSeekMs`,
`seekFractionFromOffset`, `resolvePlayableAudio`) is JVM-tested.
Paparazzi goldens re-recorded for the yellow badge and progress fill.
Device-verified: play/pause state flips, readout advances, tap-seek
lands mid-memo, EOF holds the cursor at the end with Play restored,
yellow Process on an idle capture, Trash-only on a completed one.
