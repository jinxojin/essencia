# ADR-0012: Capture accessibles — Essential Key/hotkeys, notification, default assistant

- **Status:** Accepted (2026-12-11, maintainer direction; patterns studied
  from the X0D4N/Open-Essential reference repo — concepts only, no code copied)
- **Extends:** ADR-0010 (automatic processing: every surface below ends in
  the same save → enqueue → foreground process flow).

## Decision

Expose capture through platform surfaces beyond the in-app compose tab:

1. **Essential Key / volume hotkeys** via an `AccessibilityService`
   (`canRequestFilterKeyEvents=true`, `canRetrieveWindowContent=false` —
   the service never reads screen content, text, or passwords):
   - Essential Key (scanCode 250, keyCode 0 on current Nothing phones):
     double-press → screenshot capture, triple-press → note compose,
     long-press (600 ms) → voice capture.
   - Volume-down (any phone): double-press → screenshot, long-press →
     voice; single press keeps adjusting volume (first press is not
     consumed). Toggleable, on by default when the service is enabled.
   - Single-press Essential Key stays system-owned (Essential Space) in
     this slice: no Shizuku/`pm disable` flows (separate ADR if ever).
   - Screenshots use `takeScreenshot()` (API 30+) → content-addressed
     blob → `CaptureKind::Screenshot` via new core FFI
     `save_image_capture` → auto-process queue. No UI is stolen; the
     capture completes silently with haptic confirmation.
2. **Capture notification** (opt-in, default off): a low-importance
   ongoing notification with Note / Voice / Screenshot actions, posted
   only while its Settings toggle is on (reposted on app launch).
   Screenshot action routes through the accessibility service instance
   when enabled, else explains itself.
3. **Default digital assistant**: a `VoiceInteractionService` trio
   (service + session service + recognition service). Sessions honor a
   pref action — voice (default), note, or screenshot-via-service —
   then open the app at that mode. The recognition service honestly
   declines (`ERROR_CLIENT`): Essencia is a capture app, not a
   speech-to-text provider for other apps. An `ACTION_ASSIST`
   intent-filter on the main activity covers the activity route.
4. **Image share-sheet**: `ACTION_SEND`/`SEND_MULTIPLE` `image/*`
   intents save image captures through the same core FFI and queue.

## Privacy invariants

- Accessibility config retrieves no window content and requests no
  events beyond `typeWindowStateChanged` (package name only, in memory,
  to label screenshots with their source app).
- Key events are classified on-device and discarded; nothing is logged
  or uploaded. The notification is user-enabled only (battery/silence).

## Consequences

- New Android surfaces: `essentialkey/` (service, gesture classifier,
  accessibles prefs), `assistant/` (voice-interaction trio),
  `capture/CaptureNotification.kt` + action receiver, Settings
  CAPTURE section (service status/deep-link, volume toggle, assist
  action pills, default-assistant deep-link, notification toggle).
- Gesture classification is a pure Kotlin state machine (injected
  timestamps) with JVM tests; timings follow the reference mechanics
  (hold 600 ms, double window 350 ms).
