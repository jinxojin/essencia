# Changelog

All notable changes to Essencia Mobile are documented here. Entries match the annotated release tags pushed to GitHub Releases.

## [Unreleased]

### Features
- Inference (native llama): split decode vs. prefill/batch thread calibration. The Engine check benchmarks symmetric thread counts, then appends one empirical split candidate (best-decode × best-prefill) when those disagree, and split winners persist per model config as `Nd/Mp thread(s)` (`BenchConfig.threads_batch` with a decode-count fallback for pre-split installs). Generation loops hoist `LlamaBatch` across steps and skip the wasted final forward pass; the vision encoder and Whisper run on the batch count. Calibration threads through the FFI (`BenchOutcomeFfi.threadsBatch`, `ProcessCaptureRequestFfi.textThreadsBatch`) into per-capture processing. On-device verification pending.
- Inference (native llama): in-memory single-entry `SYSTEM_PROMPT` sequence-state snapshot caching (`state_seq_get` / `state_seq_set` with `LlamaStateSeqFlags::empty()` and `Arc<SeqState>`), preserving both KV cache and Qwen 3.5 recurrent GatedDeltaNet state across captures with fail-open fallback to full prefill and atomic cleanup on `unload_text_engine()`.
- Vision (mobile Lite): raised `MAX_IMAGE_SIDE` from `896` to `1344` (keeping the `896²` total pixel budget constant) for sharper tall 20:9 screenshots, and added deterministic `VisionGate::is_likely_false_discard()` rescue (URL marker / dense prose / scene-named content) to reduce false discards on Lite.

### Documentation & Tooling
- Automated headless `adb` capture harness (`tools/device_bench/`): debug-only `DebugCaptureReceiver` (`android/app/src/debug/`), minimal read-only UniFFI telemetry hooks (`prefill_ms`, `decode_ms`, `prefix_cache_hit`, Stage 1 verdict metadata), stdlib Python 3 runner with `--self-test` and Markdown scoreboard, and 5 starter cases. Absent from release builds.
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
