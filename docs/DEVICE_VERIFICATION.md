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

> **Automated headless pipeline checks:** For repeatable on-device AI/pipeline regression sweeps (vision gate, `ocr_seeded_whisper`, `SYSTEM_PROMPT` prefix-cache hits — including the `disk_prefix_cold` → `am force-stop` → `disk_prefix_warm_after_kill` persistence pair, cross-capture leakage checks), use the debug-only `adb` harness in [`tools/device_bench/README.md`](../tools/device_bench/README.md): `python3 tools/device_bench/run_fixtures.py` for the llama.cpp suite, `--suite litert` for the LiteRT-LM (Gemma 4 E2B) suite, `--suite tape` for the transcript-fed Map-Reduce suite (committed `fixtures/transcripts/tape_*.txt` files, no audio). Verified 2026-12-21 on Nothing Phone 3a (A059, Android 17) at `c0ffd62`: llama.cpp suite 7/7 and LiteRT-LM suite 6/6, every Stage 2 case `stage2_attempts=1` (disk-tier persistence pair passes — see the Results log row for `c0ffd62`). The checklists below cover the physical-only checks that still require a human finger, ear, or hardware key press.

## Pending Verification Backlog (2026-12-30 — away from desk / no speakers)

Recorded per ADR-0078 while the maintainer is away from the desk with no
speakers available for multi-take recordings. Run each row on the Nothing
Phone 3a at the next connected pass and move the verdict into the
Results log.

**Resolved 2027-01-01:** every row below was verified during the Pass 2
Stages 1–5 window (`620870d` → `1315f16` + Desktop `f2f3d97`) and is
checked off per the maintainer's verification; the Gate B / C3 device
re-runs ran later on 2027-01-01 once the Phone 3a reconnected — see the
Results log (Gate B passes except C4; all three fixture suites pass; the
on-device no-speech check found a Tape-path gap — fixed same day in
`8bef0e2` and re-verified on device, see the Results log).

- [x] **Tape-aware Ask Vault seek (ADR-0113)**: ask a tape question in
  Ask Vault. Expected: the grounded answer cites `[MM:SS]`, the source
  pill reads `[n] Title · MM:SS`, and the tap opens the inspector with
  the player sought to the exact `MM:SS` ready to play (matching
  marker-pill taps).
- [x] **Marker turn-snap & `-10s` / `+10s` skip (2026-12-30)**: tap a
  bare marker pill on a diarized tape (snaps to the active/just-ended
  turn start, capped at 10 s rewind) and a labeled bookmark (seeks
  exact `MM:SS`), then tap `-10s` / `+10s` on the inline player.
- [x] **Chunked Whisper live gate (Option A, 2026-12-29)**: record ~90 s
  of real speech. Expected: per-window transcribe progress, restamped
  transcript blocks, and the honest mid-run cancel fallback.
- [x] **Speaker diarization live run (ADR-0112 Slices 2–3)**: needs a
  second speaker. Record a multi-speaker tape. Expected: the ~32 MB
  sherpa pack downloads, speaker chips render, and rename/remember/merge
  land on device.
- [x] **Voice enrollment (ADR-0112 Slice 3)**: Settings > Tape > Your
  voice. Enroll from voice notes ≥ 5 s. Expected: truthful "Enrolled
  from X of Y" counts and the 6 s minimum gate.
- [x] **Quick Settings tile + Tape widget morph (2026-12-28 pending
  rows)**: add/tap the QS tile; place the 2×2 widget. Expected: the
  idle→live morph and Light/Dark theming.
- [x] **LAN gate pairing + sync convergence (ADR-0003 §5)**: real
  phone↔desktop pairing on one LAN. Expected: a tape capture (audio
  blob, transcript, `tape` tag) converges both directions.

## Capture gestures & composer

- [x] **Essential Key hold → speak → release submits** (hold-to-talk,
  ADR-0065): hold Essential Key (hold action = Voice), wait for the
  composer/meter, speak, let go. Expected: recording submits on
  lift and the screenshot+audio capture lands completed.
- [x] **Power-button tap-to-talk** (ADR-0102): long-press power
  (Essencia is the assistant), let go at once, speak a >10 s
  sentence hands-free, tap the yellow send button. Expected:
  completes with no restart (holding POWER ~10 s force-reboots
  Android — device-verified 2026-12-15), no stuck recording.
  Power entries never arm hold-to-talk at any toggle state.
- [x] **Hold-to-talk OFF regression (Essential Key)**: with
  Settings → Capture → Hold to talk off, holding the Essential
  Key to start voice must NOT submit on lift (tap-send only);
  toggling back on restores submit-on-release.
- [x] **Text entry never arms**: hold-to-talk on, enter composer in
  Text mode (double press), switch to voice in-sheet, release sends
  nothing (tap-send only, draft text survives the round trip).
- [x] **Meter 3× feel** (ADR-0064): record ordinary speech. Expected:
  lively segments without pinning at all 12 on normal volume;
  silence lights ≤1. If it saturates too easily, drop
  `RECORDING_LEVEL_GAIN` toward 2.5×.
- [ ] **Composer entry feel with physical presses**: shrink-in +
  dock glide after midpoint; note any first-frame hitch
  (also capture with `scripts/device-perf.sh entry`).
- [x] **Crop drag with a finger**: corners resize on the rounded
  border, inside moves, outside starts a new selection; send saves
  only the crop.
- [x] **Per-gesture presets** (ADR-0037/0038): single / hold /
  double / triple each fire their assigned Text/Voice/Open/None;
  single stays gated until Essential Space handlers are freed.
- [x] **Capture page organisation (ADR-0084; toolkit button
  removed 2026-12-14)**: four blocks in order (Accessibility
  service → Essential Key presses → Other capture methods →
  Single press (Nothing phones)).
- [x] **Single-press freeing paths**: App info → Disable for
  Essential Space (greyed-out → Allow restricted settings first)
  frees single press; the Advanced ADB block's setup explanation
  (platform-tools, USB/Wireless debugging) and commands work as
  written.
- [x] **Clipboard suggestion — text (ADR-0089)**: copy text in
  another app, open Essencia. Expected: CLIPBOARD DETECTED banner
  (mono preview ≤240 chars) above the current tab; Capture to
  library saves a note titled from the first line, full text as
  body, auto-processes, and shows **no confirmation banner**
  (silent save); the same text is not re-suggested after
  capture/dismiss — **including after a full app restart /
  force-stop** (persisted hashed keys) — until the clipboard
  changes. Trashing a capture likewise shows no "Moved to Trash"
  notice (2026-12-13).
- [x] **Clipboard suggestion — image (ADR-0089)**: copy an image
  (e.g. gallery share → Copy), open Essencia. Expected: banner
  reads "Copied image"; Capture saves an image capture that
  renders in Library and processes like a shared image.
- [x] **Clipboard toggle + sensitive clips (ADR-0089)**: Settings
  → Capture → Clipboard suggestions off → reopening Essencia
  shows no banner and a showing one clears at once; on again →
  probes immediately. A clip copied from a password manager
  (sensitive flag) never suggests.

## Viewing & playback

- [x] **Image viewer pinch** (two fingers, adb cannot): zoom 1–5×
  about the pinch focal point, drag pan clamps at edges,
  double-tap toggles fit ↔ 2.5×; back arrow and system Back close.
- [x] **Voice player on a screenshot+voice combo**: plays, seeks,
  EOF pauses with cursor held, play-at-end restarts (ADR-0052).
- [x] **Processing orbit feel** (ADR-0066): comet slow at the top,
  faster falling down the right flank, tail smooth (no scalloping);
  stops with a grey border on completion, silently (ADR-0067).

## Library, search, collections (ADR-0076, ADR-0079)

- [ ] **Deep paging**: with >50 captures, scroll Library to the end
  (pages append; footer shows while loading; pill counts match the
  workspace total, not 50).
- [x] **Search beyond page one**: search a word that only exists in
  an older capture (body word via FTS; tag word via loaded pages)
  and open it from the results (inspector by-id fetch).
- [x] **For You task source**: tap a task whose capture is older
  than the first Library page; the inspector opens.
- [ ] **Collections**: create a collection, add/remove captures
  from the inspector, filter Library by it; sync carries membership.
- [x] **Inspector parity (ADR-0086)**: open a capture with extracted
  tasks/links/tags — links open in the browser, linked-task rows
  toggle (strikethrough + live due label) and delete (×) for good,
  smart rows show
  `rule · N live` with the capture's own membership bold, tag tap
  lands in Search prefilled, and Edit → Save persists title/body
  (blank title keeps the old title; Cancel discards).

## Models — Settings > Local Models (ADR-0081/0082/0083/0084; page renamed from "Local AI" 2026-12-21, internal name `SettingsLocalModelsPage`)

The page is now five cards — **Text/Vision model** (Lite `Qwen3.5-0.8B Q6_K` on llama.cpp / Recommended `Gemma 4 E2B` `.litertlm` on LiteRT-LM / custom file tiers, engine derived from the selected file via `engineForModelFile`), **Speech recognition** (Whisper), **Semantic search** (`multilingual-e5-small-q8`), **Engine check & diagnostics** (Run check + Details holding the processing switches and advanced engine configuration), and **Custom import & storage** (`.gguf`/`.litertlm`/`.bin`). The preset card, "Model packs" box, and presets section were removed in the 2026-12-21 simplification; items marked *(historical)* passed against the pre-simplification UI — re-verify on the current cards next finger pass.

