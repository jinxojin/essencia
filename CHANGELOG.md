# Changelog

All notable changes to Essencia Mobile are documented here. Entries match the annotated release tags pushed to GitHub Releases.

## [Unreleased]

### Features
- Search: wired `Database::search_tasks` through UniFFI (`CoreHandle::search_tasks`) into mobile `SearchScreen`, displaying matching active tasks under a `TASKS` card above `CAPTURES` using `ForYouScreen`'s shared `internal fun DueTaskRow` (live checkbox toggle + source-capture inspector tap).
- Local API (ADR-0105, Phases 1–3): strictly read-only local HTTP + MCP endpoint from the phone. Phase 1 — new headless `crates/essencia-local-api` on the already-locked hyper/http/hyper-util stack (zero new dependency crates): REST `GET /v1/{health,stats,captures,captures/{id},tasks,search,blobs/{hash}}` + MCP Streamable HTTP `POST /mcp` (JSON-RPC 2.0, six read-only tools `list_captures`/`get_capture`/`list_tasks`/`search`/`get_blob`/`get_stats`), constant-time bearer auth, Origin-refusal DNS-rebinding guard, blob serving gated on `Database::has_active_asset`, task search via `Database::search_tasks`. Phase 2 — UniFFI `LocalApiHandle` (`crates/essencia-mobile-ffi/src/local_api.rs`) + Android `localapi/` package (`LocalApiService` user-started foreground service default OFF, `LocalApiStore` Keystore-wrapped token, `LocalApiStateHolder`). Phase 3 — Settings > Local API page (exactly two cards: **Local API server** run toggle + Loopback/ADB vs LAN reach + port, **Access** generate/copy token + client-agnostic copyable MCP endpoint URL with Bearer header hint; per-client config recipes in `README.md`). MCP audit hardening pass: connection semaphore cap (32), 10 s header-read timeout (slowloris), method check before body read, nested-path 404s, clamped list/search limits, dynamic `405` Allow message — crate integration tests 19 → 27, all passing; `LocalApiStoreTest` 6/6. MCP `2026-07-28` cache metadata (`ttlMs: 300_000`, `cacheScope: "private"`) now emitted at the top level of both `server/discover` and `tools/list` (SEP-2549) for native OpenCode interop without `protocol: "legacy"`. Live-verified 2026-12-21 on Nothing Phone 3a over Tailscale: 7/7 REST+MCP checks passed and OpenCode v2.6.4 confirmed all six tools plus a live `get_stats` call.
- Inference (native llama): split decode vs. prefill/batch thread calibration. The Engine check benchmarks symmetric thread counts, then appends one empirical split candidate (best-decode × best-prefill) when those disagree, and split winners persist per model config as `Nd/Mp thread(s)` (`BenchConfig.threads_batch` with a decode-count fallback for pre-split installs). Generation loops hoist `LlamaBatch` across steps and skip the wasted final forward pass; the vision encoder and Whisper run on the batch count. Calibration threads through the FFI (`BenchOutcomeFfi.threadsBatch`, `ProcessCaptureRequestFfi.textThreadsBatch`) into per-capture processing. On-device verification pending.
- Inference (native llama): in-memory single-entry `SYSTEM_PROMPT` sequence-state snapshot caching (`state_seq_get` / `state_seq_set` with `LlamaStateSeqFlags::empty()` and `Arc<SeqState>`), preserving both KV cache and Qwen 3.5 recurrent GatedDeltaNet state across captures with fail-open fallback to full prefill and atomic cleanup on `unload_text_engine()`.
- Inference (native llama): invisible **disk tier** for the `SYSTEM_PROMPT` prefix cache — cold snapshots persist to `cacheDir/prefix_cache/<key>.bin` via the safe llama-cpp-2 0.1.161 file APIs (`state_seq_save_file` atomic tmp+rename, `state_seq_load_file` with strict token-equality verification), deterministic dual-seed FNV-1a key (schema `PREFIX_DISK_SCHEMA_V1` + binding version + model path/len/mtime + `gpu_layers` + `n_ctx` + exact prefix tokens), 2-file pruning, fail-open corrupt-file cleanup, and promotion back to RAM on hit. Survives process death and the RAM-only 120 s idle unload; separate `clearPrefixCache()` debug reset hook (DEBUG_CAPTURE `clear_cache` only); telemetry gains `prefix_cache_source` (`ram`/`disk`/`miss`). No UI, no new dependencies.
- Settings > Local Models: simplified to 4 cards (Stable llama.cpp, Experimental LiteRT-LM, Speech/Whisper, Vision projector) with automatic engine routing and UI polish; preset-card/pack sections removed (`LiteRtPresetCard`, `ModelPacksCard`, `ModelPresetsSection`, `ModelsScreen` deleted).
- Vision (mobile Lite): raised `MAX_IMAGE_SIDE` from `896` to `1344` (keeping the `896²` total pixel budget constant) for sharper tall 20:9 screenshots, and added deterministic `VisionGate::is_likely_false_discard()` rescue (URL marker / dense prose / scene-named content) to reduce false discards on Lite.
- Device bench: LiteRT-LM harness suite. `DebugCaptureService` resolves the engine through the single top-level `engineForModelFile(fileName)` routing helper (persisted engine config or the `model` extra: catalog GGUF id, `gemma4-e2b-experimental`, or an installed `.litertlm` name) and runs the experimental branch through a process-scoped `LiteRtEngineDriver` + `processAndApplyCaptureWithDriver` (`cacheDir/litert_cache`, process-scoped and warm across service restarts; released on `clear_cache`/engine switch/process kill; a missing bundle is an honest error result, never a silent downgrade). Result JSON gains `engine` (`llama.cpp`/`litert-lm`) + accurate `model`; LiteRT rows report null prefix timings + `"n/a"` source (telemetry reset before every case — no stale llama.cpp leakage; Stage 1 gate telemetry is read on both engines). Runner gains `--suite {llama,litert}` (`fixtures_litert.json`: five core semantic cases pinned to Gemma 4 E2B + a `force_stop_before` cold-reload case), an engine/model summary header, and None-safe `prefix_hit`/`prefix_src` scoreboard columns.
- Device bench: honest `stage2_attempts` + PID continuity logging. `DebugCaptureService` logs the case pid at start and per engine, so a "warm" case hitting the disk tier is distinguishable as an OS (LMKD) kill/restart (pid changed) vs an in-app unload bug (pid identical); result `timings` carries `stage2_attempts` on both engines and the scoreboard gains an `attempts` column (em dash when absent). Verified 2026-12-20 on Nothing Phone 3a (A059, Android 17): llama.cpp suite 7/7 — cold miss 13008 ms prefill → warm RAM 2265 ms in one pid 11429, post-force-stop disk restore 585 ms, pid changed 11429→14147 only on the runner's own force-stop — and LiteRT-LM (Gemma 4 E2B) 6/6 passing plus the honest missing-bundle negative (cold 54.7 s, warm 37.6 s, cold-reload 23.4 s).

