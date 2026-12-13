# Device verification checklist

Physical-only checks that adb/host tooling cannot exercise
(ADR-0078). Host-verifiable behaviour belongs in the automated
gates (Rust tests, JVM tests, Paparazzi); this list is the
residue that needs a finger, an ear, or a real key event.

adb-injected keyevents do **not** reach the accessibility key
filter on Nothing OS, and synthetic drags do not register on the
composer cropper — those rows are physical by necessity, not by
preference. Record results in the table at the bottom; a row is
the maintainer's eyeball/ear verdict, dated, against a build
(SHA or release tag).

## Capture gestures & composer

- [ ] **Essential Key hold → speak → release submits** (hold-to-talk,
  ADR-0065): hold Essential Key (hold action = Voice), wait for the
  composer/meter, speak, let go. Expected: recording submits on
  lift and the screenshot+audio capture lands completed.
- [ ] **Power-button hold → speak → release submits or falls back
  cleanly** (ADR-0065): long-press power (Essencia is the assistant),
  speak, let go. Expected: submits on lift if Nothing OS delivers
  POWER ACTION_UP/onHide; otherwise the recording still saves via
  the yellow send button — no stuck recording, no lost capture.
- [ ] **Hold-to-talk OFF regression**: with Settings → Capture →
  Hold to talk off, a held voice entry must NOT submit on lift.
- [ ] **Text entry never arms**: hold-to-talk on, enter composer in
  Text mode (double press), switch to voice in-sheet, release sends
  nothing (tap-send only, draft text survives the round trip).
- [ ] **Meter 3× feel** (ADR-0064): record ordinary speech. Expected:
  lively segments without pinning at all 12 on normal volume;
  silence lights ≤1. If it saturates too easily, drop
  `RECORDING_LEVEL_GAIN` toward 2.5×.
- [ ] **Composer entry feel with physical presses**: shrink-in +
  dock glide after midpoint; note any first-frame hitch
  (also capture with `scripts/device-perf.sh entry`).
- [ ] **Crop drag with a finger**: corners resize on the rounded
  border, inside moves, outside starts a new selection; send saves
  only the crop.
- [ ] **Per-gesture presets** (ADR-0037/0038): single / hold /
  double / triple each fire their assigned Text/Voice/Open/None;
  single stays gated until Essential Space handlers are freed.
- [ ] **Capture page organisation (ADR-0084)**: four blocks in
  order (Accessibility service → Essential Key presses → Other
  capture methods → Single press (Nothing phones)); the
  Intelligence toolkit button reads as an optional alternative
  and nothing else on the page requires it.
- [ ] **Intelligence-toolkit freeing path**: verify the guided
  wizard's toggle actually frees single-press without the ADB
  package-disable commands.

## Viewing & playback

- [ ] **Image viewer pinch** (two fingers, adb cannot): zoom 1–5×
  about the pinch focal point, drag pan clamps at edges,
  double-tap toggles fit ↔ 2.5×; back arrow and system Back close.
- [ ] **Voice player on a screenshot+voice combo**: plays, seeks,
  EOF pauses with cursor held, play-at-end restarts (ADR-0052).
- [ ] **Processing orbit feel** (ADR-0066): comet slow at the top,
  faster falling down the right flank, tail smooth (no scalloping);
  stops with a grey border on completion, silently (ADR-0067).

## Library, search, collections (ADR-0076, ADR-0079)

- [ ] **Deep paging**: with >50 captures, scroll Library to the end
  (pages append; footer shows while loading; pill counts match the
  workspace total, not 50).
- [ ] **Search beyond page one**: search a word that only exists in
  an older capture (body word via FTS; tag word via loaded pages)
  and open it from the results (inspector by-id fetch).
- [ ] **For You task source**: tap a task whose capture is older
  than the first Library page; the inspector opens.
- [ ] **Collections**: create a collection, add/remove captures
  from the inspector, filter Library by it; sync carries membership.
- [ ] **Inspector parity (ADR-0086)**: open a capture with extracted
  tasks/links/tags — links open in the browser, linked-task rows
  toggle (strikethrough + live due label) and delete (×) for good,
  smart rows show
  `rule · N live` with the capture's own membership bold, tag tap
  lands in Search prefilled, and Edit → Save persists title/body
  (blank title keeps the old title; Cancel discards).

