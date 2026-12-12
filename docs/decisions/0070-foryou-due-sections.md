# ADR-0070: For You shows overdue / today / upcoming; events discarded

Status: Accepted (2026-12-12). Amends ADR-0017's For You composition
(hero + EVENTS + TODAY'S TASKS). Follows ADR-0069 (dynamic due
labels), whose `due_at`-derived display this partitioning builds on.

## Context

Maintainer (2026-12-12): For You should surface **upcoming** tasks
(due tomorrow and later) and **overdue** tasks (due yesterday and
earlier) alongside today's; the EVENTS row should be discarded
(the phone workspace carries no events, and the row was permanent
empty-state chrome); and the hero read awkwardly — a "PENDING
TASKS" label directly above "N pending tasks".

## Decision

- **Sections, chronological:** pending-tasks hero → **OVERDUE
  TASKS** (structured `due_at` local date before today) →
  **TODAY'S TASKS** (existing definition, unchanged) →
  **UPCOMING TASKS** (due date after today). Within each section,
  earliest due timestamp first. Partitions are by due *date*:
  a task due earlier today stays in Today's (rendered red there
  once its time passes, per ADR-0069). Undated/freeform pending
  tasks appear in no section — the hero count still includes them.
- **Conditional rendering:** OVERDUE and UPCOMING sections render
  only when they have tasks (no empty chrome on a minimal home
  screen). TODAY'S TASKS always renders, keeping its
  "Nothing due today" empty state as the home anchor.
- **Events discarded:** the EVENTS section, its `LazyRow` cards,
  and the scaffold's events state/`listSpaceEvents` reload are
  removed. Space events remain in the core/schema (sync and
  desktop are unaffected); For You simply no longer surfaces them.
  A future events surface can re-add its own read path.
- **Hero de-duplicated:** the "PENDING TASKS" section label above
  the count is removed. The hero is now just the large count +
  "pending task(s)" + the overdue/nothing line — one statement,
  not two.

## Consequences

- For You's sections are now exactly: hero, overdue (conditional),
  today, upcoming (conditional) — nothing else. No in-app capture
  change (ADR-0017's core stance stands).
- The overdue hero count and the OVERDUE TASKS section agree by
  construction: both are the date partition (`due_at` date before
  today). ADR-0069's finer time-based evaluation still governs
  row redness — a task due earlier today renders red inside
  TODAY'S TASKS without joining the overdue count/section.
- `ForYouScreen` drops its `events` parameter; the scaffold no
  longer loads space events on captures refresh.