### Bug Fixes
- Local API (`LocalApiService`): override `onTimeout(startId, fgsType)` for Android 15+'s 6-hour `dataSync` foreground-service limit — stops cleanly, posts a non-ongoing timeout notification, and preserves the timeout message across `onDestroy()` instead of faulting the process (omits unguarded `super.onTimeout` for clean `NewApi` lint below API 35).
- Inference (native llama): `extract_json_object` now stops at the balanced root closing brace instead of the first `}` — a string-aware depth scan (in-string/escape state, UTF-8-safe byte scan) ignores braces inside string values and drops Qwen 3.5's stray trailing `}}` token instead of poisoning `serde_json`; unbalanced JSON still returns `None` so the grammar-enforced retry fires. Verified 2026-12-21 on Nothing Phone 3a (A059, Android 17): both automated device sweeps re-run — llama.cpp 7/7 + LiteRT-LM 6/6 with every Stage 2 case `stage2_attempts=1` (wasted Attempt 2 retries eliminated; `unrelated_note_b` 8082→2286 ms, `disk_prefix_cold` 20240→14855 ms, `disk_prefix_warm_after_kill` 9748→4129 ms vs pre-fix `20261220-205040`).
- Inference & FFI: Stage 2 retry telemetry fidelity — a case that grammar-retries previously reported only the last engine call's tier/timings (the retry silently overwrote Attempt 1). `native_llama` now folds every text-run call into a reset-scoped `CAPTURE_TEXT_RUN` accumulator (prefill/decode summed via `saturating_add`, the first call's prefix tier preserved verbatim, latest token counts), read through the new `last_capture_text_run_telemetry()`; `last_text_run_telemetry()` keeps its single-call semantics. `PipelineTelemetry.stage2_attempts: u32` (0 short-circuit / 1 fast path / 2 grammar retry) is exposed as `DebugRunTelemetryFfi.stage2_attempts` on both engines. Verified live 2026-12-20: `unrelated_note_b` (attempts=2) reports summed timings with Attempt 1's `ram` tier preserved.
- Device bench: capture cases now run in a foreground `DebugCaptureService` (FIFO-serialized) instead of the broadcast receiver — inference never runs inside `onReceive`, so dense cold vision+LLM cases can no longer ANR the ~60 s `goAsync()` deadline; fixtures/results live under app-owned `files/debug_harness/` and transfer via `run-as` (no shell-owned `adb push` EACCES).
- Prefix cache: lazy `cacheDir/prefix_cache` creation — `native_llama` `create_dir_all`s the disk-tier dir on the first snapshot save (Phase-6 missing-dir test), and the Android call sites (`CaptureProcessor`, `DebugCaptureService`) `mkdirs()` before handing it over; the engine fallback/probe copy now points to "Settings > Local Models".