## Models & presets (ADR-0081/0082/0083/0084)

- [ ] **Local AI density (ADR-0083)**: the whole Local AI page reads
  tighter — cards pad `md`, divider groups are `sm`+hairline+`sm`
  (switches, Active models, pack grid, imported files); nothing
  feels airy or clipped at largest font scale, chevrons/buttons
  keep 48dp targets.
- [ ] **Engine configuration (ADR-0084/0085)**: starts collapsed
  ("Advanced" header; "Customised" once any value changes); extra
  instructions visibly steer a processed capture (e.g. short
  titles); Context 16,384 on a very long note still completes;
  Reset to defaults restores Auto/0.1/empty and processing is
  unchanged.

- [ ] **Combined pack box (ADR-0082)**: one "Model packs" card —
  "Lite selected" greyed beside "Use Standard"; the single chevron
  expands both packs' models in two columns (Lite | Standard) as
  aligned grid rows — Download/Delete buttons line up across the
  columns, installed models show Delete only (no "Installed"
  label); "Use Standard" auto-expands and downloads sequentially
  (do not trigger the 2.1 GB live unless intended).
- [ ] **Existence re-check (ADR-0082)**: delete a pack model file
  outside the app (or via its Delete button), then run the engine
  check / collapse+expand the pack box — the cell flips to
  Download at the next check.
- [ ] **Manage imported files (ADR-0082)**: Custom models card shows
  "Manage imported files" + count collapsed; expanding lists each
  imported file (kind · size, used-by line, Delete); empty state
  shows only when expanded with zero files.

- [ ] **Create preset**: slots start empty; Change → picker lists
  only installed files for that task (vision shows the match hint);
  pick custom text + speech (+ projector), activate, and the engine
  check **auto-runs** for the new preset.
- [ ] **Migration**: with a legacy “Use for …” override set from the
  old build, upgrade → a “My models” preset is active with the same
  effective models; bench summary carried over.
- [ ] **Delete referenced custom**: delete a file used by a preset →
  confirm lists the preset/slots; slots clear; Active models shows
  “None”, and a file deleted outside the app shows “(missing)”.
- [ ] **Rename/delete preset**: duplicate name rejected inline;
  deleting the active preset falls back to the last builtin pack.

## Themes & system bars

- [ ] **Light mode with system dark**: status/navigation bar icons
  are dark on the light bar (the pre-ADR-0080 white-on-light bug);
  yellow selected tab/pill/switch readable; Primary ≡ Execute
  collision in Light is acceptable.
- [ ] **Extra Dark**: pure-black background, dock/cards delineated
  by hairlines only.
- [ ] **Composer bars**: both system bars hidden during the
  presentation (transient swipe reveals), screenshot's frozen bar
  hands over in place on cancel/send.

## Performance spot-checks (`scripts/device-perf.sh`)

- [ ] **Composer entry gfxinfo**: record before/after a physical
  Essential Key entry; note janky % and p99. Baseline at ADR-0060:
  entry-only ≈38f/15.8% janky p99 150 ms (early pre-decode hitch),
  cancel ≈81f/8.6% p99 38 ms.
- [ ] **Library scroll**: fast fling through a large library;
  images should not pop in late (region-decode + LRU, ADR-0032-era
  fix) and the grid must not jump lanes.
- [ ] **Thermal**: process a backlog of ~10 captures back-to-back;
  note slowdowns. No wake locks, no background service (AGENTS.md).

## Release builds

- [ ] **Minified release APK smoke** (ADR-0077): install the signed
  release APK over the debug install (`adb install -r` preserves
  data only with the same signature — a fresh signed release is a
  different signer than local debug builds, so expect a one-time
  uninstall/reinstall), launch, capture, process, pair/sync.
  R8 must not have stripped UniFFI/JNA/ZXing entry points.

## Results log

| Date | Build | Device | Rows passed | Notes |
| --- | --- | --- | --- | --- |
| | | | (list row ids) | |
