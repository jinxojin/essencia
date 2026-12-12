# ADR-0067: Processing completion is silent

Status: Accepted (2026-12-12). Amends ADR-0020's completion-banner
rationale and the mobile-ui skill's §1.10 notice example.

## Context

Maintainer (2026-12-12): the scaffold-top banner
"Processed (image, completed, 0 task(s) created)." appearing after
every automatic capture is redundant clutter against the
minimal-screen goal.

## Decision

- `CaptureProcessor.processNote` no longer sets the success notice.
  The outcome is already legible without it: the orbiting yellow
  border stops (ADR-0066), the AI title/summary appear on the card,
  and the For You pending count updates — the banner restated all
  three, and (being never cleared) stayed on screen indefinitely.
- The one exception kept: when the CPU feature gate blocks the
  native engines and the deterministic fallback ran instead, the
  notice still fires — "Fallback used: this device lacks the ARM
  features the engine needs." — because degraded processing is not
  otherwise visible at a glance. That text is now the whole notice.
- Other notices are untouched: they confirm direct user actions
  (voice note saved, moved to trash, shared text/image saved),
  where the result is not already on screen.