### Documentation & Tooling
- Automated headless `adb` capture harness (`tools/device_bench/`): debug-only `DebugCaptureReceiver` → `DebugCaptureService` (`android/app/src/debug/`), minimal read-only UniFFI telemetry hooks (`prefill_ms`, `decode_ms`, `prefix_cache_hit`, `prefix_cache_source`, Stage 1 verdict metadata), stdlib Python 3 runner with `--self-test` and Markdown scoreboard, 5 starter cases plus a force-stop disk-prefix persistence pair (`disk_prefix_cold` → `am force-stop` → `disk_prefix_warm_after_kill` asserting a disk-tier hit, faster prefill, and exact stage-2 output parity via new `force_stop_before` / `expect_match_output_case` support). Absent from release builds.
- Docs synced for the LiteRT-LM harness work: `tools/device_bench/README.md` + fixtures README, `docs/DEVICE_VERIFICATION.md`, `CONTRIBUTING.md`, and root `README.md` now cover `--suite litert` / `fixtures_litert.json`, the `engine`/`model` result metadata, the lazy `prefix_cache` dir, and the scoreboard `prefix_src` column.
- Added `CONTRIBUTING.md`, `CHANGELOG.md`, `SECURITY.md`, `rust-toolchain.toml`, and `.github/` issue and PR templates.
- Added a build-from-source Quickstart section to `README.md`, automated capture testing docs to `CONTRIBUTING.md` and `docs/DEVICE_VERIFICATION.md`, and refreshed `android/README.md`.

## [v0.3.1] — 2026-12-18

### Bug Fixes
- Inference (native llama): remove duplicate `sampler.accept()` call after `LlamaSampler::sample()` that double-fed grammar samplers and aborted with `GGML_ASSERT` / `SIGABRT`.
- Capture & Auto-Process: atomically claim the `AutoProcessQueue` head before native inference so a crash or OOM mid-inference cannot cause an infinite crash loop on reopen.
- Library Trash: refresh `trashedNotes` immediately in `CaptureProcessor.trashNote()` (via shared `trashCaptureAndRefresh()`) so the Trash pill count and list update without leaving and re-entering Library.
- Composer: gate both voice and text `AutoProcessQueue.enqueue()` calls in `ComposerContent` on `AutoProcessQueue.isEnabled(context)` (via `enqueueAutoProcessIfEnabled()`) so captures saved while auto-processing is disabled do not silently batch-queue.
- Models: create `modelsDir` and fall back to the nearest existing ancestor directory before reading `usableSpace` in `ModelsDiskProbe.availableStorageBytes()`, fixing false "Not enough free space" errors on fresh installs.

### Developer Experience & Docs
- Side-by-side dev builds: configure `applicationIdSuffix = ".debug"` (`dev.essencia.mobile.debug`, label **Essencia Dev**) with mirrored debug app shortcuts so local ADB builds install alongside signed releases without uninstalling or wiping data.
- Documentation: refresh `README.md`, `android/README.md`, and `AGENTS.md` for Prompt v8c, Lite/Standard model packs, current architecture, and side-by-side dev testing.

### Tests & Tooling
- CI & native inference: run `cargo test -p essencia-inference --features native-llama` in CI and add synthetic/real GGUF schema and prefill tests.
- Android unit tests: add regression tests for atomic queue claim/drain (`AutoProcessQueueTest`, `CaptureProcessorTest`), `trashCaptureAndRefresh`, `enqueueAutoProcessIfEnabled`, `ModelsDiskProbe.availableStorageBytes`, and debug shortcut parity (`ArchitectureRulesTest`).

## [v0.3.0] — 2026-12-18

### Features
- Inference: upgraded to Prompt v8b with pre/post hygiene and a two-stage vision-to-text gate that checks whether an image has useful content before extraction.

