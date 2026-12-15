# ADR-0099: Opt-in due-task reminders (exact-alarm chain)

Status: accepted (2026-12-15, maintainer-approved design)

## Context

Due tasks are visible in For You and on the homescreen widget,
but nothing surfaces them when the due time approaches while the
app is closed. The maintainer proposed a notification ~30 minutes
before a task's due time.

Constraints from existing principles (PRINCIPLES §7, AGENTS.md
battery/silence): no polling loops, no background service the user
did not start, no wake locks without a user-visible session. Our
device's derived "today" slot times (ADR-0069/0070) are display
labels, not deadlines — alarming on them would spam synthetic
times. Android exact alarms need the `SCHEDULE_EXACT_ALARM`
special-access grant; notification posting needs
`POST_NOTIFICATIONS` (already used elsewhere in the app).

## Decision

- **Opt-in, default off.** Settings → Capture gains a "Task
  reminders" switch. Enabling requests notification permission
  (existing flow) and deep-links to the system exact-alarm
  settings when the grant is missing; without the grant the
  scheduler stays disarmed and the row shows an "Allow exact
  alarms" button. Grandfathered by resume-refresh: returning
  from system settings re-reads state and re-arms.
- **Timed dues only.** A task qualifies when it is pending (not
  completed/deleted), its structured `due_at` parses to a time
  other than midnight (date-only dues excluded), due strictly in
  the future. Lead time is fixed at 30 minutes (v1).
- **Single alarm chain.** At most one exact alarm
  (`setExactAndAllowWhileIdle`) is outstanding, for the earliest
  qualifying due minus lead. On fire, every task due within
  (now, now+35min] not yet notified is announced (title +
  live due label), marked notified by persisted `task@due_at`
  keys (so reschedules, boots, and task reloads never
  re-notify), then the next alarm is computed. Recomputed on
  scaffold task reloads, toggle changes, `BOOT_COMPLETED`,
  `TIME_SET`, and `TIMEZONE_CHANGED`. Overdue-at-fire tasks are
  skipped, never announced as upcoming.
- **Vault-fresh like the widget** (ADR-0097): scheduling and
  firing cold-open the workspace read-only (`listTasks`, close),
  no plaintext snapshot is written. A bracket-only/no-speech or
  permission-denied post still marks notified so the chain
  cannot loop.

## Consequences

- One workspace open per alarm fire plus one per reschedule —
  the same cost class as the next-task widget refresh, on
  user-visible task changes only.
- Mobile-only platform feature; recorded in `DESIGN_SYNC.md`.
  Desktop notifications are a coordination item, not part of
  this ADR.
- Device verification rows added to
  `docs/DEVICE_VERIFICATION.md` (permission flow, T−30 fire,
  dedupe, boot re-arm, non-notification of undated/date-only).
