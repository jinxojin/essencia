# ADR-0046: Composer is a floating dock; no "saved" toast

Status: Accepted (2026-12-12). Amends ADR-0040/0042/0045
presentation.

## Context

Maintainer direction (2026-12-12): make the composer panel a
floating dock like the search-input dock, drop the
"Screenshot saved" popup (the user pressed the key — they know),
and make the send icon yellow with a yellow outline on the dock.

## Decision

- **Floating dock geometry**, mirroring the search dock
  (`components/BottomBar.kt`): the sheet becomes a stadium
  (`CircleShape`) on `surfaceRaised`, detached from the screen
  edges by the dock's token margins (`md` sides, `sm` below —
  on top of the existing IME/navigation clearance, so when the
  keyboard is up the dock floats just above it, as the search
  dock does). Window remains the ADR-0045 partial-height window
  wrapping this dock; margins are window-internal padding, so
  the frame-based bar behaviour is unchanged.
- **Yellow outline**: `1.dp` `essentialYellow` border around the
  stadium (the dock's hairline, recoloured — the one sanctioned
  border colour deviation, per maintainer direction).
- **Send always yellow**: solid `essentialYellow` fill in both
  states (ADR-0042 had grey when disabled); disabled now differs
  only by glyph tone (translucent ink vs solid ink).
- **No success toast**: the service's `toast("Screenshot saved")`
  is removed. The composer opening / capture landing in Library
  is the feedback; failure toasts ("could not be saved", "workspace
  is not open yet", etc.) remain.

Equal Text/Voice heights (ADR-0041/0042) are unaffected: margins
apply identically in both modes.
