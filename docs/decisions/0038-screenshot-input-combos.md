# ADR-0038: Screenshot actions always continue into text/voice input

Status: Accepted (2026-12-11). Supersedes the action vocabulary of
ADR-0037 (configurable gestures) and the plain actions of ADR-0012.

## Context

Maintainer direction: a bare screenshot (saved silently, processed
by vision alone) is not a wanted capture action, and neither is a
bare voice note from a gesture. Every screenshot gesture must
continue into user input on the same capture; "Open note" was
additionally hollow since ADR-0017 removed in-app compose (it only
opened the app).

## Decision

New action vocabulary everywhere gestures/entries resolve actions
(Essential Key, volume-down, capture notification, assistant):

- **Screenshot + text** — screenshot saved first, then the app
  opens with a composer sheet (image preview + text field) attached
  to that capture; Save writes title/body (`set_capture_text`) and
  enqueues processing. Dismissing keeps the bare screenshot
  unprocessed (manual Process from its inspector still works).
- **Screenshot + voice** — screenshot saved first, then recording
  starts immediately and attaches to the same capture on Stop
  (`attach_audio_to_capture`); the pair processes in one pass
  (vision + transcription pipeline inputs already combine).
- **Open Essencia** — opens the app, captures nothing (the renamed
  legacy "note" mode).
- **None**, and single-press-only **Assistant action** (defers to
  the assistant-action setting, redefined over the same three
  actions).

Plain screenshot and plain voice gesture actions are removed.
Legacy stored values normalize on read (screenshot → +text, voice →
+voice, compose/note → open app) in `CaptureAccessibles`, and the
gesture defaults become hold → screenshot+voice, double →
screenshot+text, triple → open app (single → assistant action).

The standalone voice-note path remains only where it is not a
screenshot/gesture action: the legacy `MODE_VOICE` intent mode
(assistant fallback/QS-style entries) still records a plain voice
note. Gesture pre-warm (ADR-0033) follows the resolved combo.

Selector labels omit the word "Screenshot" (maintainer amendment
same day): the gesture picker, the Assistant-action pills, the
volume description, and the notification actions read simply
**Text / Voice / Open** — the functions still screenshot first;
the shorter wording just saves space in the hotkey selectors.
