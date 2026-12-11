# ADR-0037: Configurable Essential Key gestures

Status: Accepted (2026-12-11). Extends ADR-0012 (capture
accessibles) and ADR-0011/0033 (gesture pre-warm follows the
resolved action, unchanged).

## Decision

Each Essential Key press pattern is independently assignable in
Settings > Capture ("Essential Key presses" card): **single press,
press and hold, double press, triple press**. Actions: Voice memo,
Screenshot, Open note (compose), None — plus "Follow assistant
action" for single press only, which preserves the pre-existing
behavior (the single press defers to the Assistant action setting).

- Storage: `essential_single|hold|double|triple` strings in the
  existing `capture_accessibles` prefs (`CaptureAccessibles`).
  Defaults are exactly the old hardcoding (single → assistant
  action, hold → voice, double → screenshot, triple → compose), so
  upgrading changes nothing until the user edits.
- Resolution: `KeyGestureClassifier` gains hold/multi-press
  providers (defaults keep the classic mapping, so volume-down is
  untouched and existing tests pass unchanged); the service maps
  stored strings to actions, with "none" swallowing the gesture.
- Single press stays gated on the Essential Space handlers being
  freed (ADR-0012 wizard): while un-freed the row is disabled with
  an explanatory caption, and the service still resolves single to
  null regardless of stored value.
- UI: one tappable row per gesture (label + tabular-mono current
  action + chevron) opening a picker sheet with a check on the
  current action (new `ic_check` glyph). Gesture pre-warm
  (ADR-0033) keys off the resolved action in `perform()`, so a
  remapped double-press-to-voice warms identically.
