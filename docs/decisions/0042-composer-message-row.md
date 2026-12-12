# ADR-0042: Composer as a message row (mode toggle + yellow send)

Status: Accepted (2026-12-12). Amends ADR-0039/0040/0041
(presentation and in-sheet mode switching; flow unchanged).

## Context

Maintainer direction (2026-12-12): the sheet's title header and
Cancel button are noise, saving should read as sending, and the
user should be able to switch text ↔ voice inside the sheet
instead of backing out and re-gesturing.

## Decision

- **No "Screenshot note"/"Screenshot voice" header, no Cancel
  button.** Dismissal is tap-outside-the-sheet or system Back
  (ADR-0040), as before.
- **One row, message-composer shape:** mode toggle at the left
  (microphone glyph in text mode, keyboard glyph in voice mode,
  48dp hit area), the text field / recording timer filling the
  middle, and a **yellow send icon button** at the right
  (`essentialYellow` fill, `essentialYellowInk` plane glyph,
  `ic_send`) — the sheet's one Execute. Disabled (blank text /
  not recording / saving) it is `surfaceRaised` with a muted
  glyph. In voice mode send = stop + attach (the old Stop action);
  in text mode send = `setCaptureText` (the old Save note action).
- **Modes switch in-sheet:** the starting mode still comes from
  the gesture; the toggle flips `composerMode` state without
  finishing. Draft text is hoisted so text → voice → text keeps
  it. Switching away from voice discards the in-progress recording
  (`DisposableEffect` stops the recorder; `stop()` is idempotent),
  matching the old Cancel/Back semantics. Entering voice (including
  via toggle) auto-starts recording after the permission prime,
  as before.
- **Equal heights kept** (ADR-0041): text mode carries an
  equaliser spacer under its row matching voice mode's hint line,
  so both sheets are the same height with the toggle/field row at
  the same y in both modes (tuned on device).
- New bundled glyphs: `ic_send`, `ic_microphone`, `ic_keyboard`.
  The denied-mic state keeps the toggle (back to text is the way
  out) beside the explanation; the error state's Close button is
  unchanged.
