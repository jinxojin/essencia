# ADR-0051: Composer motion — shrink-in, dock glide, slide-right exit

Status: Accepted (2026-12-12). Amends ADR-0049 presentation.

## Context

Maintainer direction (2026-12-12): reference Nothing's capture
choreography — the screen shrinks on capture, the composer glides
in, and on send the whole presentation is pushed to the right.

## Decision

Three in-window motions (the window transition itself stays
instant per ADR-0044; all movement is Compose-side):

- **Screen shrinking**: the fitted screenshot starts scaled to
  full screen width and springs (critically damped, medium
  stiffness) down to its inset fit — a scale about its own centre
  replaces ADR-0049's padding-inset animation, so the screen
  visibly shrinks into the black frame instead of reflowing.
- **Dock gliding**: the dock enters with a 48dp rise + fade on
  the same spring, alongside the shrink.
- **Slide-right exit**: on send success (both modes), the whole
  presentation (image + dock) animates `translationX` across the
  screen width with a slight fade (`tween(300ms,
  FastOutSlowInEasing)` via `Animatable`), and only then does the
  activity finish. Inputs are busy-guarded during the exit.

Crop geometry, heights, and all save paths are unchanged; the
shrink animation runs ~300ms once per entry (settled = static,
0% CPU, desktop `is_active_pulse` shape). Host-verified only —
on-device feel check pending.
