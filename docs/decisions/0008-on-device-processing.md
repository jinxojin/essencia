# ADR-0008: On-device capture processing — model packs, custom import, manual trigger

- **Status:** Accepted; slice-1 native spike ✅ done 2026-12-11 (see
  Spike outcome) — per-engine runtimes proven on host and Android
  arm64; combined deployment is two shared libraries (below)
- **Date:** 2026-12-11
- **Scope:** Essencia Mobile processing captures on-device (text
  summary/tags, voice transcription, image captioning), the two
  preset model packs (Fast/Quality), custom model import, and the
  trigger model. Amends PRINCIPLES §12's "phone-side inference is
  optional seasoning" — it is now a designed capability, still never
  a prerequisite: capture never waits on it, and the desktop remains
  the primary AI when paired.

## Context

The reference fork `X0D4N/Open-Essential` demonstrated a Kotlin/Compose
shell with C++ NDK llama.cpp/whisper.cpp doing on-phone inference —
and ADR-0001 rejected *forking it* partly because ~928 MB of bundled
CPU inference is a heavy thing to ship inside the APK. The user now
explicitly wants the capability with a model-selection UX:

- tasks: text summary+tags, voice transcription, image captioning;
- two preset packages (**Fast** vs **Quality**), delivered as optional
  downloads (not baked into the APK);
- **custom import** of the user's own model files (GGUF for
  text/vision, whisper.cpp `.bin` for speech);
- **manual per-capture trigger** only.

Constraints: PRINCIPLES §12 (capture instant, never blocked by AI);
battery honesty (foreground, user-started, cancellable-ish);
GPL-3.0 with license-clean model choices; runtime behavior can only
be verified on a real phone (compile/JVM tests headlessly); the
existing dual-stamp AI field group (ADR-0005) already defines how AI
results merge — on-device results must use it, not invent a new path.

## Decision

