# ADR-0097: Homescreen widgets — next task + quick capture (2×2)

Status: accepted (2026-12-14)

## Context

Essencia capture is instant everywhere (Essential Key, tile,
notification, share) except the homescreen. Two glanceable 2×2
widgets close that gap: the most upcoming task, and Text/Voice
capture shortcuts.

## Decision

- **Framework RemoteViews, no new dependency** (Glance rejected:
  dependency policy requires an ADR per dependency, and plain
  RemoteViews covers two static layouts).
- **Next-task widget** reads live from the vault: the provider
  opens the workspace via the cold-open pattern already used by
  `BackgroundSyncJobService`/`ComposerContent.withCore`
  (`DeviceIdentityStore` → `CoreHandle.open`, close after), lists
  tasks off-thread under `goAsync`, and renders the selection from
  `nextUpcomingTask`: earliest pending due at/after now, else
  earliest overdue, else first undated pending. Due labels reuse
  the live `taskDueLabel` derivation (ADR-0069) and overdue titles
  tint with the error token. Refresh: `updatePeriodMillis` 30 min
  plus an explicit `ACTION_APPWIDGET_UPDATE` broadcast whenever
  the scaffold reloads the task list. No plaintext snapshot of
  task data is ever written outside the vault.
- **Quick-capture widget** rows open the standalone composer
  (`CaptureComposerActivity`, MODE_TEXT/MODE_VOICE) with a blank
  image/title. The composer gains a no-screenshot branch
  (text-only saves via `saveNote`, voice-only via `saveVoiceNote`;
  blank send dismisses) used only by widget entries — every
  screenshot entry path is byte-identical to before (ADR-0051–
  0065 behavior/freeze untouched).
- **Palette parity**: providers resolve the same Light/Dark/
  ExtraDark palette as the composer activity (manual theme prefs
  over system night mode) and set RemoteViews colors from
  `EssenciaTokens` programmatically; background shapes mirror
  `surfaceRaised`+hairline at `radius.medium` (20dp) per palette.

## Parity note

Mobile-only platform feature (desktop has no homescreen); entry
recorded in `DESIGN_SYNC.md`. Capture entry points remain the
mobile set (ADR-0017 family) — the widget is another door into
the same standalone composer, not a new capture path.

## Consequences

- Homescreen glance + one-tap capture without opening the app.
- Widget data is always vault-fresh; cost is one short workspace
  open per update (periodic + on task reload).
- The `exported=false` composer activity is reachable from
  widgets via app-created PendingIntents (creator identity);
  no new exported surface.
