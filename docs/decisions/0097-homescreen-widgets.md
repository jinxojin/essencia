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
- **Reference look (restyled same day)**: both widgets follow
  the Nothing calendar widget in the maintainer's screenshot —
  always-black cards (`#000` ExtraDark background, 28dp corners),
  no header labels, white ink in every mode. Next-task: white
  serif title top-left, mono due label bottom-left (error tint
  when overdue). Capture: white pill with black keyboard icon
  over a dark-raised pill with white mic icon. (The first cut
  was palette-following `surfaceRaised` cards with mono headers;
  superseded by the reference look at maintainer request. The
  keyboard glyph is black on its white pill in all modes.)

## Parity note

Mobile-only platform feature (desktop has no homescreen); entry
recorded in `DESIGN_SYNC.md`. Capture entry points remain the
mobile set (ADR-0017 family) — the widget is another door into
the same standalone composer, not a new capture path.

## Addendum (2026-12-14, later same day)

- **Capture widget rows became full-width pill buttons**
  (`CircleShape`): Text on top in the Secondary style
  (surfaceRaised + `dividerStrong`), Voice below in Primary
  (`highlightFill`/`highlightInk`) — the earlier icon+label rows
  measured ~24dp tall, under the 48dp-class touch target the
  system expects of buttons. Later same day the labels were
  dropped (icons only, centered) and the buttons given equal
  `layout_weight` shares of the remaining height, anchored at
  the original top position, so the widget fills its cell and
  matches the Next-task widget's height side by side.
- **Long-press app shortcuts** (`res/xml/shortcuts.xml` on
  MainActivity): Text note, Voice note, Sync now. Static
  shortcuts cannot target the `exported=false` composer, so
  they land on an exported no-display trampoline
  (`ShortcutTrampolineActivity`) that routes to the composer
  (blank image) or — for Sync — starts the foreground
  `SyncService` directly with no extra: the service resolves
  the first paired peer itself and cold-opens the workspace
  when no live handle exists (`SyncStateHolder` absent),
  closing its owned handles at session end. Sync therefore
  runs fully in the background; the app never opens. (An
  earlier same-day cut routed Sync through MainActivity
  `MODE_SYNC` + a scaffold callback; superseded before
  shipping. The `MODE_SYNC` plumbing remains harmless.)
- **No-screenshot composer presentation**: with a blank image
  the composer root is transparent and no crop area renders —
  the dock floats over whatever is behind the translucent
  window instead of a black void (field-reported).
- **Launch animation parity with Essential Key**: widget taps
  route through the same no-display trampoline as shortcuts, so
  the launcher's tap-origin launch morph lands on an empty
  window and the composer (already animation-free: null window
  animations, `NO_ANIMATION`, `overrideActivityTransition(0,0)`)
  shows only its in-content dock glide from the bottom —
  identical to service-launched Essential Key entries
  (field-reported: direct widget launches morphed from the
  widget's position and read as jank).

## Consequences

- Homescreen glance + one-tap capture without opening the app.
- Widget data is always vault-fresh; cost is one short workspace
  open per update (periodic + on task reload).
- The `exported=false` composer activity is reachable from
  widgets via app-created PendingIntents (creator identity);
  no new exported surface.
