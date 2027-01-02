# TASKS.md — Essencia Mobile roadmap

Each milestone gates on `cargo fmt --check`, `cargo check`,
`cargo clippy -p essencia-core -p essencia-transport -p essencia-inference -p essencia-local-api -p essencia-mobile-ffi --all-targets -- -D warnings`, `cargo test`
(skip `--all-features` unless host Vulkan/OpenCL headers are present; Android adds `./gradlew lintDebug testDebugUnitTest`).

## Framework — ✅ adopted 2026-12-10 (`docs/PRINCIPLES.md`, ADR-0003)
- [x] Canonical name locked: **Essencia** (node: `essencia-node`); "Essentia"
  swept from living docs (accepted ADRs immutable, corrected via new ADRs).
- [x] Connectivity decision: P2P-first → self-hosted mailbox → relay opt-in
  (ADR-0003); same sealed framing on every leg.
- [x] Migration renumber: desktop `0005..0007` copied verbatim; sync is now
  `0008_sync_columns.sql` (one desktop-owned sequence — PRINCIPLES §4).
  Legacy pre-release DBs at v5 (sync-as-0005) upgrade via `store.rs` guard.
- [x] Atomic entity+event writes (`*_logged` store methods, engine rewired);
  paired-endpoint authentication in the iroh session (ADR-0003 §1).
- [x] iroh session hang fixed: reader tasks + channel (select-cancellation
  lost the `Done` frame) and one-batch-in-flight flow control.
- [x] Repo hygiene: `LICENSE`, `THIRD_PARTY_NOTICES.md`, CI (default + iroh),
  workspace MSRV aligned to desktop 1.94.
- [x] Desktop verdict received (HANDOFF D1–D12): D1 feature gates done
  (pure core builds `--no-default-features`); AI split resolved by
  ADR-0005 dual-stamp (implemented + tested); D10 answers verified and
  implemented (`created_label`/`priority` local-only, links +
  `collection_ids` + `trashed_at` in core payload, SQLx-version floor
  recognition in core migrate). Tag union-merge dropped (desktop D7).
- [ ] **Pre-M1 decisions remaining**: desktop 0005–0007 landing
  confirmed via the Phase A core adoption (§M4); capture relations
  sync-vs-derive still awaits a desktop ADR (D2); `audio_asset` core
  field landed (domain + store, desktop Phase B3 blob store);
  vault-key lifecycle: v1 storage + explicit revocation/recovery limits
  documented (ADR-0107, 2026-12-21; §6); v2 envelope ratified by
  ADR-0110 (2026-12-28), Step 2b-1 shipped the core ESSAKEY1 codec
  (`essencia_core::vault_envelope`) + the narrow FFI export/import/entropy
  functions, and Step 2b-2 shipped the Settings > Sync export/restore/
  rotate UI + onboarding restore entry (2026-12-28, §6.3), closing
  the recovery export/rotation UX item of ADR-0107 §6; the desktop
  mirror ran the shared golden vector the same day
  (`tests/vault_recovery_vectors.rs`, desktop Phase 6c — HANDOFF D12
  closed, ADR-0110 §5.6/§6.4). Only D2 (capture relations
  sync-vs-derive) stays open here, plus the MPL-2.0 `uniffi` license
  review (ADR-0100, closed 2026-12-15; §10).
- [x] Compose token generation from desktop `TOKENS.toml` — done
  (2026-12-21): `scripts/gen_tokens.py` (Python stdlib only; `--input` /
  `--output` / `--check` flags) generates `theme/GeneratedTokens.kt` from
  the desktop file; `Tokens.kt` delegates all canonical values and keeps
  the four mobile-only tokens (`highlightFill`/`highlightInk`/
  `greyStrong`/`widgetSurface`); `TokensParityTest` still verifies the
  delegated values against `TOKENS.toml`.
- [ ] `essencia-node` spec + dependency ADR (storage, retention, token
  provisioning) — separate from client work.

## M0 — Shared core — ✅ done (2026-12-09)
- [x] Cargo workspace: `crates/essencia-core`, GPL-3.0-or-later, `publish = false`.
- [x] UUIDv7 entity ids + 16-hex device ids.
- [x] HLC with `observe`/`tick`, fixed-width sortable encoding, clock-skew tests.
- [x] Domain records mirroring the desktop schema + normalized tags.
- [x] X25519 identity, vault key, ChaCha20-Poly1305 sealed envelopes with
  device/event AAD, BLAKE3 content hashing.
- [x] Append-only sealed event log, LWW conflict rule, tombstones.
- [x] `SyncEngine`: stamp local edits, seal into the log, page outbound
  batches, apply peer batches (dedupe → conflict rule → write), header stamps
  win over payload stamps.
- [x] Shared migrations `0001..0009` (copied byte-for-byte, incl.
  `0008_sync_columns.sql`; desktop adopted `0009_local_search_index.sql`
  2026-12-28, so all nine are shared).
- [x] `rusqlite` store with FTS5 search, tag rewrite, event paging, peer table.
- [x] `ESSA1:` QR pairing payload + human fingerprint.
- [x] UniFFI boundary; `cdylib` builds and Kotlin bindings generate (verified).
- [x] Test suites green (core unit, two-device convergence, desktop migration
  parity); clippy clean with `-D warnings`; release `cdylib` builds.
  (Counts intentionally not restated — see CI.)

## M1 — Android shell — ✅ done (2026-12-12; Vulkan A/B remains open under the processing item)
- [x] Install Android SDK + NDK, `cargo-ndk`, JDK 21 (user-local; no sudo);
  versions documented in `android/README.md`.
- [x] FFI `CoreHandle`: open DB, capture/task/collection/event save+list,
  FTS search, tombstone delete, outbound/apply batch JSON, paired devices
  (store list methods added; Kotlin bindings generation verified).
- [x] Gradle project (Kotlin 2.4.21, Compose BOM 2025.09.00, AGP 8.13.2,
  minSdk 31 / target 36); debug+release APKs assemble with
  `libessencia_core.so` (arm64-v8a + x86_64); lint + unit tests pass.
- [x] `cargo-ndk` + `uniffi-bindgen` Gradle tasks wiring `essencia-core`
  (generated bindings/jniLibs git-ignored, regenerated per build).