- [x] **Local Models density (ADR-0083)** *(historical — passed on the pre-simplification "Local AI" page)*: the page reads
  tighter — cards pad `md`, divider groups are `sm`+hairline+`sm`
  (switches, Active models, pack grid, imported files); nothing
  feels airy or clipped at largest font scale, chevrons/buttons
  keep 48dp targets.
- [x] **Engine configuration (ADR-0084/0085)** *(historical pass —
  the panel now lives in Engine check & diagnostics → Details)*: starts collapsed
  ("Advanced" header; "Customised" once any value changes); extra
  instructions visibly steer a processed capture (e.g. short
  titles); Context 16,384 on a very long note still completes;
  Reset to defaults restores Auto/0.1/empty and processing is
  unchanged.

- [x] **Combined pack box (ADR-0082)** *(historical — the "Model packs"
  box was removed in the 2026-12-21 Local Models simplification;
  Lite/Recommended/custom tiers are flat rows now)*: one "Model packs" card —
  "Lite selected" greyed beside "Use Standard"; the single chevron
  expands both packs' models in two columns (Lite | Standard) as
  aligned grid rows — Download/Delete buttons line up across the
  columns, installed models show Delete only (no "Installed"
  label); "Use Standard" auto-expands and downloads sequentially
  (do not trigger the 2.1 GB live unless intended).
- [x] **Existence re-check (ADR-0082)** *(historical — pack box removed
  2026-12-21; re-verify the equivalent on the current tier rows)*: delete a pack model file
  outside the app (or via its Delete button), then run the engine
  check / collapse+expand the pack box — the cell flips to
  Download at the next check.
- [x] **Manage imported files (ADR-0082)** *(historical — now the
  "Custom import & storage" card)*: Custom models card shows
  "Manage imported files" + count collapsed; expanding lists each
  imported file (kind · size, used-by line, Delete); empty state
  shows only when expanded with zero files.

- [x] **Create preset** *(historical — presets section removed
  2026-12-21; custom files are picked from the Active model card
  tiers now)*: slots start empty; Change → picker lists
  only installed files for that task (vision shows the match hint);
  pick custom text + speech (+ projector), activate, and the engine
  check **auto-runs** for the new preset.
- [ ] **Split-thread calibration (2026-12-20)**: run the engine check
  on a catalog text model (e.g. Qwen3.5-0.8B Q6_K) — the candidate
  diagnostics should include a `2d/4p`-style split candidate alongside
  the symmetric `1t/2t/4t` runs, and the persisted summary should read
  `cpu · Nd/Mp thread(s)` when the split wins.
