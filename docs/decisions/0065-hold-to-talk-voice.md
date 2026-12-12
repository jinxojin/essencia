# ADR-0065: Hold-to-talk voice submit on key lift

Status: Accepted (2026-12-12). Amends ADR-0042/0048 composer send flow
for held voice entries only.

## Context

Maintainer request (2026-12-12): voice capture from the Essential
Key should be push-to-talk — recording starts as usual, the user
keeps holding the button while speaking, and the capture submits
the moment the button/power key is lifted. Toggleable, default on.
It must never apply to text capture, nor to voice reached by
switching modes in-sheet from a text capture.

## Decision

- **Setting**: "Hold to talk" switch in Settings > Capture
  (`capture_accessibles.hold_to_talk`, default **on** via
  `CaptureAccessibles.holdToTalk`).
- **Arming is entry-scoped**: a push-to-talk session is armed only
  when ALL of these hold: setting on, resolved action is
  screenshot+voice, and the entry began while its key was still
  held — the Essential Key / volume hold-timeout path
  (`perform(fromHold = true)`) or the power-button assistant path
  (`EssenciaAssistSession`, bare `ACTION_ASSIST`, both passing
  `holdToTalk = true` with source `POWER_BUTTON`). Tap-entry voice
  (double/single-press decisions, which fire after the key is
  already up, and the notification action) never arms.
- **Latch, not a callback**: `capture/PushToTalk.kt` is a
  single-session process-global `StateFlow` latch keyed by a
  session id + arming source. Arm happens in `captureScreen`
  before the screenshot delay; the matching key-lift
  (`EssentialKeyService.onKeyEvent` ACTION_UP for Essential/volume;
  POWER observed-not-consumed for power) sets `released = true`
  permanently for that session. A lift during the screenshot
  wait/decode therefore still submits as soon as recording starts.
  Only the arming source can release; re-arming resets; disarm
  (screenshot failure, composer dispose, cancel) ends the session.
- **Submit reuses the send path**: `VoiceComposer` extracts one
  `submitRecording()` (stop → finalize WAV → save+attach → exit
  slide) used by both the yellow send button and the latch
  observer; a recording-start check covers the already-latched
  case. The button remains the fallback when the lift is never
  observed.
- **Text is unreachable**: text entries never arm (action check in
  `captureScreen`), and `ComposerContent` passes the session id to
  `VoiceComposer` only when the *initial* mode was voice — a
  text→voice in-sheet switch always gets session 0 (classic
  tap-send). Leaving voice mode disposes the collector and
  disarms; a cancel (Back) disarms before the reverse exit so a
  late lift cannot save a cancelled capture.
- **Power-key honesty**: Android gives apps no guaranteed
  power-release event. POWER UP is observed in the accessibility
  key filter (never consumed), plus a non-programmatic
  `VoiceInteractionSession.onHide` as a second channel into the
  same latch. If an OEM delivers neither, that entry behaves as
  classic tap-send — never worse. Physical-hold verification on
  the Nothing phone is the maintainer's device check.
