# ADR-0102: Power-button assistant is tap-to-talk; hold-to-talk governs the Essential Key only

Status: accepted (2026-12-15 maintainer decision, device-verified incident)

## Context

ADR-0065 armed push-to-talk for power-button voice entries too:
long-press power (assistant), speak while still holding, lift to
submit — the system session hide on lift released the latch.

Device verification 2026-12-15 showed the flaw: with hold-to-talk
on, the maintainer kept holding POWER through a spoken sentence
(>10 s) and **the phone restarted** — Android's hardware
forced-reboot threshold for a continuous power hold. The app
cannot override that threshold (power key events are not
deliverable to third-party accessibility services), and Nothing
OS session-hide on lift was already documented unreliable
(fallback to the send button was the designed degradation). A
normal dictation sentence is routinely longer than the threshold,
so power hold-to-talk is a trap, not a feature.

## Decision

- **Power-button entries never arm push-to-talk**, regardless of
  the Hold-to-talk setting. Long-press power → let go immediately
  → composer opens hands-free → speak any length → tap the yellow
  send button. (`AssistServices` passes `holdToTalk = false`; the
  session `onHide` release path is removed.)
- **Hold-to-talk keeps governing the Essential Key hold**
  (ADR-0065 unchanged there — that behaviour/motion is frozen):
  hold → speak → release submits; toggle off = tap-send.
- **Settings copy states the split** (power always tap-sends;
  holding power can restart the phone).
- Volume-down push-to-talk (if armed elsewhere) is unaffected.

## Consequences

- Power dictation of any length is safe; the cost is one tap to
  send (previously the *fallback* path, now the only path).
- DEVICE_VERIFICATION power row rewritten to the tap-to-talk
  expectation (release finger at once, speak >10 s hands-free,
  tap send completes; no restart).
- A future incremental-recording persistence feature (so even a
  reboot mid-capture loses nothing) remains possible but is no
  longer needed to make the power path *usable*.

## Rejected alternatives

- **Keep power hold-to-talk with a shorter arming window:**
  any required hold still races the reboot threshold and the
  unreliable lift signal; solves nothing.
- **Intercept the power key via accessibility filter:** KEYCODE_POWER
  is not delivered to third-party services; not implementable.
