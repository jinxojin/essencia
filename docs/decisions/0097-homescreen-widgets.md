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
- **Reference geometry, device-matched colors (restyled same
  day, corrected twice)**: both widgets adopt the Nothing
  calendar widget's structure from the maintainer's screenshot
  — no header labels, serif title top-left with mono due label
  bottom-left (error tint when overdue), 28dp card corners.
  Color direction went always-black → active-palette →
  device-inverted (matching official Nothing widgets, which
  invert against device mode) → finally **direct matching at
  maintainer request**: dark device → dark widgets, light
  device → light widgets. The mechanism matters more than the
  mapping: recorded RemoteViews color actions never re-resolve
  on flip (widgets stuck on first render, field-reported —
  and a receiver `Configuration` can lag the flip), so all
  widget colors/backgrounds/tints now live in resources
  (`@color/widget_*` + `values-night`, `drawable-night`
  variants) for the launcher to re-resolve itself; providers
  set only text/clicks (plus the state-dependent overdue tint,
  read via `UiModeManager`). Capture buttons follow the card:
  device Dark = white Text pill (black keyboard) over dark
  Voice pill (white mic); device Light = black Text pill
  (white keyboard) over light-grey Voice pill (black mic).
  The device-Dark card is the mobile-only `widgetSurface`
  token (`#1B1B1B` + `dividerStrong` hairline, mirrored in
  `drawable-night/bg_widget_card.xml`) — maintainer-selected
  to match neighboring widgets' dark grey (pitch black and
  `#242424` both read wrong on device).
  Shortcut icons: Light = transparent black glyphs (approved
  as-is, byte-identical throughout). Dark (`drawable-night-*`)
  = **adaptive icons** (`drawable-night-v26/*.xml`): a
  `widgetSurface` `#1B1B1B` background layer that fills the
  launcher's circle mask edge-to-edge, with a white glyph
  foreground (`ic_shortcut_*_fg.png`, generated at 36% of
  the canvas: this launcher renders adaptive foregrounds
  larger than their canvas fraction, so the first cut at
  62% read oversized on device — 36% lands at Light-mode
  glyph proportions, field-measured 2026-12-15). Two failed
  predecessors, both
  field-verified: transparent white night glyphs vanished
  on the launcher's white circle (empty white circles), and
  opaque `#1B1B1B` PNG tiles were shrunk by the launcher
  into a small dark square floating inside the white circle
  (screenshot, 2026-12-15) — maintainer direction "extend
  the square background" is only satisfiable by the adaptive
  background layer, which is masked full-bleed like app
  icons. Title text at 17sp.
- **Shortcut icons** are generated from the in-app vectors by
  `scripts/generate-shortcut-icons.py` (Light PNGs + night
  `_fg` PNGs; the adaptive XMLs are hand-written resources).
- **Launch-task hygiene (regression fix, 2026-12-15)**: the
  trampoline carries its own `taskAffinity`
  (`${applicationId}.trampoline`). With the default affinity
  its `NEW_TASK` launch found MainActivity's live task,
  brought the full app forward under the composer, and
  revealed it again on composer finish (quick-capture taps
  "opened the app again"). Symmetrically, the next-task
  widget now launches with `CLEAR_TASK`: a plain `NEW_TASK`
  to an existing task is a task-to-front transition with no
  launch bounds, so the widget-bounds morph (start and
  return) vanished whenever the app task was alive. A fresh
  launch restores it; the widget entry always lands home.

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
- **Launch animation parity with Essential Key (capture only)**:
  capture widget taps route through the same no-display
  trampoline as shortcuts, so the launcher's tap-origin launch
  morph lands on an empty window and the composer (already
  animation-free: null window animations, `NO_ANIMATION`,
  `overrideActivityTransition(0,0)`) shows only its in-content
  dock glide from the bottom — identical to service-launched
  Essential Key entries (field-reported: direct widget launches
  morphed from the widget's position and read as jank). The
  **next-task widget keeps the tap-origin morph** (direct
  MainActivity launch — `CLEAR_TASK` fresh start per the
  launch-task hygiene note above, start and return from the
  widget's own bounds, like the reference calendar widget) —
  maintainer request to revert the animation source for that
  widget only.

## Consequences

- Homescreen glance + one-tap capture without opening the app.
- Widget data is always vault-fresh; cost is one short workspace
  open per update (periodic + on task reload).
- The `exported=false` composer activity is reachable from
  widgets via app-created PendingIntents (creator identity);
  no new exported surface.