**1. Inference lives in a new crate, `essencia-inference`, beside the
core — never inside it.** `essencia-core` stays pure and
desktop-adoptable (`--no-default-features` builds zero ML code).
The bridge crate exposes it to Kotlin over UniFFI as plain data
(strings in/out), same discipline as `CoreHandle`. Runtimes:
llama.cpp for GGUF text (and vision via its multimodal support) and
whisper.cpp for speech, through their Rust bindings
(`llama-cpp-2`, `whisper-rs`) behind Cargo features. **Spike gate:**
the bindings must cross-compile for `aarch64-linux-android` under
cargo-ndk and load a tiny test model on host before any UI lands;
if that fails, this ADR is revised (fallback: Kotlin/NDK CMake
vendoring à la the reference fork) rather than forcing it.
**Backend strategy (researched 2026-12-11 — PocketPal cross-engine
lab benchmarks, MLC studies):** CPU (ARMv8.2 dotprod kernels) is the
universal baseline and is genuinely fast at decode, which is
memory-bandwidth-bound (PocketPal lab, Snapdragon 8 Elite Gen 5,
Qwen3-1.7B Q4: CPU 35.6 tok/s decode vs GPU 27.1). GPU (Vulkan/
OpenCL) mainly wins prefill (~2x there; Mali prefill poor, Adreno
Vulkan driver overhead ~6ms/dispatch historically). NPU (Hexagon
via llama.cpp's backend / Qualcomm GenieX / LiteRT accelerators)
shows ~10x prefill in lab numbers (2514 tok/s prefill) but needs
per-chip compiled models and is Snapdragon-only in practice. The
spike therefore measures CPU vs GPU (and Hexagon if the pinned
llama.cpp exposes it) on the maintainer's real device and selects
per-device with CPU fallback — no backend is assumed.

**2. Results flow through the existing AI field group.** Text/vision/
speech processors return plain fields; the bridge applies them via a
new FFI `enrich_capture_ai` wrapping `SyncEngine::enrich_capture`
(summary, transcript, image_caption, ai_status — AI group,
`ai_hlc`/`ai_device` = this phone). Tags are USER-group (ADR-0005),
so LLM tags are applied through the normal `save_capture` path
(engine preserves newer AI fields). Phone AI and desktop AI then
merge/sync identically — the phone is just another AI-group writer.

**3. Model packs are a catalog, not APK contents — Lite mirrors the
desktop.** Two packs (catalog v2, `ModelCatalog.kt`):
**Lite** = desktop Lite preset verbatim (Qwen 3.5 0.8B Q4_K_M +
fp16 mmproj projector + Whisper base Q5_1, ~797 MB), so the same
artifacts serve both platforms; **Standard** = Qwen 3.5 2B Q4_K_M +
its fp16 projector + Whisper small Q5_1 (~2.14 GB; one step up in
transcription accuracy over Lite's Whisper base, still quantized).
Exact
URLs/sizes/SHA-256/licenses come from each model's Hugging Face API
record at catalog build time (all Apache-2.0 text/vision, MIT
whisper; the ambiguous-license Qwen2.5-3B was rejected for this
reason). Choosing a pack downloads each file over HTTPS to
`filesDir/models/`, streamed to a temp file, verified (size +
SHA-256) before atomic rename into place; mismatch deletes the
download and reports honestly. No model bytes are redistributed
inside our APK or releases by us; the app fetches them from the
model's public host at user request.

**4. Custom import is a local file copy with validation.** SAF
document picker → stream-copy into `filesDir/models/custom/` →
validate by magic bytes (`GGUF` header; whisper `ggml` header) and
non-trivial size → register in the model registry (plain prefs,
mirroring the identity-store pattern; model *files* are not secret,
but live outside backup rules either way). A custom GGUF is
selectable for text/vision tasks, a custom `.bin` for speech;
mismatched task/format pairings are refused at selection time.
Copies are bounded: a provider-declared size over the free-space cap
(plus an 8 GiB backstop) is rejected before the target opens, the
stream copy enforces the same cap (`writeHeaderAndCopy`), and any
partial copy is removed on failure or cancellation. Speaker `.onnx`
and LiteRT-LM `.litertlm` imports use the same bounded copy.

**5. Trigger is manual, per capture, foreground.** Each capture row
gets a Process action (by kind: note → text, voice → transcribe
then optionally text-process, image → caption). Processing runs on
a worker thread with an honest in-list progress state; capture and
the rest of the UI never block. Cancellation is cooperative at
chunk boundaries where the runtime allows; a blocking native call
may run to completion with its result discarded — stated in UI
copy, not hidden. Nothing processes in background, on a timer, or
on capture automatically (a future opt-in auto-queue would need its
own ADR against PRINCIPLES §7).

**6. Calibration after download ("Check the engine").** When a pack
finishes downloading (and on demand from Models), the app benchmarks
every backend the device exposes: load, timed prefill/decode probes,
peak RSS, and correctness probes (a text answer that must contain
expected content; a vision probe image whose printed text must be
read back). Backends that fail correctness are disqualified no
matter their speed (mobile GPU drivers have shipped silently wrong
results). The winning `BenchConfig` (backend, threads, GPU layers,
summary) persists per model file in the registry; processing uses
it with CPU fallback on any load failure, and re-runs when the
model or app version changes. The selection policy lives in
`essencia-inference::bench` (tested headlessly); timed runs land
with the native spike.

**7. WAV in, transcript out.** The voice recorder contract is
16 kHz mono PCM16 WAV; the speech processor additionally accepts
stereo/float WAV by downmixing/resampling internally (no new crate:
a small reader in `essencia-inference`). Transcripts land via the
AI-group path (§2); audio blobs themselves remain files referenced
by `audio_asset` (ADR-0006 slice 7 streaming).

## Consequences

- **Positive:** full offline AI value with zero APK bloat and no
  model redistribution; user choice preserved (presets + BYO models);
  desktop/phone AI results are interchangeable through ADR-0005;
  core purity and CI disk budget protected by feature gates +
  arm64-only Android CI.
- **Negative / accepted:** two heavyweight native runtimes to build,
  pin, and track (notices + upgrade discipline); first-run downloads
  are hundreds of MB–GB (user-initiated, Wi-Fi warning copy needed);
  vision via llama.cpp multimodal is the least mature path and is
  spike-gated separately — if it fails, vision presets drop out and
  custom GGUF vision remains best-effort documented; on-device
  runtime behavior is verifiable only on real hardware (the
  maintainer's phone becomes the test device for slices 3+).
- **Rejected:** bundling models in the APK (the ADR-0001 objection —
  size + redistribution); Kotlin/NDK CMake vendoring as plan A
  (duplicate build system, JNI by hand — kept as spike fallback);
  ONNX Runtime (second runtime family, user did not select it);
  auto/background processing (battery + §12 capture-instant rules);
  sending captures to any cloud inference (privacy identity).

## Reference study: X0D4N/Open-Essential (MIT, reference only)

Studied 2026-12-11 (`docs/X0D4N_REFERENCE.md`; clone kept outside this
repo, no code copied). Its Kotlin/JNI/CMake implementation confirms
the spike approach is viable on Android (pinned llama.cpp `v1.0.0` +
whisper.cpp `v1.9.5`, static/hidden-visibility arm64 builds, mtmd
vision) and contributes patterns adopted here as our own Rust/Kotlin:
GBNF-constrained JSON (native-slice decision), hand-rendered Qwen
ChatML with empty-think prefill (`prompt::build_chat_prompt`),
parse-retry-once (adopted in the pipeline), image scaling policy
(768/1280 — bridge slice), mutually exclusive engines + threads
clamp (native backend design), CPU feature gate + engine self-test
(screen slice), resumable downloads (adopted in `ModelDownloader`).
Deliberately not adopted: auto-processing on capture (manual here),
its richer notes schema/embeddings (desktop schema is our contract),
exact-catalog-only import (ours accepts any valid GGUF/whisper file).

## Spike outcome (2026-12-11, slice 1 ✅)

Pins: `llama-cpp-2`/`llama-cpp-sys-2` 0.1.161 (MIT OR Apache-2.0;
`default-features = false`, features `common` + `android-static-stdcxx`
— no OpenMP), `whisper-rs` 0.16.0 / `whisper-rs-sys` 0.15.0 (Unlicense).
Both behind Cargo features in `essencia-inference`
(`native-llama`/`native-whisper`/`native`); default builds link no ML
code. Notices in `THIRD_PARTY_NOTICES.md`.

- **Host llama ✅:** tiny GGUF (stories15M) loads and generates
  (`native_llama::generate_measured`); bench harness measures
  prefill/decode/TTFT/RSS per thread count (host: 1T 3154/533 tok/s,
  2T 6308/914, 4T 10250/1280 — tiny model, numbers only meaningful
  relatively). The correctness probe needs an *instruction* model; a
  base model honestly yields no winner (`choose_config` → `None`).
  Finding: llama.cpp 0.1.x's `LlamaBatch::add_sequence` always starts
  at position 0 — generation steps must use `add(token, pos, …)` with
  `pos = prompt_len + i`, or decode fails on KV-cache continuity.
- **Host whisper ✅:** tiny model transcribes the JFK sample exactly
  (`native_whisper::transcribe_wav_file` over the pure `wav` reader).
- **Android arm64 llama ✅:** `cargo ndk -t arm64-v8a -P 31 build
  -p essencia-inference --features native-llama`. `-P 31` is required:
  cargo-ndk's default platform 21 makes the `cc` crate inject
  `--target=aarch64-linux-android21`, under which current llama.cpp
  fails (`posix_madvise` needs API ≥ 23; our minSdk is 31 anyway).
  Gradle's cargo-ndk tasks must gain `-P 31` when the bridge wires the
  feature (slice 3). `GGML_CPU_ARM_ARCH` env is honored by the sys
  build (`armv8.2-a+dotprod+fp16` opt-in; needs the runtime CPU gate
  before enabling — slice 3).
- **Android arm64 whisper ✅ (with wrapper):** whisper-rs-sys has no
  Android handling; it forwards `CMAKE_*` env only, and the NDK legacy
  toolchain defaults `ANDROID_ABI` to armeabi-v7a. Fix without
  patching upstream: `crates/essencia-inference/whisper-android.toolchain.cmake`
  presets `ANDROID_ABI=arm64-v8a` + `ANDROID_PLATFORM=android-31` and
  includes the NDK toolchain; pass via `CMAKE_TOOLCHAIN_FILE`.
- **Combined static link ❌ (key finding):** building both features
  into one binary fails with duplicate `ggml_*` symbols — each sys
  crate bundles its own ggml copy. `-fvisibility=hidden` (the X0D4N
  trick) does **not** help a static link (lld still errors); it only
  scopes symbols inside a shared library. **Deployment decision:**
  llama links statically into the bridge `.so` (hidden visibility);
  whisper ships as a separate small cdylib facade (extern "C"
  transcribe entry) loaded `RTLD_LOCAL` by the bridge — mirroring the
  reference's two-library layout. The facade crate + dlopen wiring is
  slice 3/4 work, not spike scope.
- **GPU/NPU:** not in this spike build (CPU features only).
  `llama-cpp-2` has `vulkan`/`opencl` features (Android Vulkan needs
  `VULKAN_INCLUDE_DIR` + `glslc` + SPIRV headers per its build script)
  and `supports_gpu_offload()` gates the bench's GPU candidate;
  on-device A/B measurement stays slice 3 on the maintainer's phone.
  Phone-specific alternative runtimes (LiteRT-LM, ExecuTorch, MLC)
  were evaluated 2026-12-11 and rejected for now: per-SoC `.litertlm`/
  `.pte` artifacts break desktop-GGUF parity and arbitrary-GGUF
  custom import (see §3/§4); revisit only as an *additional* pack
  format under its own ADR.

## Follow-up implementation slices

1. **Spike — ✅ done 2026-12-11** (see Spike outcome above).
2. **Catalog + download + import (Kotlin) — ✅ done 2026-12-11:**
   Lite/Standard catalog (above) with licenses/hashes,
   `ModelDownloader` (streamed HTTPS → `.part` → SHA-256+size verify
   → atomic rename; cancellable), SAF custom import with GGUF/ggml
   magic-byte validation, `ModelRegistry` prefs (pack + per-task
   overrides + customs), Models screen (pack select/download/delete,
   progress + cancel, custom import/use-for/delete). JVM tests:
   catalog integrity vs desktop Lite filenames, magic detection,
   SHA-256 vectors, registry serialization. Runtime download on
   device unverified headlessly (first exercise on the maintainer's
   phone); processing itself still awaits slice 1/3.
3. **Text path — ✅ wired 2026-12-11 (slice 3):** bridge `native`
   feature links `native-llama` into the bridge `.so` (Gradle
   cargo-ndk: `-P 31 --features native`,
   `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16`); `process_and_apply_capture`
   takes the registry-selected GGUF path + calibrated threads and
   runs `NativeBackend`, else the deterministic fallback.
   `benchmark_text_model` FFI returns the `choose_config` winner;
   the Models screen "Run engine check" persists backend/threads/
   summary. `NativeCpuGate` (Kotlin, JVM-tested parser) refuses the
   engine on CPUs lacking `asimddp` + (`fphp`|`asimdhp`) — those
   devices get the honest fallback. Verified: bridge tests (both
   cfgs), Android assemble/lint/JVM tests, arm64+x86_64 cross-builds;
   release `.so` 31.7 MB. On-device model run + Vulkan A/B remain
   maintainer-phone exercises (no GPU backend compiled yet).
   Behavior ported from desktop `integrations/ai` + `services/ai` +
   `services/datetime` (see `docs/AI_PROCESSING.md`) and ported the
   pipeline into the new pure crate `essencia-inference`: SYSTEM_PROMPT
   (model-name clause adapted), extraction parsing (think/fence/brace
   cleanup), capture modes, attempt ladder, keep_image gate with
   image-only exemption, voice-no-speech label, verb-only enrichment,
   list collapsing, due-date resolution (datetime ported verbatim),
   deterministic fallback — 29 tests incl. ported desktop cases.
   `enrich_capture_ai` FFI added (tested); bridge
   `process_and_apply_capture` applies user fields via save + AI
   fields via enrich + extracted tasks + blob discard deletion, and
   the note list has a Process button. Slice-1 added
   `native_llama::generate_measured` + `NativeBackend` (text) behind
   `native-llama`; slice 3 (above) wired the bridge/Gradle/Kotlin
   plumbing, the CPU gate, and the persisted calibration. Next for
   text: on-device run with a real Lite/Standard GGUF (correctness
   probe needs an instruct model), then Vulkan candidate A/B.
4. **Speech path — ✅ wired 2026-12-11 (slice 4):** WAV
   reader/resampler (`essencia-inference::wav`) ✅; new crate
   `essencia-whisper-ffi` is a standalone cdylib exposing a plain
   C ABI (`essencia_whisper_transcribe`/`_free_string`/`_abi_version`,
   panic-caught, null-on-error). The bridge `CombinedBackend`
   dlopens `libessencia_whisper.so` (`RTLD_LOCAL`, cached
   `OnceLock`, `ESSENCIA_WHISPER_LIB` override for host tests) and
   transcribes through it; `process_and_apply_capture` gained a
   `speech_model_path` parameter (registry SPEECH resolution,
   same CPU gate as text). Gradle builds the facade per ABI with
   the wrapper toolchain + hidden visibility + `--link-libcxx-shared`
   (whisper links `libc++_shared.so`, packaged in the APK; the
   facade exports only its three C symbols — ggml stays scoped).
   Verified: host facade transcript exact via bridge dlopen
   (ignored integration test), arm64+x86_64 APK assembly with both
   libraries + `libc++_shared.so` packaged, clippy/tests green.
   Voice *recording* UI remains the separate M1 item; processing
   consumes `audio_path` captures whenever they exist. Chained
   text pass already happens inside the pipeline (utterance =
   transcript when no typed text).
5. **Vision path — ✅ proven 2026-12-11 (slice 5):** mtmd feature
   enabled; `generate_with_image` encodes via the mmproj projector
   at the `<__media__>` placeholder (mtmd itself wraps Qwen3VL
   embeddings in `<|vision_start|>…<|vision_end|>`, verified in the
   bundled llama.cpp source — no prompt change needed), pixel-budget
   downscale (1280 long side / 1280² px), vision-stage failures map
   to `Rejected` so the ladder degrades to text-only. Host proof:
   Lite Qwen3.5-0.8B + mmproj (catalog hashes verified) describe the
   synthetic test image (red circle correct; small-model OCR garbles
   printed text — quality is model-bound, pipeline is sound).
   Android arm64+x86_64 mtmd cross-builds green; bridge/Kotlin
   plumbing (vision_projector_path, VISION registry resolution,
   CPU gate) done. Remaining vision polish: bench vision probe,
   screenshot-kind-aware image sizing, on-phone run.
6. **Polish:** per-task model override UI, storage management,
   low-storage / low-RAM honest errors, model upgrade prompts when
   the catalog version advances.