### Bug Fixes
- Release workflow: re-fetch the annotated tag ref so GitHub Releases keep the tag changelog.
- Inference: Prompt v8c tightens anti-bleed rules against copying example words, names, or times, and adds spoken-plan task extraction guidance.
- Inference: `voice_no_speech` now respects a kept useful image, preserving image-derived title, summary, tags, and tasks instead of overwriting them with the no-speech label; pure voice no-speech results clear tags and tasks.
- Inference (native llama): prefill chunks prompt tokens by `n_batch` and requests logits only on the final prompt token, fixing long-prompt prefill failures.
- FFI transport: resolve synced `audio_asset` files from `blob_dir` when the local recording path is missing, and dedupe extracted tasks against existing capture tasks (trimmed, case-insensitive) so reprocessing preserves user edits.

### Tests & Tooling
- Add a two-stage v8b benchmark harness with dual raw/pipeline scoring and updated prompt bench cases.
- Add tests for prefill `n_batch` chunking, Prompt v8c rules, useful-image voice no-speech handling, synced audio blob fallback, and capture task deduplication.

## [v0.2.3] — 2026-12-18

### Bug Fixes
- Settings & Local AI: preserve spaces/newlines while typing Extra instructions, keep Lite reasoning disabled via `ModelRegistry.isReasoningAllowed()`, clear engine-check toast on cancellation (`ModelsController`), refresh `benchSummary` and reasoning state on pack/slot switches, delete failed custom model imports, probe GGUF v2 headers with 64-bit layout, and unify `TRASH_LIST_LIMIT = 500u`.
- Voice & Media: synchronize `VoiceRecorder.start()`/`stop()`, stop `AudioRecord` before thread join, exit read loop on error and delete discarded/cancelled `.wav` recordings, guard corrupt `VoiceMemoPlayer` setup and un-prepared Play taps, clean temp captured images, and preserve cold shared URIs.
- Capture, Reminders & Widgets: lock `AutoProcessQueue` updates, route in-app toasts by foreground state with main-thread fallback, clear owned error state on toast dismiss, keep `candidateCount` through Volume-Down hold timeout, resolve `torchCameraId` before registering torch callback, sort For You buckets by parsed due datetime, move reminder notification IDs to the disjoint `10000` base, wrap boot/time receivers in `goAsync`, refresh widgets/reminders on task edits, and fix widget night-mode due tint resource IDs.
- Sync & Self-Updater: guard `AutoSync` peer lookup, tear down wedged LAN listener, share bg/schedule lock, interrupt sleeping LAN watcher across foreground/background bounces, persist background sync job across reboot, skip APK-less releases, scope cached APK filenames by SHA-256 prefix, refresh install permission on resume, surface installer failures cleanly, and surface `startupError` toasts.
- Navigation: update destination immediately in `TabSwipeState` to prevent dropped or misfired transitions.

### Refactors & Architecture
- Split `crates/essencia-mobile-ffi/src/lib.rs` into domain modules (`records`, `whisper_dlopen`, `inference`, `transport`) and prune dead `wanted_hashes` and `warm_processing_engine` UniFFI parameters.
- Extract `ModelsController` (moving disk probes onto `Dispatchers.IO`, removing `refreshTick`), `WorkspaceSession`, `TabSwipeContainer`, and `SettingsCapturePage` picker sheets; push Storage/Sync state down from `SetupScreen`.
- Wire `enableReasoning` through FFI and clean inline FQN imports.

### Tests & Tooling
- Add unit tests for `AudioInputSource` / `VoiceRecorder` error paths, `AudioPlaybackTransport` / `VoiceMemoPlayer`, `ModelDownloader` HTTP Range resume, `ArchitectureRulesTest`, and `ModelsController` cancellation.
- Require changelogs in annotated release tags and render them into GitHub Release notes via `.github/workflows/release.yml`.

## [v0.2.2] — 2026-12-16

- Keep `.part` files across transient `IOException` network failures so HTTP `Range` resume works.
- Cancel the owned cold-open transport on `ACTION_CANCEL` in `SyncService`.
- Switch Power-button voice assist (`ACTION_ASSIST`) to tap-to-talk (never hold-to-talk, ADR-0102).
- Land Prompt v7b and Advanced reasoning toggle (default OFF on mobile, disabled for Lite).
- Ship Prompt v6, 38-case strict benchmark, and bidirectional desktop/mobile parity lockstep rules.
- Honest Wi-Fi/relay pairing warning, `MulticastLock` during pair requests, and removal of production `!!` assertions.
