# ADR-0023: Capture cards drop the kind label; timestamp shows time within 24h

Status: Accepted (2026-12-11). Amends the card anatomy in ADR-0013
(desktop IA adoption); inspector anatomy (ADR-0020) untouched.

## Decision

- Library cards (`DesktopCaptureCard`) and Search result rows no
  longer render the kind label (`NOTE`/`IMAGE`/`VOICE`/`WEB`). The
  capture's form is evident from the card itself (image frame,
  voice duration cue, title/preview); repeating it as meta text was
  redundant. The Library **filter pills** keep their kind labels
  (they are controls, not decoration), as does the inspector meta
  line.
- The card meta stamp (`captureCardMetaDate`) is relative to a
  rolling 24-hour window: a capture made within the last 24 hours
  shows just its capture time (`HH:mm`); older captures show the
  date (`d MMM`). The clock is injectable (`now` parameter) so
  Paparazzi goldens pin both branches deterministically instead of
  flipping as wall time passes. Search rows use the same stamp.

Verified on device (Library times top-right, Search rows meta line
time-only for today's captures) and by golden/JVM tests for both
branches.