- [x] Single-activity Compose shell mirroring the desktop's monochrome design
  tokens and six-tab settings drill-down. ✅ Implemented through the
  desktop-IA adoption and refinement passes (ADR-0013–0018, 0028–0036;
  see the mobile-ui skill for current anatomy). (First-run activity exists with
  Keystore-wrapped persistent identity + on-disk DB; bottom-bar shell
  Capture/Trash/Settings + settings drill-down ✅ 2026-12-11 — sections
  Sync/Models/Storage/Trash/About; desktop six-tab parity still open.
  **Superseded 2026-12-11 by the desktop-IA adoption (ADR-0013):** tabs are
  now For You / Library / Search / Settings (Settings sections Appearance /
  Capture / Local Models / Sync / Storage / Local API / About), with Trash, Models, and
  Pairing as Settings sub-screens; the bottom bar is a floating rounded dock
  with equal-quarter tabs, overlaid pinned on the content and ignoring
  the keyboard (ADR-0015, superseding ADR-0014's in-flow/rise layout) —
  except while search is active on the Search tab, where the dock becomes
  the search input and rises with the keyboard (ADR-0016);
  Settings itself is a grouped menu with per-group drill-down
  detail pages. For You later became a capture-free home screen
  (pending hero / overdue / today's / upcoming tasks; ADR-0017,
  amended ADR-0069/0070 — EVENTS discarded). The scaffold's
  Essencia/device-id header and the per-tab title headers were then
  removed, Setup was renamed Settings, and Library's filter pills shrank
  to the compact form (ADR-0018).)
- [x] Capture entry points: share sheet (`ACTION_SEND` text/plain →
  note, singleTop + intent state) and Quick Settings `TileService`
  (opens compose; PendingIntent collapse on API 34+, legacy branch
  below with scoped lint ignore in `lint.xml`); in-app compose exists.
  `AccessibilityService.takeScreenshot()` (Android 11+) and the
  Essential Key remapper shipped under M2 (gesture combos opening the
  standalone composer activity, ADR-0038/0039; Nothing-style composer
  presentation ADR-0049–0065). Verified basics on a physical
  device 2026-12-11 (launch, persistence, scanner opens).
- [x] Foreground voice recorder (WAV) → event enqueue; no upload without a
  visible session. ✅ 2026-12-11: `VoiceRecorder` (16 kHz mono PCM16,
  RECORD_AUDIO gated in UI + recorder, red recording dot + timer),
  `Capture::voice` + `save_voice_note` FFI (desktop duration format);
  memos transcribe via the slice-4 speech path when processed.
- [ ] On-device capture processing (ADR-0008): `essencia-inference`
  crate (llama.cpp GGUF text/vision + whisper.cpp speech). Slice 1
  spike ✅ 2026-12-11: both engines proven on host (tiny GGUF
  generation+bench, tiny whisper JFK transcript) and Android arm64
  cross-compile (llama via `cargo ndk -P 31`, whisper via wrapper
  toolchain); combined static link impossible (duplicate ggml) →
  llama in bridge `.so` + whisper facade cdylib (ADR-0008 Spike
  outcome). Lite (= desktop Lite: Qwen3.5-0.8B + mmproj +
  Whisper base-q5_1) / Standard (Qwen3.5-2B + mmproj + Whisper small-q5_1)
  downloadable checksum-verified packs + custom GGUF/whisper import
  ✅ (slice 2: catalog/downloader/registry/Models screen, JVM-tested),
  manual per-capture Process applying results via the AI field group
  (`enrich_capture_ai` FFI) — pipeline/prompting/modes ported from
  desktop into `essencia-inference` + Process button working via the
  deterministic fallback. Slice 3 ✅ 2026-12-11: bridge `native`
  feature + Gradle `-P 31`/`GGML_CPU_ARM_ARCH`, registry model-path
  plumbing, `benchmark_text_model` FFI + persisted calibration,
  `NativeCpuGate`. Slice 5 ✅ 2026-12-11: mtmd vision proven on host
  (Lite 0.8B + mmproj describe test image; hashes verified) + Android
  builds. Slice 4 ✅ 2026-12-11: `essencia-whisper-ffi`
  facade cdylib + bridge dlopen (`CombinedBackend`), speech-model
  plumbing, Gradle wrapper-toolchain tasks (hidden visibility,
  packaged `libc++_shared.so`). Voice Process verified on-device
  ✅ 2026-12-11 (maintainer run). Automatic processing ✅ 2026-12-11
  (ADR-0010): captures auto-enqueue on completion (typed/voice/share),
  drain sequentially in the foreground from a persistent local queue,
  engine loads per process and unloads after; Models-screen opt-out
  switch; manual Process retained. Pre-warm ✅ 2026-12-11 (ADR-0011):
  single-entry resident caches (llama model + whisper context), warm
  on engagement (workspace ready/field focus/record), unload after
  120 s idle or tab dispose (idle unload disabled by the "Keep AI
  engine always on" toggle, ADR-0034); host spike proves
  warm→generate×2→unload. GPU spike ✅ 2026-12-15 (ADR-0101):
  Vulkan fails three ways on the Adreno 810 driver (device-lost +
  driver segfault in fault-info, then shader-link rejects);
  OpenCL completes the bench but loses to CPU (cool baseline
  prefill 69 / decode 10 tok/s). CPU stays shipped; GPU features
  remain opt-in plumbing. Follow-up panic-proof bench FFI ✅ 2026-12-28:
  `essencia_inference::panic_guard` names the panic payload,
  `BackendBench.panic_reason` carries it per candidate,
  `guard_inference_call` wraps the native engine entry points,
  `[profile.release] panic = "unwind"` stays pinned, and every bench
  candidate (the split-threading CPU row included) runs through
  `guard_candidate` in `benchmark_text_model`.
  Parity study: `docs/AI_PROCESSING.md`. Slices in the ADR.
- [x] Split decode/prefill threading ✅ 2026-12-20: engine check now
  calibrates decode vs. prefill/batch threads independently
  (`BenchConfig.threads_batch` + `effective_threads_batch()` fallback),
  appends one empirical split candidate (best-decode × best-prefill)
  when the symmetric CPU runs disagree, and labels split winners
  `{d}d/{p}p thread(s)`; generation loops hoist `LlamaBatch` and skip
  the wasted final forward pass; vision encoder + Whisper get the batch
  count (`max(threads_batch, threads)`); calibration persists per-config
  through the FFI (`BenchOutcomeFfi.threadsBatch`,
  `ProcessCaptureRequestFfi.textThreadsBatch`). Device attached
  2026-12-20: the full llama.cpp sweep (7/7, Nothing Phone 3a A059)
  verified the pipeline end-to-end that day; the engine-check
  split-candidate summary itself stays a manual finger check
  (DEVICE_VERIFICATION).
- [x] Lite vision resolution + Stage-1 discard guard ✅ 2026-12-20:
  `MAX_IMAGE_SIDE` 896→1344 (pixel budget stays 896²) so tall 20:9
  screenshots scale by the pixel cap (~599×1339) instead of being
  crushed to 401×896 — ~1.5× sharper text, identical ViT compute;
  deterministic `VisionGate::is_likely_false_discard()` rescue
  (URL marker / dense prose / scene-named content overrides a
  lockscreen/homescreen mislabel, desktop gate unchanged). On-device
  2026-12-20: both sweeps exercised the Stage-1 gate (lockscreen
  short-circuit `stage2_attempts=0`, LiteRT rows carry full
  `stage1_gate`); tall-screenshot sharpness stays a manual check.
- [x] Persistent identity: device secret + vault key AES-GCM-wrapped under
  Android Keystore key (`DeviceIdentityStore`), on-disk `essencia.db`;
  JVM-tested cipher round-trip/tamper/wrong-key. Lifecycle + v1 limits
  documented in ADR-0107; recovery export/rotation UX closed by
  ADR-0110 Step 2b (2026-12-28).
- [x] Privacy hardening (scaffold): `allowBackup=false`,
  `fullBackupContent` + `dataExtractionRules` exclude everything, no
  analytics SDKs. (Re-verify once real DB/keys exist in M1 proper.)
- [x] Review-before-commit inbox + recoverable 30-day trash. ✅ 2026-12-11:
  core trash/restore/list-trashed (USER-group `trashed_at`, search
  hides trashed), Trash screen with restore + confirmed permanent
  purge (tombstone stub). 30-day auto-purge + Empty trash button
  ✅ 2026-12-12 (ADR-0075): sweep at workspace open and Trash open,
  tombstone deletes logged for sync. Backup import ✅ same ADR:
  merge a `backup.json` through the peer-apply path (export was
  ADR-0036).
- [x] Collections UI ✅ 2026-12-12 (ADR-0079): Library filter pills,
  create/manage sheet (delete with confirm), inspector membership
  pills; smart collections listed only (derivation stays desktop-side).
  Capture paging ✅ same day (ADR-0076). Parity review ✅ 2026-12-21:
  workspace-wide live row counts (`collection_member_counts` FFI,
  manual = stored membership / smart = derived, trashed excluded),
  complete member browsing (paging stops when loaded members match
  the workspace count), per-kind empty-state guidance matching
  desktop copy; collection Share deferred (DESIGN_SYNC).
- [x] Named model presets ✅ 2026-12-12 (ADR-0081): create/rename/delete
  presets with empty-seeded text/speech/vision slots picked from
  installed customs/catalog models; single active-config pointer
  (pack or preset) with one-time migration from loose overrides;
  per-config bench with auto-run on activation; custom-model delete
  confirms and clears referencing slots.
- [x] Combined pack box + Manage imported files ✅ 2026-12-12
  (ADR-0082): Lite/Standard in one card — side-by-side "Use Lite" /
  "Use Standard" halves (greyed "… selected" when active), single
  chevron, ingredient models in two columns when expanded; Custom
  models list behind a "Manage imported files" toggle with count.
- [x] Local Models spacing density ✅ 2026-12-12 (ADR-0083, then named Local AI): page-wide
  tighter rhythm — cards pad `md`, inter-card gaps `md`, divider
  groups `sm`+hairline+`sm`, no `lg`/`xl` vertical spacing on the
  page; DESIGN_SYSTEM §5 + UI skill updated (global tokens unchanged).
- [x] Capture settings organisation + Engine configuration ✅
  2026-12-12 (ADR-0084): Capture page rebuilt as Accessibility
  status → Essential Key presses → Other capture methods →
  optional Nothing single-press section (Intelligence toolkit
  demoted to an explained optional alternative); Local Models gains
  an Engine configuration card (extra prompt instructions appended
  to the built-in prompt, context Auto/8,192/16,384, reply length,
  temperature, reset) plumbed prefs → FFI → pipeline; defaults =
  previous compiled-in behaviour.
- [x] Engine configuration advanced dropdown ✅ 2026-12-13
  (ADR-0085): the card collapses by default behind a chevron
  header (mono "Advanced", or "Customised" when values differ
  from defaults); controls unchanged when expanded.
- [x] Inspector parity ✅ 2026-12-13 (ADR-0086): extracted links
  (tap opens), tag-tap-to-search, linked tasks with toggle +
  tombstone delete (new core `delete_task`), derived
  smart-collection rows with live
  counts, and inline title/body edit via `set_capture_text` —
  all resolved whole-workspace by the new `inspector_context`
  FFI. Library smart filtering still future work.
- [x] Experimental inference engine selector ✅ 2026-12-19:
  llama.cpp (Stable, default — untouched) vs LiteRT-LM
  (Experimental) in Settings > Local Models; the Gemma 4 E2B
  `gemma-4-E2B-it.litertlm` bundle (pinned HF metadata,
  `models/litert/`) routes through the same pipeline stages via
  the UniFFI `ExternalLlmDriver` bridge (`LiteRtEngineDriver`,
  GPU→CPU fallback, whisper keeps audio); one-tap fallback back
  to Stable on missing model / init failure. Mobile-only
  (DESIGN_SYNC "Inference engine selector" row). Device verified
  ✅ 2026-12-20: LiteRT-LM sweep 6/6 pass on Nothing Phone 3a A059
  (Gemma 4 E2B cold 54.7 s → warm 37.6 s → cold-reload 23.4 s) plus
  the honest missing-bundle negative (`ok=false` error JSON) —
  `tools/device_bench/runs/20261220-202000/`.
- [x] Settings > Local Models 4-card simplification ✅ 2026-12-21:
  Stable llama.cpp / Experimental LiteRT-LM / Speech / Vision
  cards with automatic engine routing; preset-card, model-pack,
  and presets-section UI removed (`ModelsScreen` split into
  `SettingsLocalModelsPage` cards).
- [x] Invisible disk tier for the `SYSTEM_PROMPT` prefix cache
  ✅ 2026-12-21: RAM → `cacheDir/prefix_cache/<key>.bin` → cold
  miss, safe llama-cpp-2 file APIs, deterministic schema/version-keyed
  hash, atomic writes + 2-file pruning + fail-open corrupt cleanup,
  RAM-only idle unload preserves the snapshot, separate
  `clearPrefixCache()` debug hook, `prefix_cache_source` telemetry
  (docs/AI_PROCESSING.md §"SYSTEM_PROMPT prefix cache"). Device
  verified 2026-12-20 (7/7 llama sweep: post-force-stop
  `disk_prefix_warm_after_kill` restored from `disk` — 585 ms
  prefill vs the 10855 ms cold miss).
- [x] Stage 2 retry telemetry ✅ 2026-12-20: reset-scoped
  `CAPTURE_TEXT_RUN` accumulator (summed prefill/decode, Attempt-1
  prefix tier preserved), `PipelineTelemetry.stage2_attempts`
  (0/1/2) exposed via `DebugRunTelemetryFfi`, `attempts` scoreboard
  column, and PID continuity logging in `DebugCaptureService`
  (earlier `reddit_dark_warm` disk hit diagnosed as an OS LMKD kill,
  not an in-app bug — see `tools/device_bench/runs/20261220-205040/
  DIAGNOSIS.md`). Verified live on-device in both sweeps.
  2026-12-21 re-run after the `extract_json_object` balanced-brace
  fix (`287bfa3`): llama.cpp 7/7 + LiteRT-LM 6/6, every Stage 2 case
  `stage2_attempts=1` — wasted Attempt 2 retries eliminated
  (`unrelated_note_b` 8082→2286 ms, `disk_prefix_cold` 20240→14855 ms,
  `disk_prefix_warm_after_kill` 9748→4129 ms;
  `runs/20261221-114937` + `runs/20261221-115333`).
 - [x] LiteRT-LM debug harness suite ✅ 2026-12-20:
   `DebugCaptureService` routes through the single top-level
   `engineForModelFile(fileName)` (persisted config or `model` extra:
   catalog GGUF id / `gemma4-e2b-experimental` / installed `.litertlm`
   name) and runs the experimental branch via a process-scoped
   `LiteRtEngineDriver` + `processAndApplyCaptureWithDriver`
   (`cacheDir/litert_cache`; process-scoped — released on `clear_cache`, engine/bundle switch, or process kill (`am force-stop`), never on `onDestroy`;
   missing bundle = honest error JSON); result JSON gains `engine` +
   `model` (LiteRT rows: null prefix timings, `"n/a"` source, reset
   telemetry per case). Runner: `--suite {llama,litert}` with
   `fixtures/fixtures_litert.json` (5 core semantic cases pinned to
   Gemma 4 E2B + `force_stop_before` cold-reload case), engine/model
   summary header, None-safe `prefix_src` column; lazy
   `prefix_cache` dir creation (native `create_dir_all` + call-site
   `mkdirs()`). Docs synced (device-bench README/fixtures README,
   CHANGELOG, DEVICE_VERIFICATION, CONTRIBUTING, root README).
   Live LiteRT sweep ✅ 2026-12-20 (6/6 pass + honest
   missing-override negative; Gemma 4 E2B cold 54.7 s → warm 37.6 s →
   cold-reload 23.4 s).

## M2 — Capture accessibles — ✅ done (ADR-0012; per-change physical checks continue, see docs/DEVICE_VERIFICATION.md)
- [x] `AccessibilityService` (`canRequestFilterKeyEvents`, no window
  content) + pure gesture classifier (JVM-tested): Essential Key
  (scanCode 250) double→screenshot, triple→note, long→voice; volume-down
  double→screenshot, long→voice (single press untouched). ✅ 2026-12-11
- [x] Screenshot action (`takeScreenshot` → core `save_image_capture`
  blob → auto-process queue); haptic confirmation.
- [x] Capture notification (opt-in): Note/Voice/Screenshot actions.
- [x] Default assistant: VoiceInteractionService trio + ACTION_ASSIST;
  recognition honestly declines. Settings CAPTURE section hub.
- [x] Image share-sheet (SEND/SEND_MULTIPLE image/* → screenshot captures).
- [x] Single-press remap (system-reserved): freed via guided package-disable
  of the Nothing Essential Space packages (+ one-tap restore), gated on
  the handlers being verifiably freed (ADR-0012); per-gesture action
  assignment is configurable in Settings (ADR-0037/0038). In-app Shizuku
  automation deliberately not shipped.
- [x] On-device verification of a11y flows (enable service, key gestures,
  assistant selection) — maintainer phone, exercised repeatedly since
  2026-12-11; per-change physical checks (e.g. hold-to-talk key lift,
  ADR-0065) remain maintainer-side where adb cannot inject the events.

## M3 — Transport & pairing UI — ◐ in progress (ADR-0002, ADR-0003)
- [x] `essencia-transport` crate: `EventBatch`/`Ack` framing (length-prefixed
  JSON), ACK/cursor logic, two-device byte-pipe handoff tests.
- [x] `iroh` 1.6 role-symmetric session behind feature `iroh`, incl.
  paired-endpoint authentication and one-batch-in-flight flow control;
  two-endpoint in-process convergence test green.
- [x] Framed blob transfer on the P2P connection (`blobs.rs` state
  machines + gated blob phase in the iroh session; multi-chunk
  two-endpoint test green). `iroh-blobs` remains deferred (ADR-0002);
  caller-side blob sourcing (file ↔ exchange) lands with the shells.
- [x] Production LAN binding: `bind_endpoint_lan` via mDNS (`mdns-sd`,
  ADR-0004, feature `lan-discovery`); same-host two-endpoint discovery
  test green. `MemoryLookup` remains the lookup feed behind it.
- [x] ADR-0006 accepted, spike slice ✅: FFI transport surface — new
  `essencia-mobile-ffi` bridge crate proven end-to-end (both ABIs,
  debug+release, bindgen merges core+bridge metadata, `CoreHandle`
  Kotlin API unchanged apart from the loaded library name).
  `Workspace` extraction ✅ (core `workspace.rs`, `CoreHandle` wraps
  `Arc<Workspace>`; concurrent-save tested). Transport session on
  `&Workspace` ✅ (lock-per-op; save-during-session test). Endpoint
  secret ✅ (`bind_endpoint_lan` secret param; bridge
  generate/id-from-secret; bound-id == derived-id test).
  `TransportHandle` façade ✅ (blocking sync/cancel/status, blob-dir
  files, converge+cancel host tests). Android wiring ✅ (slice 6:
  endpoint secret in Keystore store, foreground SyncService with
  notification/Cancel/MulticastLock, Sync now button). File-backed
  blob sender ✅ (slice 7: reader-based streaming offers; bridge
  offers files without buffering). Remaining in M3: the real-device
  LAN gate (with §M4), `essencia-node`, battery/thermal validation.
  Slices in ADR.
- [x] Real phone↔desktop LAN/NAT test as go/no-go gate (ADR-0003 §5) —
  needs Android shell + hardware; same-host test is not sufficient proof.
  Desktop-readiness audit 2026-12-13: protocol machinery is in
  place both sides (desktop Phase A/B1/B2/B3/B4a committed: core
  adoption `--no-default-features`, migration 0008, atomic
  dual-write, `PeerSyncService` ingress/batches/blobs/cursors,
  ESSA1 pairing UI with vault-adoption gate; mobile transport
  convergence tests green). **Not yet pairable in the running
  apps:** (1) desktop app/UI does not yet bind/serve/dial a sync
  session — `bind_lan_endpoint`/`sync_with_peer_endpoint`/
  `serve_peer_once` + `peer_transport.rs` exist only in the
  desktop agent's uncommitted WIP, uncalled from app/UI;
  (2) human code transfer gap — desktop shows copyable ESSA1
  text but renders no QR (service `pairing_qr_svg` unused in UI)
  while mobile ingests scan-only and shows QR but no text;
  Mobile side of (2) fixed 2026-12-13 (ADR-0088: copyable code
  text + paste entry); desktop QR display + session wiring
  remain theirs. (3) desktop binary/tests don't link on this host (aws-lc
  symbol issue vs system libcrypto; `cargo check` passes);
  (4) vault bootstrap for the test needs a planned empty/fresh
  side (both workspaces currently non-empty with distinct
  vaults). Coordination items for the desktop team via §M4.
  **Resolution 2026-12-13:** real phone↔desktop pairing + sync
  convergence verified on the maintainer LAN (108 captures /
  37 tasks converged in both DBs); desktop session wiring shipped
  Phase B4b. Remaining gate residue: beyond-LAN reachability
  (relay opt-in) and re-verification per release build.
- [x] QR pairing ✅ (ADR-0007): show-our-QR (ESSA2 payload, ESSA1 decode retained, incl. stable
  node id) + camera scan via ZXing, fingerprint confirm before
  persisting, vault-adoption rule for empty devices, paired-device
  list + unpair (core `remove_paired_device`). Scanner/pairing UI
  exercised on the maintainer phone (ADR-0035 session); a real
  two-device pairing waits on the LAN gate below.
- [ ] Self-hosted `essencia-node` client (HTTPS mailbox, ADR-0003 §2) with
  offline outbox; pairing payload gains `vault_id` (pre-release ESSA1).
- [ ] Battery/thermal validation: sync session budget, no polling.
  *(2026-12-28: 41m 32s idle standby passed on Nothing Phone 3a — `0.180 mAh`,
  `Thermal Status: 0`, zero stuck wakelocks; see `docs/DEVICE_VERIFICATION.md`.
  25+ capture sustained LAN/N0 burst soak remains.)*

## M4 — Desktop interop — ◐ in progress (coordination with desktop team)
Coordination protocol: `docs/PRINCIPLES.md` §Coordination. Mobile lead does
not edit the desktop repo; items below record the desktop side's
landed phases (essencia-desktop commits, read-only observed) and what
remains. Full detail: `docs/DESKTOP_HANDOFF.md` (D1…D12).
- [x] Desktop adopting `essencia-core` (pure domain/HLC/crypto/sync
  parts) + `0008_sync_columns.sql`. ✅ Desktop Phase A (`2b378df`):
  `essencia-desktop` depends on `../essencia-mobile/crates/essencia-core`
  (`--no-default-features`) with shared sync vectors; 0005–0007 landed.
- [x] Desktop dual-write: entity + sealed event in one SQLx transaction
  (PRINCIPLES §4). ✅ Phase A3+B1 (`8ba76c0`). Media blob files to a
  shared content-addressed store ✅ Phase B3 (`a3701f4`, BLAKE3 store,
  hash-only wire sync, `audio_asset`).
- [x] Desktop ingress: apply `EventBatch` through the same `should_apply`,
  respecting AI field-group ownership (PRINCIPLES §5). ✅ Phase B2
  (`cae3ca0` PeerSyncService ingress, AI dual-stamp enrichment, D8
  tombstones) + Phase B4a (`2250e1e`) Settings Peer Sync UI, ESSA1
  pairing, paired devices.
- [x] ADR-0006 session entry points: desktop targets the Workspace-based
  signatures / pure `next_batch`/`handle_message`; wire format and
  golden vectors unaffected (recorded for the desktop maintainer).
- [x] Sync header damage closure (mobile, 2026-12-31):
  `essencia-core` rejects remote header stamps (`hlc`/`ai_hlc`)
  more than `MAX_REMOTE_HLC_DRIFT_MS` (24 h) ahead of the
  receiver wall clock — unlogged, clock unadvanced, surfaced
  per-event in `BatchOutcome::failed` while batch-mates apply —
  and opens + payload-validates stale Task/SpaceEvent/
  Collection/SyncPrefs events before the stale log append, so a
  tampered/wrong-vault stale event cannot poison its
  `event_id`. No wire-format/AAD/migration change
  (`docs/SYNC_PROTOCOL.md` §4–§5).
- [x] Desktop mirror of the sync header damage closure ✅ verified
  2027-01-01 against Desktop `46a14eb` / `f2f3d97` (see
  `docs/DESIGN_SYNC.md` HLC row): shared-core 24 h
  `MAX_REMOTE_HLC_DRIFT_MS` drift bound and pre-tx non-capture payload
  validation enforced receiver-side.
- [x] Desktop backup hardening mirror (mobile landed 2026-12-31,
  schema unchanged) ✅ verified 2027-01-01 against Desktop `46a14eb` /
  `f2f3d97` (see `docs/DESIGN_SYNC.md` backup row): `backup.json`
  written last atomically as commit marker, 64 MiB / 256 MiB import
  caps, and corrupt-blob hash-check + replacement.
- [ ] Domain mapping decisions remaining: capture relations
  (sync-vs-derive), extracted links and MCP-sourced rows in sync scope
  (desktop ADR). Trash↔tombstone is settled (Phase B2/D8).
- [ ] End-to-end test: phone capture → desktop AI tags → phone sees tags.
  LAN gate itself passed 2026-12-13 (pairing + sync convergence,
  §M3/ADR-0003 §5); the desktop-AI-tag round trip specifically
  still wants an explicit confirmation run.
- [x] Desktop mirror of vault-conflict choice (ADR-0090) ✅ desktop
  shipped merge + erase-and-pair 2026-12-15 (`bb8a10b`): desktop pairs
  with a phone holding a different vault and both sides have data, and
  offers merge (core `rewrap_vault` re-seals the desktop log to the
  phone vault) or erase-desktop/adopt-phone-vault. Mobile shipped the
  same choice 2026-12-13 (merge into peer vault + erase-phone) and
  reused it for the ADR-0110 restore flow 2026-12-28. Pairing payload
  v2 (ADR-0091) is committed desktop-side (`ESSA2:` codes, legacy
  `ESSA1:` still decodes); the earlier uncommitted-worktree and
  `aws-lc` link note no longer applies — the desktop tree is clean.
- [x] Design-sync register ✅ 2026-12-13 (ADR-0087):
  `docs/DESIGN_SYNC.md` classifies every area Same / Different
  form / Open gap / Deliberate divergence / Desktop- or
  mobile-only, with a pre-feature decision checklist; keep its
  rows updated in the same commit as cross-platform features.
- [x] **Local read-only HTTP + MCP endpoint (ADR-0105) Phases 1–3** ✅
  2026-12-21: `crates/essencia-local-api` (hyper, zero new deps) — REST
  `/v1/*` + MCP `POST /mcp` with six read-only tools (`list_captures`,
  `get_capture`, `list_tasks`, `search`, `get_blob`, `get_stats`), core
  `Database::search_tasks` + `Database::has_active_asset`, bearer-token
  auth; audit hardening pass (connection cap, header-read timeout,
  clamped limits, nested-path 404s) — 27 integration tests passing.
  Phase 2: UniFFI `LocalApiHandle` + Android `localapi/` foreground
  `LocalApiService` (default OFF) / `LocalApiStore` / `LocalApiStateHolder`
  (`LocalApiStoreTest` 6/6). Phase 3: Settings > Local API two-card page
  (`SettingsLocalApiPage.kt`). Live-verified 2026-12-21 on Nothing Phone
  3a over Tailscale: 7/7 REST+MCP checks; OpenCode v2.6.4 confirmed all
  six tools + live `get_stats`. Remaining: OpenCode `2026-07-28`
  tools/list descriptors need `ttlMs`/`cacheScope` annotations (client
  currently pinned to `protocol: "legacy"`) — resolved server-side
  (`b46fc5b`); the write-endpoint phase shipped as ADR-0106 below.
- [x] **Local API v2 — opt-in mutable scopes (ADR-0106)** ✅
  2026-12-21: `write`/`update`/`delete` scopes, all default OFF (default
  = byte-for-byte the v1 read-only contract). Shared mutation layer
  (`scopes.rs`/`mutate.rs`) enforces identically on REST + MCP: create
  capture/task/collection, tri-state `PatchField` PATCH updates,
  rename/restore, Trash + tombstone deletes (no purge); structured
  `scope_disabled` 403/`isError` denials; dynamic tool catalog
  (8 read tools default → 18 with all scopes); post-lock
  `MutationObserver` → debounced widget/reminder/AutoSync refresh;
  Settings > Local API Permissions toggles (server restarts on change).
  FFI: `LocalApiScopesFfi` / `LocalApiMutationObserver` /
  `start_with_scopes`. Zero new crates. Crate tests 27 → 34,
  `LocalApiStoreTest` 6 → 8. Live-verified 2026-12-21 on Nothing Phone
  3a (A059, Android 17) over wireless ADB: 12/12 executed checks
  (catalog 8→11→15→18→8, E2E write/update/delete/restore incl.
  `due_at: null` clear + tags patch, TASK_REMINDER arm/cancel, all
  scopes restored OFF, OpenCode connected); widget dumpsys (no
  appwidgets service in ROM) + desktop peer sync (Not paired) skipped.
- [x] **Post-v0.5.0 stabilization + structural splits (Passes 1–4)** ✅
  2026-12-21. Pass 1 (`1872c8b`): Local API v2 semantics/validation fixes
  (`collection_ids` replace-not-append + clear, strict chrono timestamp
  bounds rejecting `2026-02-31`/leap seconds, first-non-blank title
  fallback), serialized `LocalApiService` teardown, Local API stop before
  vault-adopt db wipe, STT driver threads on prefill cores, JNI panic
  guard, serialized gesture pre-warm, engine-check benchmark-gate reset,
  IO-dispatched models-dir usage label, queue drain off the main thread.
  Pass 2 (`4e33a53`): `LiteRtDriverHolder` dedup (CaptureProcessor + debug
  harness), `OpenableNames.openableDisplayName`, mcp/query boilerplate
  helpers + `spawn_blocking` blob MIME, dead `LocalApiSettings.enabled`
  removed, Local API page live `status.scopes` + LAN warning banner, R8
  keep audit verified via `:app:minifyReleaseWithR8`. Pass 3 (`c0ffd62`):
  `native_llama/{mod,cache,prefix_disk,vision,bench}.rs` split (28 tests
  intact), `postprocess.rs` out of `pipeline.rs`, `ClipboardCaptureController.kt`,
  `InspectorState.kt`. Pass 4 live wireless ADB on Nothing Phone 3a
  (A059, Android 17) at `c0ffd62`: llama.cpp 7/7 (`runs/20261221-152931`)
  + LiteRT-LM 6/6 (`runs/20261221-153721`) + Local API v2 re-verification
  9/9 + UI smoke, 0 app FATAL/ANR/token leaks — `docs/DEVICE_VERIFICATION.md`.
- [x] Desktop mirror of the 2026-12-31 mobile settings cleanup (speaker
  models picker + Tape page parity) ✅ closed 2027-01-02: Desktop
  `settings/tape.rs` already keeps the single `Local Models` jump, quiet
  no-models captions in `Your voice`, and non-self `Saved voices`
  (`sample.error` tint fixed to `tokens.error`). Desktop
  `settings/local_models.rs` adds `speaker_custom_summary`, groups
  `Installed` / `Available to download`, gates busy downloads, and keeps
  Delete/Remove strictly in Manage model files. See `docs/DESIGN_SYNC.md`.

- [x] Desktop migration-runner parity (mobile hardened 2026-12-31,
  stabilisation audit T1/S1) ✅ verified 2027-01-01 against Desktop
  `46a14eb` / `f2f3d97` (`docs/DESIGN_SYNC.md` schema/migrations row):
  Desktop sets `busy_timeout` 5000 ms beside WAL/`foreign_keys` and
  refuses newer schemas via `DbError::UnsupportedSchemaVersion`.

## Release — v1.0 blockers

- [ ] **Signing verification (ADR-0077)**: keystore generated and all
  four `ESSENCIA_*` secrets set 2026-12-15. First dry-run failed at
  `packageRelease` ("keystore password was incorrect", run
  49499800096 — GitHub-side store-password secret diverged from the
  locally-verified one). Secrets re-set 2026-12-15; dry-run
  `49550144884` then went **green** (`signed=true`): artifact
  signer `CN=Essencia, O=Essencia Project`, SHA-256
  `7d82e12f7ef9bf0a5501c06e8a3831a67ad79d6bdf2988d38bfb7a5b16532d43`,
  checksum verified, minified APK 15 MB. **v1.0.0 shipped
  2026-12-15** (tag `v1.0.0`, full release, versionCode 10000,
  asset signer verified against the fingerprint above).
  Signer-change reinstall walk done 2026-12-15 via adb
  (maintainer backup pre-exported; debug build uninstalled,
  v1.0.0 installed, Essential Key service restored/bound).
  Remaining on-device: backup import + desktop re-pair (Merge)
  + Q6 pack download.
- [x] CI dispatch versionCode bug fixed 2026-12-15 (`be8bf34`):
  the `v0.0.0-dev.N` fallback derived code 0 and died at Gradle
  configuration before any signing task ran.
- [x] **Model pack selection bench** ✅ 2026-12-15: expanded to a
  committed 35-case dataset (`scripts/prompt_bench_cases.json` +
  `scripts/prompt-bench.py`) across Q4_K_M / Q5_K_M / UD-Q5_K_XL /
  Artemis Q5_K_M / Q6_K / Q8_0 / VisionPsy2-850M/490M. Findings:
  prompt worked examples hijack high-fidelity quants (prompt v4
  rules-only + v5 voice rule, ADR-0098); precision saturates at
  Q6 (Q8 identical score/failures at +173 MB); VisionPsy2
  caption-style post-training loses task extraction (490M
  parse-fails outright). Lite adopted Q6_K (`68157e9`); Standard
  stays Q4_K_M pending a 2B bench.
- [x] **0.x patch-increment versioning (2026-12-15, maintainer
  scheme):** v1.0.0 shipped early (2026-12-15); iterations now stay
  on the 0.x line, third digit +1 per ship (`v0.1.1`, `v0.1.2`, …),
  until the maintainer calls 1.x ready. Workflow CODE = `10000 +
  MAJOR*10000 + MINOR*100 + PATCH` keeps codes ahead of the shipped
  v1.0.0/10000 (`0.1.1`→10101, `0.2.0`→10200, dispatch
  `0.1.0-dev.N`→10100) and puts the eventual 1.x line at 20000+.
- [x] **Version bump + first full release** ✅ 2026-12-15:
  0.1.0 → 1.0.0 (`43186b3`) and signed tag `v1.0.0` shipped as a
  full release (single-line updater path, ADR-0092 as amended);
  CI R8/minify/shrink green and asset signer verified. The
  release-APK smoke row in `docs/DEVICE_VERIFICATION.md` still
  wants its on-device capture/process/pair pass. Tag `v1.0.0` + the
  GitHub release (APK, sha256, notices asset) were removed 2027-01-01
  (maintainer decision): SemVer `1.0.0 > 0.x` made tag pickers and
  release-feed update checkers (Obtainium, IzzyOnDroid/F-Droid) read
  the abandoned 1.x experiment as newer than the 0.x line. Git history
  and the versionCode-10000 floor stand.
- [ ] Scope calls: `essencia-node` mailbox (build vs LAN-only claim).
- [x] MPL-2.0 `uniffi` review (ADR-0100) ✅ maintainer-approved
  2026-12-15: all nine `uniffi*` 0.33.0 crates are the only MPL in
  the graph, none carries Exhibit B, Larger-Work-under-GPL permitted
  via MPL §3.3 (operative clauses §3.1–§3.4; "§5.2" was a mislabel —
  §5.2 is patent-litigation termination). Notices file corrected to
  list the whole family; `THIRD_PARTY_NOTICES.md` now ships as a
  release asset (workflow + retro-attached to v1.0.0) with source
  notes in the release text, and About gained an "Open-source
  licenses" disclosure (notices + source links).
- [ ] Remaining formal device-verification rows
  (`docs/DEVICE_VERIFICATION.md` — most rows still unchecked;
  homescreen widgets section completed 2026-12-15).

- [x] **Desktop parity gap — capture-processing Stop** ✅ closed
  2026-12-27 (recorded in `docs/DESIGN_SYNC.md`, Converged): Desktop
  shipped the matching per-capture Stop in `essencia-desktop` `75c14c2`
  (Stop/Process gated by `ai_status`, cooperative cancellation, single
  guarded sync commit). Mobile carries the equivalent "Stop processing"
  in the Capture Inspector (queue dequeue + cooperative llama.cpp/LiteRT-LM
  cancel + write guard); both sides ship with v0.7.1.

## Future — parked ideas (not scheduled)

- [ ] **Meeting mode** (maintainer idea, 2026-12-12): **Phase 1
  Slices A+B+C implemented 2026-12-28** under ADR-0111
  (`docs/decisions/0111-meeting-mode-phase-1.md`; the desktop mirror
  ships without a separate ADR): streaming crash-safe recorder
  (foreground service, 5 s header flush), Library Meeting entry +
  recording sheet (pause/resume, `[MM:SS]` markers, single Execute
  Save, 5 s-armed Discard confirm), orphaned-draft recovery,
  Map-Reduce summary, inspector marker jump rows. Desktop mirror
  (Slice C): `MeetingRecorderOverlay` + Library Meeting entry,
  `StreamingWavFile`/`StreamingAudioRecorder`, chunked Whisper,
  `complete_structured_json` Map-Reduce mirror, clickable `[MM:SS]`
  seek chips, live AI progress + 200 ms reduced-motion poll. Slice D
  docs parity synced 2026-12-28 (`docs/DESIGN_SYNC.md` row +
  TASKS/COMPONENTS in both repos); automated gates recorded done for
  Slices A–C. On-device Slice D.3 smoke ran 2026-12-28 on the Nothing
  Phone 3a: install/launch, foreground service + notification + wake-lock
  scoping, pause/resume, markers, 60 s lock, Save + draft cleanup,
  processing progress, mid-run Stop, reprocess, and marker seek all pass.
  Live phone↔desktop iroh sync blocked (desktop peer unreachable).
  Evidence: `docs/DEVICE_VERIFICATION.md`. **Fast entry points
  (ADR-0111 addendum, 2026-12-28):** service-owned Stop-and-save +
  seeded start, QS Meeting tile, morphing 2x2 Meeting widget (idle
  Record pill; live Chronometer, marker count, Highlight/Pause/Stop),
  Essential Key `meeting` gesture (`CaptureAccessibles.ACTION_MEETING`),
  long-press `meeting` shortcut, one-shot autostart extra. Slice 5:
  Library `Meeting` filter pill + floating Record/Open-meeting button +
  "No meetings yet" empty state. Slice 6: Voice Composer Tape Mode
  pill with seeded handoff (`ACTION_START_SEEDED` + `handedOff` latch,
  zero lost words). Slice 7a (F2): persistent last-sync outcome readout
  in Settings > Sync. Slice 7b (desktop): clickable `Add marker` button,
  muted idle/paused pills, two-step Discard confirm for takes > 5 s.
  Automated tests, debug builds, and the Paparazzi golden gate pass for
  slices 1–7b. On-device second-pass smoke ran 2026-12-28: install and
  launch, F2 readout (fail + success), Library Meeting filter + floating
  Record, trampoline autostart + marker + Save, and the seeded composer
  handoff pass. Essential Key press, QS tile, widget placement, and
  meeting blob sync stay blocked or pending (evidence in
  `docs/DEVICE_VERIFICATION.md`). Phase 2 deferrals
  (ADR-0111): Flip-to-Record, mid-meeting photos, speaker diarization,
  live captions. **Tape Mode slices 1 + 3 (mobile, 2026-12-28;
  ADR-0111 §9):** slice 1 adds the marker-agnostic `TapeKind` classifier
  (fail-open to general) before Map, four Map/Reduce prompt variants on
  one `key_points` schema (legacy `decisions`/`key_decisions` parse as
  aliases), and pure marker emphasis through the per-chunk
  `Marked moments:` header (no raw `[MM:SS]` in Highlights, the summary
  body, or the multi-chunk Reduce input); slice 3 makes `tape` the
  canonical tag with legacy `meeting` read-compat in the bridge tag
  invariant, the badge count, and both display filters; user-facing copy
  rebrands to **Tape** (internal `Meeting*` IDs unchanged, so an upgrade
  keeps pending intents, widgets, and saved captures); markers are pure
  `[MM:SS]` chips (inline relabel editor removed, blank default labels);
  inspector stage line maps the slice-1 `classify` stage. Desktop copy
  and its tags still say "Meeting" — open gap recorded in
  `docs/DESIGN_SYNC.md` until Slice C mirrors it. Slice 1 parity
  nit-picks (2026-12-29): the default untitled tape title reads
  **Tape**, matching desktop `TAPE_CAPTURE_TITLE`; the dead
  `assemble_meeting_highlights` helper is removed and `dedupe_highlights`
  stays.
- [x] Transcript-fed Tape bench (2026-12-29): the debug harness tape
  suite runs on committed `tools/device_bench/fixtures/transcripts/
  tape_*.txt` transcripts instead of generated audio — `run_fixtures.py`
  forwards the `transcript` extra, `DebugCaptureService` resolves it
  under `fixtures/` + `fixtures/transcripts/` + the external dir, seeds
  it through the existing `enrichCaptureAi` export, and the pipeline
  reuses the stored transcript (`CapturePipelineInput.
  existing_transcript`, seeded from `capture.transcript` in
  `process_and_apply_inner`) so Whisper never runs; the meeting
  transcript exceeds the 4k-context single-chunk Map budget, so
  Map+Reduce both execute. The audio-bench scaffolding is deleted
  (`fetch_audio_fixtures.py`, `audio_manifest.json`, `tts_scripts/`,
  `fixtures_voice.json`, `fixtures_audio/` + the `.gitignore` line);
  `fixtures_tape.json` moves to `fixtures/fixtures_tape.json`
  (`timeout_s: 300`, all four TapeKind headings). Option A live 90 s
  Whisper chunking smoke gate documented in `docs/DEVICE_VERIFICATION.md`
  (pending — phone disconnected at write time).

## v0.8.1 — Symbol identity cleanup (files renamed 2026-12-31; symbols renamed 2027-01-02)

The Safe File & Asset Identity Rename handout renamed files/modules and
icons with zero behavioral change: `ic_brain*` → `ic_engine*` (Classic +
Dot Matrix drawables, the `scripts/gen_icons.py` grid, `UiIcon.Engine`),
`essencia-inference/src/meeting.rs` → `tape.rs`, the Kotlin files
(`MeetingRecorderSheet.kt` → `TapeRecorderSheet.kt`, `SetupScreen.kt` →
`SettingsScreen.kt`, `SettingsLocalAiPage.kt` →
`SettingsLocalModelsPage.kt`, `SettingsLocalAiEngineCheck.kt` →
`SettingsLocalModelsEngineCheck.kt`, `SettingsLocalAiFilesGroup.kt` →
`SettingsLocalModelsFilesGroup.kt`, `LocalAiPickerSheets.kt` →
`LocalModelsPickerSheets.kt`, `LocalAiRows.kt` → `LocalModelsRows.kt`,
`MeetingFilterTest.kt` → `TapeFilterTest.kt`,
`MeetingNotificationSpecTest.kt` → `TapeNotificationSpecTest.kt`), and
the shortcut/widget resources (`ic_shortcut_meeting*` →
`ic_shortcut_tape*`, `ic_widget_preview_meeting.png` →
`ic_widget_preview_tape.png`, `widget_meeting.xml` → `widget_tape.xml`,
`widget_meeting_info.xml` → `widget_tape_info.xml`,
`bg_widget_meeting_button.xml` → `bg_widget_tape_button.xml`,
`widget_meeting_mark*.xml` → `widget_tape_mark*.xml`,
`widget_meeting_stop*.xml` → `widget_tape_stop*.xml`).

The v0.8.1 symbol cleanup finished the safe internal renames with zero
behavior change: package `dev.essencia.mobile.setup` →
`dev.essencia.mobile.settings`, `SetupPage` → `SettingsPage`,
`SetupPage.LocalAi` → `SettingsPage.LocalModels`,
`SettingsLocalAiPage` → `SettingsLocalModelsPage` (and its private
host), `MeetingRecorderSheet` → `TapeRecorderSheet`, `MeetingFilterTest`
→ `TapeFilterTest`, `MeetingNotificationSpecTest` →
`TapeNotificationSpecTest`, `MEETING_TAG` → `LEGACY_MEETING_TAG` (still
`= "meeting"` for read-compat), `MEETING_SINGLE_PASS_CHARS` →
`TAPE_SINGLE_PASS_CHARS`, `MEETING_LONG_AUDIO_THRESHOLD_MS` →
`TAPE_LONG_AUDIO_THRESHOLD_MS`, `MEETING_CHUNK_OVERLAP_CHARS` →
`TAPE_CHUNK_OVERLAP_CHARS`, `MEETING_TIMESTAMP_INTERVAL_MS` →
`TAPE_TIMESTAMP_INTERVAL_MS`, and `CapturePipelineInput.is_meeting` →
`is_tape`.

Intentionally untouched (must stay stable):
- Frozen prompts in `crates/essencia-inference/src/prompt.rs`
  (`MEETING_MAP_PROMPT`, `MEETING_REDUCE_PROMPT`, and schemas).
- `EntityKind::SpaceEvent` wire format in `crates/essencia-core/`.
- `TapeKind::Meeting` (valid Tape kind) and bench fixtures
  (`meeting_01..08_*.txt`, `tape_meeting.txt`, `tape_meeting.json`,
  `scripts/bench_out/`).
- Android upgrade-safe identifiers: `MeetingTileService`,
  `MeetingWidgetProvider`, `MeetingRecorderService`, the
  `meeting_recording` notification channel ID,
  `android:shortcutId="meeting"`, `SHORTCUT_MEETING`, `MODE_MEETING`,
  `ACTION_MEETING`, SharedPreferences and DB keys, `"meeting"`
  read-compat tag matching, `shortcut_meeting_*` / `widget_meeting_*`
  string names, and `widget_meeting_*` widget view IDs.

### v0.8.1 — Perf follow-up: tab-switch jank (Gate B C4, 2027-01-01)

C4 failed the 2027-01-01 connected-device pass (33–47% janky vs the 20%
cap, reproducible across cold/warm/force-stop/settled runs; last green
2026-12-26 at `ea46d41`). The 5-minute triage isolated the jank per tab
with `dumpsys gfxinfo framestats` around each `adb-smoke.sh` tap
(38% Library / 83% Settings / 17% For You): the Library re-tap is clean
(1 frame, 9 ms); the spikes are the **first composition** of the
Settings tab (132/140 ms frames) and the For You tab (99/87 ms frames),
CPU-side (GPU 3–9 ms). No StrictMode/disk/SQLite main-thread violations
in logcat during the switches, and every new setup code path since
`ea46d41` (`SettingsTapePage`, `VaultKeyBackup`, `SettingsSyncPage`)
runs on `Dispatchers.IO` — so this is debug-Compose first-composition
cost on the ~60-item vault (7–11 frames per switch), not an I/O
regression, and no tuning was applied (per the release-gate handout).

**v0.8.1 update (2027-01-02):** first-composition work cut without new
deps or visual changes: `SettingsScreen.kt` scopes Capture/LocalAi Binder
IPC and prefs off the root page, moves `isEssentialKeyServiceEnabled` to
`Dispatchers.IO`, deduplicates `measureDeviceStorage`, and memoizes root
values; `ForYouData.kt` / `ForYouScreen.kt` hoist `ISO_OFFSET_REGEX`,
replace 9 passes with single-pass `computeForYouPartitions`, pass
precomputed `isOverdue`/`dueLabel` into `DueTaskRow`, and defer
unchecked row safety effects. Re-measure Gate B C4 when Phone 3a is
connected. Evidence: `docs/DEVICE_VERIFICATION.md` Results log,
2027-01-01 (`8bef0e2` row).

### v0.8.1 — Pre-existing observations from the telemetry device pass (2027-01-02)

- [x] **Diarized non-speech speaker-label gate:** ✅ fixed 2027-01-02 on
  both Mobile (`CaptureProcessor.kt` + `pipeline.rs`) and Desktop
  (`src/services/ai.rs`). Both shells short-circuit bracket-only Whisper
  segments before `sherpa-onnx` diarization and strip leading
  `[MM:SS]`/`[H:MM:SS]` + `<SpeakerLabel>:` prefixes only when a
  timestamp bracket leads the line (`"Note: [draft]"` stays speech).
- [x] **Android Share-sheet in-memory Library refresh + auto-process:**
  ✅ fixed 2027-01-02 in `CaptureProcessor.kt` (`dispatchPendingSharedText`
  / `dispatchPendingSharedBatch`): consumes pending share state
  synchronously before launching save → `refreshNotes()` → `AutoSync` →
  `maybeAutoProcess()` on the processor scope so recomposition cannot
  cancel the pipeline mid-flight. Regression-tested in
  `CaptureProcessorTest.kt`.

### v0.8.1 — Batch 1 Tape QoL parity (2027-01-02)

- [x] **Playback speed (`1x` / `1.25x` / `1.5x` / `2x`):**
  `VoiceMemoPlayer.kt` speed pill, paused-state `MediaPlayer` guard,
  OEM refusal fallback, per-capture reset, and `VoiceMemoPlayerTest.kt`.
- [x] **Tap timestamped transcript turns to seek:**
  `TranscriptTurns.kt` parser + active turn Essential Yellow left-rail
  highlight in `CaptureInspector.kt` + `TranscriptTurnsTest.kt`.
- [x] **Single-capture `.srt` / `.txt` export:**
  `ShareExportModel.kt` + `ShareCapture.kt` monospace preview,
  availability-gated `SRT` tile, Share/Save wiring, and
  `ShareCaptureTest.kt`.
- [x] **Import external audio as Tape:**
  `capture/AudioImporter.kt` (RIFF/WAVE + `MediaExtractor`/`MediaCodec`,
  256 MiB cap), `ACTION_SEND` `audio/*` consume-once + cancellation-safe
  `dispatchPendingSharedAudio`, Library Tape `Import audio` picker, and
  `AudioImporterTest.kt`.
- [ ] **Phone 3a Flip-to-Record & `GlyphService` spike (WS5):**
  `adb devices -l` was empty during Batch 1. Static audit complete;
  re-run the read-only ADB checks once a Phone 3a is connected.

### v0.8.1 — Batch 4 Voice ID & tape segment sync (2027-01-02)

- [x] **Core Voice ID & `tape_segments` bidirectional sync (ADR-0114):**
  Zero-migration `("collection", "speaker_profile:<id>")` log encoding,
  `Capture.tape_segments` in the AI dual-stamp group (`None` preserves
  local turns, `Some(vec![])` clears), convergent `is_self` winner rule
  (`incoming_wins_self_slot`), tombstone voiceprint zeroing, FK-safe
  out-of-order segment apply, stamped engine methods, FFI routing, and
  regenerated `sync-vectors-v1.json`.
- [x] **Docs & parity register:** ADR-0114, Desktop ADR-0014,
  `docs/decisions/README.md`, `docs/SYNC_PROTOCOL.md`, and
  `docs/DESIGN_SYNC.md` (retired device-local Voice ID note; logged
  Desktop PR #25/#27 mirrors `4a05307`).
- [x] **Mobile `iroh_transport.rs` receiver `stats.blob_failed`:**
  Increments `stats.blob_failed` on inbound `BlobAck { ok: false }`
  (`rejected_blobs_send_negative_ack_and_count_blob_failed`) and fixes
  `BlobWant` ordering relative to `BatchesDone` (`a030154`).
- [x] **Rebase onto merged PRs #35–#37:**
  Rebased Batch 4 onto `5fef71d` (`bd8d996`, `a6f8cb4`) with zero
  regressions.
- [x] **Desktop PR #37 mirror & poison-event isolation pinning (`5bde4e0`):**
  Mirrored concurrent dual-ALPN `serve_loop` (`src/app/lan_listener.rs`),
  admission caps (`MAX_PENDING_HANDSHAKES = 4`,
  `MAX_CONCURRENT_SESSIONS = 4`, `MAX_SESSIONS_PER_PEER = 2`),
  `DIAL_TIMEOUT`, post-auth permit swap, serialized outcome delivery,
  2 s shutdown drain-abort, `BlobWant` ordering fix, and poison-event
  isolation tests.
- [x] **CI notices check wiring:**
  Added `scripts/check-notices.py --self-test` and
  `scripts/check-notices.py` to `.github/workflows/ci.yml`.
- [x] **Close `DESIGN_SYNC.md` parity rows:**
  Closed poison-event isolation (row 3), PR #27 (`stats.blob_failed`
  and `BlobWant` ordering), and PR #37 (transport concurrency and
  admission caps).
- [x] **Batch 4b — `speaker_profiles` & `tape_segments` v1 backup parity:**
  Added `#[serde(default)]` `speaker_profiles` (compact `embedding_b64`,
  accepting legacy `embedding_blob`) and `tape_segments` to `backup.json`
  v1, pre-write validation, restore-before-captures FK order, legacy
  backup segment preservation, FFI/Android Storage voice counts, and
  cross-platform round-trip tests.
