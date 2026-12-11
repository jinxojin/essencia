# ADR-0020: Inspector cleanup — no DETAIL/BODY headers, no HLC line, no AI-status chip

Status: Accepted (2026-12-11). Amends the inspector anatomy in
ADR-0013; the sheet itself, its placement, and its actions are unchanged.

## Context

`CaptureInspectorSheet` opened with a `DETAIL` section label over a
kind/date line, followed by the capture's raw HLC as a second mono line
(nothing a user can act on). The body/transcript block carried a
`BODY`/`TRANSCRIPT` header restating what the text obviously is. At the
bottom a standing chip rendered `AI <status>` at all times — most
often `AI IDLE`, which tells the user nothing: an unprocessed capture
is already evident from the absence of SUMMARY/tags, a processing one
from the card badge and the Process button's "Processing…" label, and
completed/fallback outcomes from the completion banner
(`Processed (mode, status, n task(s) created)`) shown when processing
finishes.

## Decision

Remove from the inspector:

1. The `DETAIL` section label (the kind/date meta line stays, now
   first in the sheet).
2. The HLC id line.
3. The `BODY`/`TRANSCRIPT` section label (the text stays; a voice
   capture's transcript is already identified by the VOICE cue above).
4. The standing `AI <status>` chip.

`SUMMARY` and `TAGS` labels stay — they distinguish generated content
from the user's own text. The meta kind/date line stays.

## Why Process stays — shown only when needed

Automatic processing (ADR-0010) is on by default, which makes the
inspector's **Process** button look redundant. It earns its place for
the cases automation does not cover:

- **Manual mode:** turning auto-processing off (Settings > Local AI /
  Models switch) opts back to manual per-capture processing
  (ADR-0010) — this button is then the only trigger.
- **Retry/upgrade:** a capture processed before a model pack was
  installed (or while the engine was unavailable) lands on the
  deterministic fallback. Installing/downloading a pack and pressing
  Process re-runs the pipeline with the real engine and replaces the
  AI fields through the normal dual-stamp enrich path.
- It is disabled while another capture holds the single foreground
  processing slot, and while this capture is the one processing.

Visibility rule (`inspectorNeedsProcess`): the button renders only
while this capture is processing (the busy "Processing…" label) or
has not completed yet (`idle`/`fallback`/any non-`completed` status).
A `completed` capture shows Trash alone — no decorative Process.

## Consequences

- The skill's Detail/inspector pattern (§2) updated to the new anatomy.
