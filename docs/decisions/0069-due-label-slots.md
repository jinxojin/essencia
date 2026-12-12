# ADR-0069: Dynamic due labels + predefined today slots

Status: Accepted (2026-12-12). Amends the mobile port of desktop
`datetime.rs` (deliberate divergence, recorded here per AGENTS.md;
the desktop repo is read-only for this lead, so the desktop copy is
unchanged and flagged for coordination).

## Context

Two maintainer reports against For You → Today's tasks:

1. Tasks extracted yesterday that are due today still displayed
   "Tomorrow …" — the label never updates. Root cause: `due_label`
   is a stored string snapshot computed at extraction time
   (`format_relative_label(due, extraction_now)`), and the UI
   rendered it verbatim forever. The structured `due_at` was
   already the authority for *which* tasks are today's; the label
   just wasn't derived from it.
2. An untimed "today" capture made after 09:00 was set due today
   09:00 — already in the past, instantly overdue. Root cause:
   bare day words defaulted to a fixed `DEFAULT_HOUR = 9`.

## Decision

### Dynamic labels (display-side only)

- The For You task row derives its label live from `due_at` at the
  current time, mirroring core `format_relative_label`
  (`taskDueLabel` in `home/ForYouData.kt`): Today/Tomorrow/
  Yesterday HH:mm, weekday within 2–6 days, else `YYYY-MM-DD HH:mm`.
  Freeform dues with no structured timestamp keep their stored
  label verbatim.
- Overdue rendering and the hero overdue count are likewise
  evaluated at `now` (`taskIsOverdue`): stored `overdue` status OR
  structured `due_at` in the past.
- `ForYouScreen` holds a live `now` refreshed by a 30s tick while
  the tab is composed (foreground only; dies with composition —
  no background polling). Today's list, labels, and overdue state
  all roll over without an app restart.
- Nothing is written back: the stored/synced `due_label` record is
  untouched. This is a display derivation, so desktop-created and
  phone-created tasks both render correctly on either side's
  schedule.

### Predefined slots for untimed "today" dues

In `essencia-inference`'s `parse_due_input` (the single resolver
both the model-candidate path and the deterministic fallback use):

- Untimed today — bare "today" or today's bare ISO date — takes
  the **first predefined slot strictly after now**: 09:00, 12:00,
  17:00, 20:00, 23:00. After 23:00 it rolls to tomorrow 09:00.
- Multiple untimed today tasks from one capture share the same
  next slot (each hint resolves independently against the same
  `now`; no per-task advancing).
- Explicit times are always respected as stated, even when past
  ("Today 09:00" at 11:00 stays 09:00 and is overdue, as before).
- Other bare days ("tomorrow", weekdays) keep the 09:00 default —
  always in the future. Bare times keep the existing roll-forward
  behavior. Future bare ISO dates keep midnight.

## Consequences

- An untimed today task is never created already-overdue; it joins
  today's list (or tomorrow's, after 23:00) at a sane hour.
- Mobile's `datetime.rs` is no longer a verbatim desktop port in
  this one rule; the header comment records the divergence. The
  synced wire shape (`due_at` floating-local) is unchanged, so
  tasks created under this rule are fully compatible with desktop.
  Aligning the desktop copy is a coordination item for the desktop
  lead.
- Existing tasks already stored with past 09:00 dues are not
  rewritten; they render dynamically (and red) as overdue, which
  is truthful. Reprocessing a capture re-extracts under the new
  rule.
