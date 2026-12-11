# ADR-0034: Search rows hug content; optional always-on engine

Status: Accepted (2026-12-11). Amends ADR-0023/0030 (search rows)
and ADR-0011 (idle unload).

## Decision

- **Search previews hug content.** The reserved second preview line
  (minLines = 2, ADR-0023) read as empty bottom space inside
  one-line entries, so rows looked broken rather than uniform. The
  preview now renders only when present (summary else body, capped
  at 2 lines), exactly like the Library card. Row heights vary with
  content; inter-card spacing stays uniform.
- **"Keep AI engine always on" option** (Settings > Local AI, third
  switch in the card, default off): disables the ADR-0011 120 s idle
  unload for as long as the app process lives (new `EngineAlwaysOn`
  pref, same pattern as `GesturePrewarm`). Turning it on warms
  immediately through the transport with the processor's own
  selection + CPU gate; turning it off takes effect at the next idle
  timeout. Honestly bounded by process lifetime — Android can still
  reclaim a cached process; no background service is started
  (ADR-0010 foreground-only discipline intact).