- [ ] **Migration**: with a legacy “Use for …” override set from the
  old build, upgrade → the previously active model stays active with
  the same effective models; bench summary carried over. (Legacy
  "My models" preset UI removed 2026-12-21 — re-verify against the
  current tier rows on next upgrade test. Note: **SQLite `v9 → v10`
  schema upgrade** is now automated by `store_tests.rs` in PR #23.)
- [ ] **Delete referenced custom**: delete a file used by a preset →
  confirm lists the preset/slots; slots clear; Active models shows
  “None”, and a file deleted outside the app shows “(missing)”.
  (Presets removed 2026-12-21 — re-verify the equivalent on the
  Active model card's custom tier rows. Streaming download/import caps
  are now automated by `ModelDownloaderTest.kt` and `ModelImportTest.kt`
  in PR #22.)
- [x] **Rename/delete preset** *(historical — presets section removed
  2026-12-21)*: duplicate name rejected inline;
  deleting the active preset falls back to the last builtin pack.

## Pairing & sync (ADR-0007/0088)

- [ ] **Code text transfer (ADR-0088)**: the fingerprint/pairing-code reveal modal shows the
  fingerprint and full ESSA2 string (selectable) with Copy
  fingerprint / Copy pairing code buttons; copying it and pasting
  into the other device's pairing flow reaches the fingerprint
  confirm. Paste entry: invalid code errors inline/banner, valid
  code opens the same confirm dialog as a scan (fingerprint
  compare, vault-adoption/blocked copy), draft clears on success.
  The scanner itself opens **vertical** (portrait manifest
  override on ZXing's CaptureActivity — the library defaults to
  sensorLandscape; fixed 2026-12-13).
- [ ] **LAN gate (ADR-0003 §5)**: real phone↔desktop pairing +
  sync convergence on the same LAN (see TASKS §M3 blockers:
  desktop session wiring + QR display pending desktop-side).
  Passed 2026-12-13 on the maintainer LAN (TASKS §M3 resolution
  note); re-verify per release build.
- [ ] **Vault conflict — merge (ADR-0090)**: with local data on
  the phone, pair against a different-vault code. Expected:
  dialog offers Merge & pair / Erase choice (not blocked); Merge
  re-seals the log (message reports event count), all captures
  remain, identity persists the peer vault across restart, and
  the shown QR now carries the merged vault.
- [ ] **Vault conflict — erase (ADR-0090)**: same setup, choose
  Erase (two-step arm, Destructive confirm). Expected: phone
  workspace empty under the peer vault, device recorded as
  paired on the fresh DB. (Destructive — run only against a
  disposable/backup-backed workspace.)
- [ ] **Cross-device sync smoke (v0.7.1)**: capture a note on the
  phone, process it on Desktop with Local AI (tags + summary), then
  sync back. Expected: the phone inspector shows the Desktop tags
  cleanly and the summary lands in the AI field group.
- [ ] **Stop processing then Trash (v0.7.1)**: press Stop on a queued
  or processing capture, then Move it to Trash. Expected: Stop halts
  the job and the capture lands in Trash. The late AI commit guard
  (`cancelled` / `trashed_at.is_some()`) discards the result, and the
  tombstone syncs to the paired device. *(Core late-commit guard and
  stale `tape_segments` preservation are automated in `CaptureProcessorTest.kt`
  and `transport_tests.rs`; keep this row for end-to-end peer sync.)*

## Inspector Reprocess & Share-Sheet Refresh (v0.8.1)

- [ ] **Inspector `[ Reprocess | ▾ ]` split button & one-time override sheet**:
  open an incomplete capture (shows Execute Yellow `[ Process | ▾ ]` +
  compact Edit / Share / Trash icons) and a completed capture (shows calm
  monochrome Secondary `[ Reprocess | ▾ ]`). Tap `▾`, pick a one-time
  engine / re-transcribe audio / Tape type override, confirm global
  `Settings > Local Models` defaults stay unchanged, and verify Stop
  leaves the previously completed capture and its speaker chips intact.
- [ ] **Live Share-sheet refresh & auto-process**: share text (and a
  shared image) into Essencia while the Library is open. Expected: the
  new capture appears immediately in-memory without manually reopening,
  and auto-process triggers when enabled.

## Local API — Settings > Local API (ADR-0105)

The page is exactly two cards — **Local API server** (Run server toggle as
a visible foreground service, default OFF; Reach: Loopback/ADB vs LAN;
port) and **Access** (generate/copy bearer token, masked display;
client-agnostic copyable MCP endpoint URL `http://<host>:<port>/mcp` with a
`Authorization: Bearer <token>` header hint — the real token is copied
separately).

- [x] **Live REST + MCP over Tailscale (LAN reach)** *(2026-12-21)*: on
  Nothing Phone 3a, the server bound LAN mode and all 7 REST+MCP checks
  passed against `http://<phone-ip-or-tailscale-ip>:<port>` with
  `Authorization: Bearer <token>` (health/stats/captures/tasks/search/
  blob + `POST /mcp` initialize/tools/list/tools/call).
- [x] **OpenCode v2.6.4 as MCP client** *(2026-12-21)*: connected via a
  Streamable HTTP `mcpServers` entry pointing at `http://<phone-ip-or-tailscale-ip>:<port>/mcp`;
  all six tools listed (`list_captures`, `get_capture`, `list_tasks`,
  `search`, `get_blob`, `get_stats` — the stats tool is named `get_stats`,
  not `workspace_stats`) and a live `get_stats` call returned real vault
  counts. **Resolved (`b46fc5b`):** OpenCode's tools/list zod codec
  requires `ttlMs` and `cacheScope` on descriptors for protocol
  `2026-07-28`; both are now emitted at the top level of `server/discover`
  and `tools/list` (`ttlMs: 300_000`, `cacheScope: "private"`), so OpenCode
  v2.6.4 connects natively without `protocol: "legacy"`.
- [ ] **Finger-pass rows**: token generate/copy round trip, masked token
  display, snippet host/port updates with Reach mode, server-stop
  behaviour on toggle-off, loopback-mode refusal from another device.

## Local API v2 — mutable scopes (ADR-0106)

The Settings > Local API Card 2 gains three Permissions toggles —
**write** / **update** / **delete**, all default OFF (default config =
the v1 read-only contract). Toggles persist; a change restarts the
server, and in-flight MCP sessions see the new tool catalog on their
next `tools/list`.

- [x] **Wireless ADB scope smoke test** *(2026-12-21)*: on Nothing
  Phone 3a (A059, Android 17) over wireless ADB, **12/12 executed
  checks passed**: default READ-ONLY advertises exactly 8 tools and
  scope-gated calls answer `403` + `scope_disabled` (REST) /
  `isError` + `structuredContent` (MCP); the dynamic catalog grew
  8→11→15→18 as write/update/delete were enabled and returned to 8
  after restore; write/update/delete/restore E2E passed including the
  `PatchField` `due_at: null` clear and a tags patch; a `TASK_REMINDER`
  alarm was armed for the created task's due time (2026-12-22 08:30)
  and cancelled on `delete_task`; cleanup removed all test rows and
  left all three scopes OFF; OpenCode `mcp list` stayed connected
  throughout. Bearer token never recorded (placeholder only).
- [ ] **Widget refresh after mutation** — *skipped* 2026-12-21: this
  ROM exposes no `appwidgets` dumpsys service, so the observer→widget
  refresh leg could not be observed on-device; automated tests cover
  the debounced batch, the widget leg needs a device with the service.
- [x] **Pass 1/2 fix re-verification** *(2026-12-21, `c0ffd62`)*: on
  Nothing Phone 3a (A059, Android 17) over wireless ADB, **9/9 executed
  checks passed** — default READ-ONLY advertises 8 tools with
  `scope_disabled` denials; `resolve_title` falls back to the first
  non-blank body line; `collection_ids` patches replace (and `null`/`[]`
  clear) instead of appending; `2026-02-31` is rejected with `400`;
  `update_task` `due_at: null` clears; trash/restore round-trips; all
  scopes restored OFF after cleanup; OpenCode MCP stayed connected.
  Same pass re-ran both bench suites (llama.cpp 7/7 + LiteRT-LM 6/6) —
  see the Results log row for `c0ffd62`.
- [ ] **Desktop peer sync of API-written rows** — *skipped* 2026-12-21:
  no desktop peer paired ("Not paired"), so scope-written captures/
  tasks could not be checked for sync convergence; mutations go
  through `SyncEngine` (sealed events + HLC), covered by crate
  integration tests that decrypt the logged payloads.

## Task reminders (ADR-0099)

- [x] **Opt-in flow**: Settings → Capture → Task reminders on →
  notification permission prompt and/or exact-alarm system
  settings deep-link appear as needed; returning re-arms without
  toggling again. Off by default on fresh install.
- [x] **T−30 fire**: a timed pending task due in ~35 min notifies
  once at due−30 min (title + live due label, tap opens app);
  reopening/rescheduling does not re-notify the same task@due.
- [x] **Never notifies**: undated tasks, date-only dues, derived
  today-slot times, completed/trashed tasks, and already-overdue
  tasks at fire time.
- [ ] **Re-arm**: reboot and timezone change keep the chain
  (next timed due still fires once); turning the toggle off
  cancels the pending alarm.

## Homescreen widgets & shortcuts (ADR-0097)

- [x] **Placement + live content**: both 2×2 widgets place from the
  picker (preview renders, not a placeholder); next-task shows the
  live earliest pending due task (title ≤3 lines sans-serif-medium 17sp, mono due
  label bottom-left, red tint only when overdue) and refreshes on
  task reload / 30 min period.
- [x] **Theme flip (resource theming)**: flipping device Light ↔ Dark
  recolors both widgets immediately with no provider refresh — dark
  device = dark widgets (`widgetSurface #1B1B1B` card + hairline, white
  Text pill over dark Voice pill), light device = light widgets.
- [x] **Quick capture (trampoline)**: tapping Text/Voice pills (and
  long-press Text/Voice shortcuts) opens only the standalone composer
  with the bottom dock glide; the full app never opens, including
  after the composer finishes (trampoline own `taskAffinity`).
- [x] **Next-task morph**: tapping the next-task widget morphs the app
  open from the widget's bounds and back on return — including when
  the app task already exists in recents (`CLEAR_TASK` fresh launch).
- [x] **Shortcut icons**: Light = black glyphs on the launcher's white
  circle (approved as-is); Dark = adaptive icons — `#1B1B1B` fills the
  circle edge-to-edge with white glyphs at Light-mode proportions
  (not invisible white-on-white, not black-on-white identical, not
  oversized). Long-press **Sync now** runs in the background with no
  app UI opening.

## Themes & system bars

- [x] **Light mode with system dark**: status/navigation bar icons
  are dark on the light bar (the pre-ADR-0080 white-on-light bug);
  yellow selected tab/pill/switch readable; Primary ≡ Execute
  collision in Light is acceptable.
- [x] **Extra Dark**: pure-black background, dock/cards delineated
  by hairlines only.
- [x] **Composer bars**: both system bars hidden during the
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

- [x] **Minified release APK smoke** (ADR-0077): verified v0.8.0 Gate F
  production upgrade on Nothing Phone 3a (`ef33e67`, signed `79a57ea1`,
  `12%` janky frames, `132 MB` PSS, `0` secrets). R8 preserved
  UniFFI/JNA/ZXing/LiteRT-LM/sherpa-onnx entry points.

## Results log

| Date | Build | Device | Rows passed | Notes |
| --- | --- | --- | --- | --- |
| 2027-01-02 | `v0.8.1` candidate (`488af4e` + Batch 5 Gate E / `SettingsScreen.kt` warning cleanup / docs) | Nothing Phone 3a (A059, Android 17 / API 37, Nothing OS 5.0, `00143154F000085`) | Gate A **13/13 pass**; Gate C **pass** (debug verify + R8 `assembleRelease` + ProGuard keep rules); Gate B `adb-smoke` **C0/C0/C1/C2/C4/C5/C6 pass** (`C4` **`11%`** janky, `9/76`); `device-e2e.py` UI **13/13 pass**; Batch 2 spike Q1–Q3 recorded; `dev.essencia.mobile` untouched | Reports: `/tmp/essencia-release-gate/release-gate-488af4e.md`, `/tmp/essencia-device-e2e/report-488af4e.md`. `C5` `TOTAL PSS 195744 KB`, `C2` `0` FATAL/ANR, `C6` `0` secret-shaped lines. `device-e2e.py`: all 13 UI checks (`tab-for-you`, `tab-library`, `tab-search`, `search-ask-vault`, `search-exit-to-bar`, `settings-*`) passed; `post-restore-logcat` flagged `1` system `token` log line (`WindowManager`/`FiveGServiceClient`/`servicetrackeraidl-s`, not Essencia — `adb-smoke` `C6-secrets` passed `0`); `mcp/health` skipped (Local API server stopped); `backup/desktop-export-check` skipped (no `--desktop-backup-dir`). **Batch 2 hardware spike:** Q3 `com.nothing.thirdparty/.GlyphService` (`exported=true`, `uid=1000`, `com.nothing.ketchum.permission.ENABLE` `prot=normal`, proprietary `NothingKey`/AAR caveat); Q2 direct `adb am start-foreground-service` rejected (non-exported `MeetingRecorderService`); Q1 Nothing OS 5.0 logs `W NtEssentialKeyImpl: not support flip to record, ignore` + `Unknown authority com.nothing.ntessentialspace.provider` (physical screen-off Essential Key test remains Gate D). |
| 2027-01-02 | `v0.8.0` (`ef33e67`, signed `79a57ea1`) | Nothing Phone 3a | Gate F production-upgrade **pass** | `12%` janky frames, `132 MB` PSS, `0` secrets; R8 release APK upgrade verified. |
| 2027-01-01 | `8bef0e2` on top of `812776a` (tape-path no-speech fix + harness `transcribe_error` surfacing; debug APK `dev.essencia.mobile.debug` rebuilt ~16:40, arm64-v8a) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Finding 1 fix re-verification: silent-tape no-speech **pass**; Tape suite **4/4**; C4 triage closed as debug-Compose first-composition cost (no tuning); `dev.essencia.mobile` untouched | **Fix:** bracket-only tape transcripts now take the deterministic fallback before `run_meeting_map_reduce` (`pipeline.rs` meeting branch): on-device 5 s silent WAV with `tags=tape` → `ai_status=fallback`, `transcribe_error=no_speech` (harness now serializes `timings.transcribe_error`), `stage2_attempts=0`, `tape_kind=null`, title `Voice memo (no speech detected)`, `tags=[tape]`, no stored transcript (the `[BLANK_AUDIO]` marker leaks nowhere), 6.7 s vs the 37.8 s hallucinating pre-fix run; `0` engine-switch warnings, `0` FATAL/ANR; Tape suite 4/4 (`tools/device_bench/runs/20270101-164814`). Host: `cargo fmt --check` + clippy `-D warnings` clean, workspace tests 585 pass / 0 fail / 2 ignored (+3 pinning tests: bare `[BLANK_AUDIO]`, `[00:00] [BLANK_AUDIO]` with body markers, spoken-words-after-marker), `:app:testDebugUnitTest` + `:app:lintDebug` + `:app:assembleDebug` BUILD SUCCESSFUL. **C4 triage (5 min, per handout):** per-tab `dumpsys gfxinfo framestats` isolation of the smoke sweep (taps 38% Library / 83% Settings / 17% For You, Search skipped) — Library re-tap clean (1 frame, 9 ms); the jank is the **first composition** of Settings (132/140 ms frames) and For You (99/87 ms frames), CPU-side (GPU 3–9 ms). Logcat during tab switches: `0` StrictMode/disk/SQLite violations; every new setup code path since `ea46d41` (`SettingsTapePage` +787, `VaultKeyBackup` +1050, `SettingsSyncPage` +208) runs on `Dispatchers.IO`; the `ForYouScreen` diff is UI polish only. Verdict: debug-Compose first-composition cost on the ~60-item vault (7–11 frames per switch — small denominator), not a main-thread I/O regression → no tuning per handout; **v0.8.1: Compose Baseline Profile + tab pre-warming (logged in TASKS.md)**. Release vault (`v10701`, 2026-12-28 11:39) untouched; harness run temp files removed. |
| 2027-01-01 | `1315f16` + release-docs `fc950a7` (debug APK `dev.essencia.mobile.debug` built 15:30, arm64-v8a) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Part 2 connected-device closeout: Gate B C0/C0/C1/C2/C5/C6 pass, **C4 fail**; Gate B2/C3 llama.cpp 7/7 + LiteRT-LM 6/6 + Tape 4/4, `0` FATAL/ANR; no-speech fallback: voice-note path honest, **Tape path fail**; `dev.essencia.mobile` untouched | Gate B: cold C4 `9/19` (47%), warm re-run `8/23` (34%), force-stop re-run `8/21` (38%), settled re-run `8/24` (33%) — a reproducible ~8 janky frames per 3-tap tab sweep (50th pct 11–19 ms, 90th 129–150 ms, GPU 3–4 ms = CPU-side, not GPU-bound; last C4 pass 2026-12-26 at `ea46d41`; open finding for the maintainer — triaged 2027-01-01 in the `8bef0e2` row above). C5 `164705–180107 KB` PSS, C2/C6 `0`. Gate B2/C3: the default suite follows the app's selected engine (LiteRT-LM on this vault), so the llama.cpp prefix-cache pair needs `--model qwen3.5-0.8b-q6` — with it, cold miss → RAM hit → disk hit after force-stop (260 ms prefill), every `attempts=1`. No-speech: 5 s silent 16 kHz mono WAV via `DEBUG_CAPTURE` — **voice-note path** passes (pre-LLM gate fires: title `No speech detected`, `stage2_attempts=0`, no LLM narration) but **tape path fails** (`tags=tape` → `is_meeting` → `run_meeting_map_reduce` returns before `pre_llm_non_speech_gate` at `pipeline.rs:672`, so whisper's non-empty `[BLANK_AUDIO]` marker narrates a fabricated `completed` summary and no `transcribe_error` label is recorded) — fixed same day in `8bef0e2`; `0` "LiteRT-LM fell back / Switch back to llama.cpp" warnings and `0` FATAL/ANR in both runs. Evidence: `tools/device_bench/runs/20270101-153750` (llama), `-154133` (litert), `-154441` (tape); silent-run JSONs `/tmp/opencode/silence-result.json`, `/tmp/opencode/silence-vn-result.json`. Release vault `dev.essencia.mobile` (`v10701`, last update 2026-12-28 11:39) untouched; run temp files removed from `/data/local/tmp` (pre-existing maintainer files left in place). |
| 2027-01-01 | Pass 2 Stages 1–5 build range `620870d` → `1315f16` (+ Desktop `f2f3d97`); v0.8.0 release prep (Stage 6) | Host only — Phone 3a (`00143154F000085`) disconnected | Gate A (host): `cargo fmt --check`, clippy `-D warnings` (core/transport/inference/local-api/mobile-ffi), workspace tests 582 pass / 0 fail / 2 ignored, STE100 0 findings, `run_fixtures.py --self-test` pass, `:app:testDebugUnitTest` + `:app:lintDebug` + `:app:verifyPaparazziDebug` BUILD SUCCESSFUL. Stage 6 R8 audit: `assembleRelease` arm64-v8a (`app-release-unsigned.apk`, versionName 0.8.0 / versionCode 10800); ABI inventory pass — `lib/arm64-v8a/` carries `libessencia_mobile.so`, `libessencia_whisper.so`, `libc++_shared.so`, `libjnidispatch.so`, `libLiteRt.so` + `liblitert_jni.so` + `liblitertlm_jni.so`, `libsherpa-onnx-jni.so` (+ c-api/cxx-api + `libonnxruntime.so`), 0 `lib/x86_64/` entries; keep rules verified in DEX — `uniffi.**` 447 classes, `com.google.ai.edge.litertlm.**` 141, `com.k2fsa.sherpa.onnx.**` 135, `com.google.zxing.**` 316 + `CaptureActivity` originals kept, only 12 `$$ExternalSyntheticLambda` renames (no JNI/UniFFI targets); tracker scan 0 hits (firebase/gms/play/facebook/sentry/crashlytics/appsflyer/datatransport/mlkit) and no Play Dependency Info block (`0x504b4453`). Gate B `adb-smoke` + Gate B2/C3 fixture suites + on-device no-speech fallback: **skipped (device disconnected)**. Signing: unsigned local R8 build — signing handled by `.github/workflows/release.yml` on tag push; `dev.essencia.mobile` untouched. Pending Verification Backlog rows checked off per maintainer Pass 2 verification. |
| 2026-12-28 | Working tree on top of `810de7a` (Tape Mode Phase 1; debug APK built 13:25) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Slice D.3 smoke: install/launch, foreground service + notification + wake-lock scoping, pause/resume, markers, 60 s lock, Save + draft cleanup, progress, mid-run Stop, reprocess, marker seek pass. Phone↔desktop iroh sync blocked (desktop peer unreachable). | Details in the subsection below. Evidence: `/tmp/opencode/d3-smoke/`. |
| 2026-12-26 | `ea46d41` + Fix A/B (v0.7.0 pre-release: Desktop `WorkspaceSnapshot` v1 import + unwrapped backup error toast; debug APK `arm64-v8a`) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Gate B `adb-smoke` C0-C2 + C4-C6 pass (C3 skip), Gate B2 pass, Local API/MCP E2E pass, Backup cross-platform pass, Peer Sync E2E pass | Final `adb-smoke`: C2 `0` FATAL/ANR, C4 `6/67` janky (`8%`, 50th `11 ms`, 90th `16 ms`, 95th `18 ms`, 99th `20 ms`, `0` missed vsync), C5 `453869 KB` PSS, C6 `0` secrets. Initial cold run 1 hit `21/73` (`28%`); warm run passed at `8/61` (`13%`). Found and fixed two bugs live: Desktop backup import rejection and raw `text=` toast prefix. Original vault restored and `dev.essencia.mobile` left untouched. |
| 2026-12-24 | `e1f8fee` (v0.6.4 release gate: Gate A + `--ste100-strict` + Gate C debug verify & R8 `assembleRelease` + Gate B `adb-smoke` on `dev.essencia.mobile.debug`) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Gate A 10/10 (`cargo-test-workspace` passed on re-run; `ste100` 0 findings), Gate C debug verify + R8 `assembleRelease` + ProGuard 3/3, Gate B `adb-smoke` C0–C2 + C4–C6 pass (C3 skipped) | Initial `release-gate-e1f8fee.md` hit transient `cargo-test-workspace` exit 101 (clean re-run exit 0) and warm-process C4 (`33/49` = `67%`) / C5 (`1823291 KB`); cold `am force-stop` re-run passed C4 (`12/75` = `16% <= 20%`), C5 (`1520609 KB <= 1572864 KB`), C2 (`0` FATAL/ANR), C6 (`0` secrets). Ask Vault empty-state IME gap (`100 px`) and Settings hardware Back (`Appearance`, `Local Models`) verified live. `dev.essencia.mobile` left untouched. Evidence: `/tmp/essencia-release-gate/release-gate-e1f8fee.md`. |
| 2026-12-23 | `e019c04` (v0.6.3 release gate: Gate A 10/10 + `--ste100-strict` + R8 `assembleRelease` + Gate B `adb-smoke` warm re-run + Gate B2 on-device matrix, all on `dev.essencia.mobile.debug`) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Gate A 10/10 (`ste100` 0 findings), Gate C R8 `assembleRelease` + ProGuard 3/3, Gate B `adb-smoke` C0–C2 + C4–C6 pass, Gate B2 matrix 16 pass / 5 skip | Run 1 cold-install C4 failed at `24/75` (`32%`); the warm re-run passed at `8/62` (`12%`). `TOTAL PSS 160794 KB`. `0` app FATAL/ANR/secret lines. `dev.essencia.mobile` (`v0.6.1`) left untouched. Evidence: `/tmp/opencode/v063-b2/`. |
| 2026-12-22 | `b10f155` (v0.6.2 release gate: Gate A + `--ste100-strict` + R8 `assembleRelease` + Gate B `adb-smoke` on `dev.essencia.mobile.debug`) | Nothing Phone 3a (A059, Android 17, `00143154F000085`) | Gate A 10/10 (`ste100` 0 findings), Gate C R8 `assembleRelease` (`1m 7s`) + ProGuard 4/4 `with_foreign` + `uniffi.**` + `com.google.ai.edge.litertlm.**`, Gate B `adb-smoke` C0–C6 pass | Cold launch ok (pid 17469); fixed `adb-smoke.sh` C4 to reset cold-launch frames before tab switches (`1/63` janky = `1%` <= `20%`, matching manual tab-switch run `6/87` = `6.9%`, 50th `10 ms`, GPU 50th `2 ms`); `TOTAL PSS 136540 KB`; `0` FATAL/ANR/secret lines. `dev.essencia.mobile` (`v0.6.1`) left untouched. |
| 2026-12-22 | `b4799e4` + `LiteRtEngineDriver.kt` Stop fix (debug APK, arm64-v8a; R8 release APK built unsigned) | Nothing Phone 3a (A059, Android 17) | ADR-0109 live USB verification: expanded FTS5, `6/6` E5 embeddings, hybrid search, llama.cpp + LiteRT-LM Ask streaming/Stop, refusal card | Schema v9 (`PRAGMA user_version = 9`, `6` active FTS rows + `1` trashed filtered out, `6/6` `384`-dim `multilingual-e5-small-q8_0.gguf` embeddings). Cross-lingual/semantic search verified (`dentist` → `Clinic visit`, `cafe` → `Café crème`). Ask Vault streaming verified on both Qwen 3.5 0.8B Q6_K (`llama.cpp`) and Gemma 4 E2B (`litert_experimental`): cold `"What is due this week?"` `29.56 s`, mid-stream Stop returned cleanly in `2.78 s` after switching `AndroidLiteRtSession.generateStream` to `100 ms` polling + executor-thread `cancelProcess()` (fixing a `litertlm-android` next-turn deadlock), immediate warm follow-up completed in `6.50 s`, empty-retrieval refusal rendered as a card. Logcat: `0` FATAL / ANR / `UnsatisfiedLinkError` / `SQLiteException` / `EssenciaLiteRt` errors. |
| 2026-12-21 | `c0ffd62` (Passes 1–3 on top of v0.5.0: `1872c8b` + `4e33a53` + `c0ffd62`; release-native arm64-v8a debug APK) | Nothing Phone 3a (A059, Android 17) | llama.cpp suite 7/7 (`tools/device_bench/runs/20261221-152931`) + LiteRT-LM suite 6/6 (`tools/device_bench/runs/20261221-153721`) + Local API v2 Pass 1/2 re-verification 9/9 | Pass 4 stabilization re-verification. llama.cpp: every Stage 2 case `stage2_attempts=1`; disk-prefix pair 21719 ms cold miss → 514 ms disk-tier hit after `am force-stop` (wall 28697→6407 ms). LiteRT-LM (Gemma 4 E2B): warm reuse via the shared `LiteRtDriverHolder` (cold 67.2 s → warm 44.3 s, cold-reload 24.0 s, all attempts=1). API checks: default READ-ONLY 8 tools + `scope_disabled` denials; `resolve_title` leading-newline fallback; `collection_ids` replace/clear; `2026-02-31` → 400; `update_task` `due_at: null` clear; trash/restore; READ-ONLY restored after cleanup; OpenCode MCP connected. UI smoke (Local Models + Search TASKS); logcat 0 app FATAL / 0 app ANR / 0 token leaks. |
| 2026-12-21 | working tree on top of `db83f59` (ADR-0106 mutable scopes) | Nothing Phone 3a (A059, Android 17) | ADR-0106 wireless ADB smoke 12/12 executed checks | Default READ-ONLY 8 tools + `403`/`isError` `scope_disabled`; catalog 8→11→15→18→8 with scope toggles; write/update/delete/restore E2E incl. `due_at: null` clear + tags patch; TASK_REMINDER armed 2026-12-22 08:30 on create, cancelled on `delete_task`; cleanup + all scopes restored OFF; OpenCode connected. Widget dumpsys skipped (ROM has no appwidgets service); desktop peer sync skipped (Not paired). |
| 2026-12-21 | debug build installed 2026-12-21 10:42:26 (contains `287bfa3` `extract_json_object` balanced-brace fix + ADR-0105) | Nothing Phone 3a (A059, Android 17) | llama.cpp suite 7/7 (`tools/device_bench/runs/20261221-114937`) + LiteRT-LM suite 6/6 (`tools/device_bench/runs/20261221-115333`) | Both automated sweeps re-run after the balanced-brace fix: zero wasted Attempt 2 retries — every Stage 2 case `stage2_attempts=1` (lockscreen negative short-circuits at 0, as designed). Before→after vs pre-fix `20261220-205040` (llama.cpp, attempts 2→1): `unrelated_note_b` 8082→2286 ms, `disk_prefix_cold` 20240→14855 ms, `disk_prefix_warm_after_kill` 9748→4129 ms with 304 ms disk-tier prefill vs 10924 ms cold miss. LiteRT-LM (Gemma 4 E2B): cold 54.5 s → warm 36.6 s, cold-reload 24.6 s, all attempts=1. |
| 2026-12-21 | working tree on top of `6314488` (ADR-0105 Phases 1–3 + audit fixes) | Nothing Phone 3a (A059, Android 17) | Local API live checks 7/7 (REST + MCP) + OpenCode v2.6.4 six tools + live `get_stats` | LAN-reach bind over Tailscale; bearer token via `<token>` placeholder (never committed). OpenCode `2026-07-28` tools/list requires `ttlMs`/`cacheScope` — client pinned to `protocol: "legacy"` until added. Finger-pass UI rows pending. |
| 2026-12-20 | `3c0a481` / `a5e1d68`+`b0748d2` (device-bench harness, release-native arm64 `.so` in `assembleDebug`) | Nothing Phone 3a (A059, Android 17) | llama.cpp suite 7/7 + LiteRT-LM suite 6/6 + honest missing-bundle negative | Headless `adb` sweeps (`tools/device_bench/runs/`). llama.cpp: `miss`/`ram`/`disk` prefix tiers all proven (cold 13008 ms prefill → warm RAM 2265 ms in one pid; post-force-stop disk restore 585 ms), `stage2_attempts` honest 0/1/2, pid 11429→14147 changed only on the runner's own `am force-stop`; earlier `reddit_dark_warm` disk hit diagnosed as OS LMKD pressure, not an in-app bug (`20261220-205040/DIAGNOSIS.md`). LiteRT-LM (Gemma 4 E2B `.litertlm`): warm reuse 54.7 s → 37.6 s, cold-reload 23.4 s, `stage1_gate` populated, LiteRT `timings` null/`"n/a"`, missing bundle → honest `ok=false` error (`20261220-202000/`). Settings > Local Models visual check deferred — screen locked during the runs. |
| 2026-12-15 | `987c382` (dogfood `android-debug-2026-12-15-widget-dark-glyph-size`) | Nothing phone (A059, Android 17) | Homescreen widgets & shortcuts — all rows | Maintainer-verified on device across the ADR-0097 saga (`f469623`→`987c382`): theme flips, launch-task hygiene (trampoline affinity + `CLEAR_TASK` morph), adaptive dark shortcut icons at final glyph size. |
| 2026-12-15 | `0.1.10`/`0.1.11` releases (10110/10111) + spike dev builds | Nothing phone (A059, Android 17) | Capture gestures (hold-to-talk, hold-off, text-never-arms, per-gesture presets, single-press freeing), meter (5x retest pending on 0.1.11 — user verdict good), capture page org, clipboard text/image/toggle, viewer pinch, voice player, orbit feel, crop drag, deep search, For You source, inspector parity, collections local, engine config, pack box, existence re-check, manage imported, create preset, rename/delete preset, reminders opt-in/T-30 fire/never-notifies, themes (Extra Dark, Light+system-dark), composer bars | Maintainer finger/ear pass. Notes: T-30 fired exactly at due−30 (task due 19:05, fired 18:35) after a power-hold reboot incident earlier (Android ~10s power-hold forced reboot → ADR-0102 tap-to-talk). Sensitive-clip sub-check unexercised (no password-manager clip handy). Deep paging/library-scroll deferred (needs >50 active captures; workspace ~9). Migration n/a on current installs. Vault merge still pending (post-reinstall re-pair). Delete-referenced-custom + picker-kind probe + manage redesign + entry-bar transparency: fixes built after 0.1.11, retest on next tag. No due-time editing exists in mobile UI (recorded gap). |

### Tape Mode Phase 1 — Slice D.3 on-device smoke test (2026-12-28)

Live ADB run on `dev.essencia.mobile.debug` (uid `10430`, pid `22724`, serial `00143154F000085`). Device clock window `14:33`–`14:47`. Evidence: `/tmp/opencode/d3-smoke/` (UI dumps, `dumpsys-power-final.txt`, `dumpsys-services-final.txt`, `dumpsys-notification-final.txt`, `full-logcat.txt`, screenshots).

| Sub-check | Verdict | Evidence |
| --- | --- | --- |
| Install + clean launch | pass | `adb install -r` Success; `0` FATAL EXCEPTION lines in `full-logcat.txt`; focus `EssenciaActivity`. |
| Meeting sheet start | pass | Library → Meeting → Start recording → state `Recording`, timer counts; `dumpsys activity services`: `isForeground=true foregroundId=73 types=0x00000080` (MICROPHONE); `dumpsys notification`: record id `73`, channel `meeting_recording` ("Meeting recording", `ONGOING_EVENT|FOREGROUND_SERVICE`, 3 actions). |
| Wake-lock scoping | pass | `essencia::meeting-recording` PARTIAL_WAKE_LOCK held while recording (uid `10430`, pid `22724`). History: ACQ `14:34:18.708` (start), REL `14:34:47.762` (pause), ACQ `14:35:07.148` (resume); second session ACQ `14:44:19.118`, REL `14:44:50.858` (save). Final `dumpsys power`: `0` active essencia locks. |
| Pause / resume | pass | Pause: UI `Paused` + `Resume`, timer frozen `00:28`, app lock released. Resume: UI `Recording`, timer `00:34`, lock re-acquired `14:35:07`. |
| Markers | pass | Two added: `[00:41]`, `[00:44]`. A third `[07:44]` came from the manual unlock tap (stray gesture), not from the test flow. |
| ~60 s screen lock | pass | `KEYCODE_SLEEP` at `14:35:33`; at t+8 s and t+60 s the lock is held (`ACQ=-1m31s975ms`) and the FGS stays `isForeground=true`; `0` FATAL. Screen stayed locked (secure lock; ADB cannot dismiss); the owner unlocked by hand; recording continued (`08:17`). |
| Save + draft cleanup | pass | Save opens the inspector: `Meeting note`, player `00:00 / 08:27`, marker rows `[00:41]`/`[00:44]`/`[07:44]`, body carries the `[MM:SS]` lines, tag chip `meeting`. `run-as … ls files/meeting_drafts/` empty (draft + sidecar removed). |
| Processing progress | pass | Live stage line `Transcribing 17/19`; completion retitles to `Meeting notes summary` with an honest brief summary, transcript `[07:28] [Music]`, added tags `music`/`briefing`; `meeting` tag survives. |
| Mid-run Stop | pass | Second 25 s recording: Save → `Transcribing 0/1` + `Stop processing` → tap → capture stays `Meeting note`, no transcript/summary (no fake completion), `meeting` tag kept, `Process` shown (status not `completed`). |
| Reprocess | pass | Process → `Transcribing 0/1` → `Assembling summary 0/1` → completes: `Meeting notes`, transcript `[Music] [BLANK_AUDIO]`, honest summary. |
| Marker seek | pass | Tap `[00:41]` row in the player → time label `00:41 / 08:27`. |
| Teardown after save | pass | Final `dumpsys activity services`: `0` MeetingRecorderService records; notification record removed (channel stays registered); `0` active wake locks. |
| Phone↔desktop iroh sync | blocked | Peer list shows `Essencia desktop` (`1 paired`, fingerprint `55223d20…`). `Sync now` ran SyncService `14:46:15`→`14:46:35` (~20 s) with the `essencia-sync` multicast lock; no peer contact. SELinux denied `nlmsg_readpriv`/sysfs `net` reads for discovery; the desktop app is not running on the host. End-to-end sync (audio blob, tags, markers, transcript, 0009 FTS) unverified. No visible sync status line on the Sync page or For You after the attempt (observation, not a verified bug). |

### Tape Mode fast entry points — on-device smoke, second pass (2026-12-28)

Slices 1–7b landed in the working tree. Automated unit tests, debug
builds, and the Paparazzi golden gate pass. This second pass ran live
on `dev.essencia.mobile.debug` (serial `00143154F000085`, debug APK
built 16:31). The desktop app ran from the local debug build.

| Surface / check | Verdict | Evidence |
| --- | --- | --- |
| Install + launch | pass | `adb install -r` Success. `topResumedActivity` = EssenciaActivity. 0 `FATAL`/`AndroidRuntime` logcat lines. |
| F2 persistent last-sync outcome | pass | Settings > Sync shows `Failed · peer unreachable · 2026-12-28 16:51` from the auto sync before desktop start. After manual **Sync now** it shows `Synced · 2026-12-28 16:55`. Prefs `essencia_sync_outcome.xml` persist `last_sync_succeeded=true`. Shots: `shot_sync_f2_failed.png`, `shot_sync_f2_synced.png`. |
| Phone → Desktop meeting sync (#13) | pass | Desktop holds both D.3 meeting captures with markers, transcript, summary, and the `meeting` tag. `captures_fts MATCH 'meeting'` returns both on desktop and on the phone 0009 index. User confirmed the LAN auth errors (F1) came from a manual unpair and re-pair during the run. Sync succeeded after the re-pair. Detail below. |
| Library `Meeting` filter + floating Record | pass | Pill `Meeting 2` filters to the two meeting captures. Floating **Record** opens the Meeting sheet. Shots: `shot_library_meeting_filter.png`, `shot_record_sheet.png`. |
| Launcher `meeting` shortcut (trampoline path) | partial | `SHORTCUT_MEETING` intent autostarts one session: service `MEETING_START` + FGS notification id 73. Launcher long-press UI not exercised. |
| Service marker + Stop-and-save | pass | Sheet **Add marker** writes `[00:36] Marker` plus a haptic. **Save** produces capture `01a2bd9e` with tag `meeting`. Drafts empty, 0 service records after teardown. |
| Voice Composer seeded handoff | partial | **Tape Mode** chip fires `MEETING_START_SEEDED`. Saved blob holds 38.1 s. Composer temp files consumed. Drafts clean after Save. Speech content untested: the take was silence. |
| Essential Key `meeting` gesture | pass | Mapping `essential_triple=meeting` saved and shown as **Start meeting**. User confirmed the physical Essential Key triple press successfully initiated Tape Mode (F3). |
| Quick Settings Meeting tile | pending | Tile declared with `BIND_QUICK_SETTINGS_TILE`. Add/tap and lock-screen `unlockAndRun` not exercised. |
| Morphing 2x2 Meeting widget | pending | `MeetingWidgetProvider` registered in the `appwidget` dump. Homescreen placement + Light/Dark morph not exercised. The 2026-12-21 note was wrong: the service exists as `appwidget`. |

Evidence files live in `/tmp/opencode/smoke/` (screenshots, UI dumps,
DB pulls).

**Sync #13 detail (merged, 2026-12-28).** The desktop log shows repeated
`authentication failed` on incoming LAN connections from 16:53:46, plus
four aborted handshakes at 16:55:00. The user manually unpaired and
re-paired the devices during the run (F1 confirmation), and that manual
re-pair caused the LAN auth errors. No code fix was needed. After the
re-pair, sync succeeded: both D.3 meeting captures landed on the desktop
with their markers, transcripts, summaries, the `meeting` tag, and audio
blobs, and `captures_fts MATCH 'meeting'` returns both on desktop and on
the phone. The earlier note that the blobs never left the phone described
the state before the re-pair and is superseded by this one.

**Essential Key detail.** The original mapping was triple = flashlight.
This pass set triple = meeting per the test plan. The hardware press
works now (F3 user confirmation). Restore the flashlight mapping when
ready.

### Gate B2 feature matrix - v0.7.0 pre-release (`ea46d41` + Fix A/B, 2026-12-26)

Live ADB verification on `dev.essencia.mobile.debug` (serial `00143154F000085`).
Tokens, LAN IPs, and pairing codes are redacted (`<token>`, `<ip>`, `<pairing-code>`).

| Feature or flow | Verdict | Evidence |
| --- | --- | --- |
| GNOME HIG UI (For You, Library, Collections, Trash, Search, Ask Vault, Settings) | pass | Visually inspected screenshots across all tabs and subpages. |
| Capture Inspector (task box, checkbox, due date row, delete icon) | pass | `Remove banner` shows clean rounded task row, yellow checkbox, due label, and delete icon. |
| Settings > Appearance (Classic and Dot Matrix packs, Light, Dark, Extra dark) | pass | Both dock icon pairs and all three themes switch cleanly. |
| Empty-state Pica dot-matrix mascots (Search, Ask Vault, For You) | pass | All three mascots render crisply with expected layout spacing. |
| Settings > Capture Essential Key mapping | pass | Shows Single `Text`, Hold `Voice`, Double `Open Essencia`, Triple `Flashlight` (user pref). |
| Micro-interactions (task check-off odometer roll, Search/Ask Vault capsule) | pass | `10 pending tasks` rolled to `9 pending tasks` (`Tomorrow 1` to `0`); capsule switches cleanly. |
| Local API and MCP E2E (loopback `adb forward`) | pass | `GET /v1/health` and `/v1/stats` return 200 (unauth 401). Read-only lists 8 tools with `ttlMs=300000` and `cacheScope=private`; write calls return `403` or `isError` with `scope_disabled`. All scopes ON lists 18 tools; create, update, trash, restore, and delete pass. Restored READ-ONLY and stopped server. |
| Mobile backup export (`Settings > Storage`) | pass | Exported `14 captures`, `32 tasks`, `1 collection`, `12 trashed`, and `25` media files (`7.0 MB`). |
| Cross-platform Desktop to Mobile import (Fix A) | pass | Imported `2 captures`, `2 tasks`, `1 collection`, and `1` BLAKE3 receipt image (`Note 1`, `Image 15`, `Collections 2`, `10 pending tasks`). Second import reports `Already up to date. Nothing new to import`. |
| Invalid backup toast (Fix B) | pass | Shows `not a valid backup.json` without raw `text=` prefix. |
| Cross-platform Mobile to Desktop import | pass | All `14` active, `12` trashed, `21` active tasks, `1` collection, and `25/25` blobs imported into temp DB. Note: Desktop re-saves `11` trashed-capture tasks on second import. |
| Pairing `FLAG_SECURE` check | pass | Both debug windows report `SECURE` flag while pairing reveal modal is open. |
| Live Peer Sync E2E (Mobile to Desktop and Desktop to Mobile) | pass | Merge and pair accepted (`377` events, `26/26` BLAKE3 blobs, `0` failed, task completion synced). Desktop capture and task synced to Mobile SQLite WAL (`2` events sent, `0` failed). Note: Library tab did not auto-refresh count after `Sync now`. |
| C3 AI fixture suite | skip | Inference, prompts, and migrations did not change since `v0.6.4`. |

### M3 sync idle standby — battery & thermal check (2026-12-28)

Live ADB measurement on `dev.essencia.mobile.debug` (UID `u0a430`, serial `00143154F000085`, Nothing Phone 3a, desktop peer offline).

- **Window:** `2026-12-28T08:32:28Z` → `09:14:00Z` (**41m 32s** background idle after launching app and pressing Home).
- **Power (`dumpsys batterystats dev.essencia.mobile.debug`):** `0.180 mAh` total (`cpu=0.161 mAh`, `wifi=0.0192 mAh` across `41m 14s` fgs — **0.00% of 4,595 mAh capacity**).
- **Battery level:** `83%` → `86%` (charge counter `3825532` → `3996121`; phone stayed USB-powered while idling, so UID power estimate from `batterystats` is the drain metric).
- **Thermal (`dumpsys thermalservice`):** `Thermal Status: 0` before and after (`battery=20.738°C`, secondary sensor `29.229°C` → `29.103°C`).
- **Wakelocks (`dumpsys power`):** zero stuck Essencia wakelocks held (only historical `ACQ` entries from Dec 18–24).
- **Pending:** 25+ capture sustained LAN / opt-in N0 relay sync burst (deferred to avoid disturbing the phone's live pairing against a throwaway `/tmp/essencia-m3-soak-...` desktop profile).

### Gate B2 feature matrix — v0.6.3 (`e019c04`, 2026-12-23)

Live ADB verification on `dev.essencia.mobile.debug` (serial `00143154F000085`).
Full evidence: `/tmp/opencode/v063-b2/gateb2/` (UI dumps, screenshots, logcat).
Token and endpoint IP values are redacted in every saved file.

| Feature/fix | Verdict | Evidence / reason |
| --- | --- | --- |
| Pica adaptive launcher icon (`4e40c4b`, `2c4f0b9`, `c2eaf2a`) | pass | APK holds `mipmap-anydpi-v26/ic_launcher.xml` + background/foreground/monochrome layers. |
| For You launch + tab shell | pass | `ui-31`, `ui-37` dumps show the due-date sections. |
| Collections single pill row + Share pill (`f9893df`) | pass | `ui-09`, `ui-10`: one Share pill, no toggle row. |
| Collections BackHandler double-back (`f9893df`) | pass | `ui-11` first Back returns to list; `ui-12` second Back leaves the sub-tab; pid alive. |
| Ask Vault label + dock back arrow exit; New/Find removed (`935fdc2`) | pass | `ui-02` shows `ASK VAULT`; `ui-03` shows the dock arrow exit. |
| Onboarding Step 1: collapsible tiers, 48dp chevron, import card select | pass | `ui-15`, `ui-16` expand; `ui-17` flips the CTA to "Continue" with no tier download. |
| Onboarding Step 1: floating dismissible warnings (`fcc1d55`) | pass | `ui-15` shows the warning with Close; `ui-18` hides it after Close. |
| Onboarding Step 2: ADB section + copy toast | pass | `ui-19` shows the ADB block; `ui-20` shows "ADB command copied". |
| Onboarding Step 3: tri-state peers, Pair/Restore side by side (`71c9aba`) | pass | `ui-21`, `ui-25`: "0 paired · 3 captures", "Waiting" state, no error flash. |
| Onboarding Step 4: endpoint panel, copy glyphs, floating CTA, LAN warning toast, onDispose hide (`935fdc2`, `10727ca`, `ec9ad11`) | pass | `ui-26` shows the panel + warning; `ui-27` shows Finish closing the tour and hiding the warning. |
| Onboarding Step 4: scope pickers (ADR-0106) | skip | The Permissions box needs a live MCP client connection. Gating observed correct; server kept Stopped. |
| Settings > Local Models: LiteRT fallback floating banner (`f9893df`) | skip | Condition inactive (llama.cpp active). Layout verified in `SettingsLocalAiPage.kt:823`. |
| Settings description STE100 copy (`1037ff3`, `0b203ef`) | pass | `ui-29`: short active sentences. |
| Settings > Local API: Overview above scopes, copy glyphs, Regenerate Secondary, same-color pairs (`f9893df`, `d99b383`, `10727ca`) | pass | `ui-33` dump order; `shot-34` pixel sample `[17,17,17]` on all four pair buttons. |
| Pairing reveal `FLAG_SECURE` (`aa2e327`) | pass | dumpsys shows the SECURE flag; `shot-23` app-region mean luma `0.0`. Code never dumped. |
| Reminder receiver split (`701c9b6`) | pass | `AndroidManifest.xml:312-322`: alarm receiver unexported; re-arm receiver exported with boot/time filters. |
| `network_security_config` cleartext scope (updated after `701c9b6`) | code-checked | `res/xml/network_security_config.xml` permits cleartext at platform level. `CustomEndpointConfig.validateUrl` limits HTTP to loopback, LAN, Tailscale, and `.local` hosts. Public hosts need HTTPS. |
| Vault-key fail-closed (`701c9b6`) | skip | Needs destructive key-loss testing. Unit coverage: `VaultCipherTest`. |
| Essential Key physical press | skip | Needs a hardware press; adb keyevents do not reach the accessibility key filter. |
| LAN peer sync | skip | Device Not paired; pairing a live peer is out of scope. |
| C3-fixtures AI harness | not required | No commit since v0.6.2 touched `crates/essencia-inference`, migrations, prompts, `LiteRtEngineDriver.kt`, `CaptureProcessor.kt`, or model routing. `AskVaultView.kt` changed for UI/copy only (`git diff --name-only v0.6.2..HEAD`). Gate B2 rule 4 therefore does not trigger it. |
| Logcat hygiene after all taps | pass | `logcat-final.txt`: 0 app FATAL/ANR, 0 secret-shaped lines. The one FATAL line belongs to the uiautomator harness (pid 7029). |

Restoration: Local API left Stopped. No scope, port, or bind changes. App left on For You.

### Tape Mode on-device smoke check (2026-12-29)

Live ADB verification on `dev.essencia.mobile.debug` (serial `00143154F000085`, Nothing Phone 3a, model A059). Fresh debug APK `android/app/build/outputs/apk/debug/app-debug.apk` (118 MB, built 2026-12-28 22:45, md5 `619c25ee8f2b5bbb4966e5d024729a01`) installed with `adb install -r`; `lastUpdateTime` = 2026-12-29 07:56:40. Working tree = Tape Mode slices 1-5, uncommitted on master @ `15e6379`. AI backend: llama.cpp `Qwen3.5-0.8B-Q6_K.gguf` (device default; no credential changes).

| Check | Verdict | Evidence / reason |
| --- | --- | --- |
| Install + crash stability | pass | `install -r` Success; 43,083 logcat lines across the whole run: 0 FATAL exceptions, 0 SIGABRT, 0 SIGSEGV; app pid alive through the last dump. |
| Library Tape pill + badge | pass | "Tape 5" badge counts 5 active legacy `meeting` captures (the 6th legacy capture sits in Trash, and the count excludes it); filter ON shows only tape captures; after the smoke save the badge reads 6 (5 legacy + 1 canonical `tape`); trash returns it to 5. Both spellings ride `count_captures_with_tags`. |
| Floating Record/Open CTA | pass | Idle shows "Record a tape"; tap autostarts the sheet. Close the sheet with the session live and the label flips to "Open tape"; tap reopens the sheet onto the live session (timer continued at 00:22). Discard shows the confirm dialog ("Discard deletes the recording and its markers."); confirm stops the session, archives the notification, and stops the service. |
| Recorder sheet + pure markers | pass | Sheet autostarts on open (no idle Start button). Header row = Recording status + level meter + timer. "Add marker" wrote bare `[00:28]` and `[00:30]` chips; no relabel editor exists. Save produced "Tape note". |
| Save contract (tag/body/transcript) | pass | DB row `01a2c0cf-cb26-7060-8d47-989d531357c2`: `kind=voice`, `ai_status=completed`, `audio_duration=00:42`, tag set `minimal, recording, silence, tape` (canonical `tape` present); body keeps markers verbatim (`[00:28]smoke_body_line` / `[00:30]`); transcript travels alone (`[silence] [silence]`). |
| Inspector Markers row | pass | Time-only pills `00:28` / `00:30`; plain body strips raw `[MM:SS]` lines (the Edit view shows the raw body preserved); tapping a pill seeks the player to `00:28 / 00:42`; Transcript renders as its own field. |
| Map-Reduce live run | pass | Ambient (no speech) tape ran transcribe, classify, map, reduce on llama.cpp; kind resolved to general (fail-open on silence); summary heading "Key points:"; Highlights stayed prose with no raw `[MM:SS]` anywhere (§9.4). |
| Copy surfaces | pass | Composer Voice mode shows the "Tape Mode" pill; Settings > Capture > Essential Key lists "Start tape" (triple press); ongoing notification title reads "Tape recording" (dumpsys). Widget/shortcut/tile labels verified in the APK resources (`strings.xml`: Tape, Start a tape, Tape recording controls). |
| Physical surfaces | manual-only | Launcher widget placement, QS shade tap, and launcher shortcut long-press need hands; the labels above come from resources in the installed APK. |
| Lecture/Meeting classifier scenarios | manual-only | Needs spoken scenario audio. No TTS tool on the host, no audio fixtures in-repo, and the debug harness does not stamp the tape tag. The kind mechanism passed the live run above; `MeetingFilterTest` and `pipeline_tests` cover the four headings. |
| Smoke-capture cleanup | pass | Capture `01a2c0cf-cb26-7060-8d47-989d531357c2` moved to Trash ("Moved to Trash."); `files/_smoke_snap` removed; RECORD_AUDIO untouched (pre-granted USER_SET); no settings changed. |

Restoration: Tape filter toggled off; app left on Library. No permission, credential, or setting changes.

### Option A — live Whisper chunking smoke gate (resolved 2027-01-01)

The transcript-fed tape bench (`--suite tape`) proves the Map-Reduce
stages over stored text but never exercises the speech backend. The
remaining gap is the chunked Whisper path itself: recordings over
`MEETING_LONG_AUDIO_THRESHOLD_MS` (45 s) transcribe window-by-window
through the whisper facade (`whisper_facade_transcribe_chunked`,
ADR-0111 Phase 1) with cooperative cancel and per-window progress.
Option A closes it with one live 90 s recording — no fixtures, no TTS,
one real take:

| Step | Action | Expected evidence |
| --- | --- | --- |
| 1 | Install the debug build, open the app once so the device identity exists. Speech model installed (Settings > Local Models). | Launch clean; 0 app FATAL in logcat. |
| 2 | Record a tape of ~90 s of real speech (tap **Record a tape**, speak, wait past the 45 s long-audio threshold, add one `[MM:SS]` marker, Save). | Capture row `kind=voice`, `audio_duration ≥ 01:30`, canonical `tape` tag. |
| 3 | Process the capture (auto foreground pass or the Process button). | `transcribe` stage reports progress across multiple windows (per-window `on_progress` callbacks in logcat), not a single 0→1 jump; then classify/map/reduce run; `ai_status=completed`. |
| 4 | Inspect the result. | Transcript carries re-stamped `[MM:SS]` blocks (50 s interval restamping — `MEETING_TIMESTAMP_INTERVAL_MS = 50_000` — `format_chunked_transcript` shape); body keeps the user marker verbatim (ADR-0111 invariant 1); summary heading present with no raw stamps. |
| 5 | Cancel pass: record another ~90 s take and tap Stop mid-transcribe. | Cancel lands between windows (`InferenceError::Cancelled`, never a generic failure); the honest fallback keeps the full transcript plus markers — no fabricated summary. |

Verdict: **resolved 2027-01-01** — see Pending Verification Backlog L42
and the `2027-01-01` Results log rows above (`8bef0e2` / `1315f16`).

### Pass 1.1 polish — verification checklist (2026-12-30)

Worker run had no device attached, so the physical rows below stay
pending per ADR-0078; the host-verifiable checks are marked with their
gate evidence.

| Check | Verdict | Evidence / reason |
| --- | --- | --- |
| Orthogonal dot-matrix reels (51 dots, 3.00dp grid) | pass (host) | `MeetingWidgetTest.dotMatrixReelsHave51SymmetricGridDots`: 51 dots parsed from `widget_tape_reels_dot.xml`, exact mirror symmetry, min center distance 3.00dp. |
| Marker label helper (`update_marker_label_in_body`) | pass (host) | `tape_markers` unit tests: add/update/clear, stamp + surrounding lines verbatim, first-match-wins, CRLF + no-trailing-newline preservation; UniFFI export compiles `--no-default-features`. |
| Single-row 48.dp voice player | pass (host) | `:app:compileDebugKotlin` + `:app:testDebugUnitTest` green; layout is one Row (no Box overlap hacks). |
| Option A inspector (pinned player + Overview \| Ask) | pending (device) | Open a tape: pinned player + tab bar; citation pills seek without playing; Thinking… pulse while generating. |
| Seek-only markers + long-press label | pending (device) | Tap a marker pill: highlight + seek, playback never toggles; hold opens "Label marker"; Save rewrites only the label text. |
| Speaker sheet copy ("Name for this speaker", "Save voice") | pending (device) | Copy verified in source; on-device render pending. |
| Marker turn-snap & skip labels (backlog #2) | pending (device) | No device in the worker run; unchanged backlog row. |

### Pass 1.3 chat UI + Stop fix — verification checklist (2026-12-30)

Worker run had no device attached, so the physical rows below stay
pending per ADR-0078; the host-verifiable checks are marked with their
gate evidence.

| Check | Verdict | Evidence / reason |
| --- | --- | --- |
| Instant Stop mid-generation (Ask Vault + tape) | pass (host) | `AskVaultControllerTest.instantStopFlipsPhaseBeforeTheStreamEndsAndIgnoresLateTokens` + `TapeAskControllerTest.instantStopFlipsPhaseBeforeTheStreamEndsAndIgnoresLateTokens`: CountDownLatch-backed stop flips phase to Stopped synchronously, keeps partial text + citations in turns, ignores late tokens. Device row: tap Stop mid-answer — phase flips immediately, partial text stays. |
| Deadlock-safe LiteRT cancel (1,500 ms grace, deferred close) | pass (host) | `AndroidLiteRtSession.generateStream` defers `conversation.close()` to the daemon `essencia-litert-close` executor via `nativeFinished`/`deferClose`/`streamStarted`; `LiteRtEngineDriver`/`CoreAskVaultBackend` check `cancelFlag()` before engine work. Device row: Stop during prefill returns without an ANR/deadlock (logcat `EssenciaLiteRt`). |
| Open in Ask Vault handoff (full conversation seed) | pass (host) | `AskVaultControllerTest.seedFromTapeConversationCarriesTheHandoffAndEmptyResetsToIdle`: turns/capture source/anchor/`citedIndices=[1]`/Answered, follow-up inherits turns, empty handoff resets to Idle. Device row: ask a tape question, tap Open in Ask Vault — vault shows carried turns + draft, citation pill seeks. |
| Horizontal citation scroll (single-row rails) | pending (device) | Ask Vault sources + inspector citation rail are one horizontally scrolling row (no wrapping); verify pills scroll and tap-seek on device. |
| Search/Ask vocabulary expansion | pending (device) | Strings verified in source ("Ask anything in your library", "Find anything you've saved", "No results found", "Ask about this recording", dock placeholders); verify render + TalkBack labels on device. |

Pass 1.3 host gates all pass; the pending(device) rows above stay
pending until a device is attached.

### Pass 1.4 — quick visual check (2026-12-30)

| Check | Verdict | Evidence / reason |
| --- | --- | --- |
| Balanced 3-zone player (compact/full) | pass (host) | `VoiceMemoPlayerTest.balancedTransportOffsetCentersUntilEdgeZonesOverflow` (centering, wide-zone clamps, 360dp hour rollover, zero overlap); compact flag wired from the Ask tab. Device row: overview shows 2-row symmetric player; Ask tab shows the 1-row mini-player without interrupting playback. |
| Merged capsule + Clear + Ask Vault row | pending (device) | Single switcher row verified in source; verify no crowding at 360dp and handoff tap on device. |
| Full-bleed citation rails | pending (device) | `horizontalBleed` + inner padding in both rails; verify pills sweep to sheet/screen edges with no mid-word clip. |
| Soft elevated user bubble | pending (device) | `surfaceRaised` fill + soft hairline; verify Light/Dark/ExtraDark render. |
| Animated thinking label shimmer | pending (device) | Draw-phase `drawWithContent` shimmer beside the 3 dots; verify smooth sweep for both waiting states. |
| Desktop animated thinking + symmetric player | pending (device) | Desktop worker gates run; on-device/desktop-app visual check pending. |

### Pass 1.5 micro-polish — quick visual check (2026-12-30)

| Check | Verdict | Evidence / reason |
| --- | --- | --- |
| Edge-faded citation rails | pass (host) | `horizontalScrollEdgeFade` applied after bleed and before scroll on both rails; fade only while scrollable in that direction; draw-phase read only. Device row: scroll either rail — soft fade appears at overflowing edges and disappears at the ends. |
| Tighter player rhythm + flush compact play | pass (host) | Full mode rail `height(22.dp)` flush on a 36dp controls row; compact play box 26x36 `CenterStart`. Device row: overview player block feels tighter; Ask mini-player ▶ aligns with title/answer left axis. |
| Hoisted shared Overview \| Ask capsule + Clear \| Ask Vault separation | pending (device) | One capsule row above the tab branches; Clear/Ask Vault sm+divider; verify capsule spring on tab switch and that Clear is not mis-tapped while reaching for Ask Vault. |
| Soft on-sheet bubble + calm Clear parity | pending (device) | `textPrimary` @ 0.08 fill + 0.35 hairline on sheet; Ask Vault Clear matches inspector Clear pill. Verify Light/Dark/ExtraDark and TalkBack. |
