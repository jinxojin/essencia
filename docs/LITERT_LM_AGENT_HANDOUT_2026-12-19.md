# Agent Hand-Out: LiteRT-LM Runtime/Bundle Mismatch — Gemma 4 E2B Cannot Load on SDK 0.16.1 (`essencia-mobile`)

- **Date:** 2026-12-19
- **Status:** diagnosis complete, fix path UNDECIDED (maintainer choice below)
- **Repo:** `essencia-mobile` (working tree has the uncommitted LiteRT-LM experimental-engine slices)
- **Related:** `TASKS.md` "Experimental inference engine selector" row (device verification pending); `scripts/bench_out/litert_gemma4_e2b_and_bench_report.md` §7–8

## 1. Symptom (on-device, Snapdragon 7s Gen 3 / Nothing phone)

Settings → Local AI → Inference engine "Experimental — LiteRT-LM" → Gemma 4 E2B card → **Test engine**:

```
GPU:     Failed to create engine: UNKNOWN: ERROR: [third_party/odml/litert_lm/runtime/executor/llm_litert_compiled_model_executor_factory.cc:230]
└ ERROR: [third_party/odml/litert_lm/runtime/executor/llm_litert_compiled_model_executor.cc:2134]
└ ERROR: [./third_party/odml/litert/litert/cc/litert_compiled_model.h:1895]
GPU+CPU: (identical)
CPU:     (identical)
```

All three fallback-ladder rungs fail with the **same** error → the failure is **pre-backend** (compiled-model factory, before GPU/CPU partitioning). Backend choice is irrelevant. This is NOT a cache, RAM, or driver issue.

## 2. Root cause (verified, reproducible)

1. **The pinned bundle is format 1.9.** Range-fetch the first 16 bytes of
   `https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm`
   (HEAD blob, uploaded 2026-12-17 "Upload new artisan GPU Gemma 4 E2B with MTP"):
   `4c49 5445 5254 4c4d 0100 0000 0900 0000` → magic `LITERTLM`, major `1`, minor `9`.
   Repro: `curl -sL -r 0-15 <url> | xxd`.
2. **Format 1.9 requires runtime ≥ 0.19.x.** Upstream LiteRT-LM issue #4860
   (github.com/google-ai-edge/LiteRT-LM): bundles with `TFLiteWeights` sections carry
   `LlmMetadata.min_runtime_version = "0.19.0"`; "format 1.9.0 … needs the loader from
   0.19.1". Gallery issue #1528 shows the same factory-level `Failed to create engine`
   signature for Gemma 4 E2B on stale runtimes (fixed upstream only in newer runtimes).
3. **We are pinned at 0.16.1** — `android/app/build.gradle.kts` carries
   `com.google.ai.edge.litertlm:litertlm-android:0.16.1` because 0.17.0+ publishes classes
   with **Kotlin 2.4.0 metadata** that the project's **Kotlin 2.2.20** compiler cannot read
   (verified via `javap -v` on the published AARs during the original slice). 0.21.0's POM
   confirms `kotlin-reflect 2.4.0` + `kotlinx-coroutines 1.11.0`.
4. **Net:** the 0.16.1 runtime cannot open a format-1.9 bundle → every engine attempt dies
   at the compiled-model executor factory, identically, on every backend.

## 3. Current code state (all green; keep as-is under either path)

The 2026-12-19 driver-fix slices are implemented and gated (`testDebugUnitTest` 301/0,
`assembleDebug`, `lintDebug` all BUILD SUCCESSFUL; mechanical greps clean):

- `home/LiteRtEngineDriver.kt` — three-step ladder `GPU/GPU → GPU+CPU → CPU/CPU`
  (`LiteRtFallbackPlanner.attempts()`, vision never null), `cacheDir.mkdirs()` defense,
  per-attempt `Log.e("EssenciaLiteRt", …)` + `lastError`, `probe(): LiteRtProbeResult`,
  image → `Content.ImageBytes` (decode via `BitmapFactory`, ≤896 px, PNG, image before text).
- `home/CaptureProcessor.kt` — `cacheDir = File(context.cacheDir, "litert_cache").apply { mkdirs() }`;
  fallback notice surfaces `lastError` when `aiStatus == "fallback"`; `probeLiteRtEngine()`.
- `models/LiteRtPresetCard.kt` — Test engine button, `Ready (backend) · N ms` / exact-error +
  one-tap "Use llama.cpp (Stable)"; live `engineFallbackNotice` on card. Threaded via
  `models/ModelsScreen.kt` → `setup/SettingsLocalAiPage.kt` → `setup/SetupScreen.kt`
  (`SettingsScreen`) → `ScaffoldScreen.kt` (processor-owned driver).
- Tests: `LiteRtEngineDriverTest.kt` (10 tests: ladder order, never-null vision, lastError
  capture, probe success/failure/after-close, idempotent close, release-before-regenerate).

The mismatch is purely **runtime version vs bundle format** — none of the above changes.

## 4. Fix paths (maintainer decision required — dependency/toolchain changes need an ADR)

### Path A (recommended): upgrade runtime + Kotlin toolchain

- `android/build.gradle.kts`: `org.jetbrains.kotlin.android` + `org.jetbrains.kotlin.plugin.compose`
  `2.2.20` → `2.4.x` (latest stable 2.4 at execution time).
- `android/app/build.gradle.kts`: `litertlm-android:0.16.1` → `0.21.0` (or ≥ 0.19.1, the
  format-1.9 loader floor); update the `resolutionStrategy.force(...)` block to
  kotlin-stdlib/reflect `2.4.x` + coroutines `1.11.0`; rewrite the pinning comment.
- Keep the current HEAD bundle (format 1.9; Dec quality update; MTP support).
- Facts gathered: no KSP/kapt in the project; AGP is 8.13.2 (current); Compose compiler
  version tracks the Kotlin plugin. Blast radius is the toolchain pins themselves.
- Requires: an ADR in `docs/decisions/` (dependency change rule), full Android gates
  (`testDebugUnitTest`, `assembleDebug`, `lintDebug`, Paparazzi `verifyPaparazziDebug` if
  any golden touches changed files — none currently cover the LiteRT cards), and
  on-device re-test (section 6).
- Risk: Kotlin 2.2→2.4 compile regressions anywhere in the app; coroutines 1.9→1.11 API
  drift (none expected in our usage). Mitigate by running the whole unit-test suite, not
  just the LiteRT tests.

### Path B: re-pin the older format-1.5 bundle, keep SDK 0.16.1 / Kotlin 2.2.20

- Verified old revision: commit `cccc664ea93091c52eeb7867ad4e5466357e14f3` (2026-11-11
  "Copy files from models/litert-community/gemma-4-E2B-it-litert-lm"); its
  `gemma-4-E2B-it.litertlm` header is `LITERTLM` + `1` + `5` (format 1.5).
  - size: **2,588,147,712 bytes**
  - SHA-256: **`181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`**
  - revision-pinned URL: `…/resolve/cccc664ea93091c52eeb7867ad4e5466357e14f3/gemma-4-E2B-it.litertlm`
- Changes: `models/EngineConfig.kt` `LiteRtPreset` — `SIZE_BYTES`, `SHA256`,
  `DOWNLOAD_URL` (pin the revision OID, never `main`), `DESCRIPTION` size copy; keep the
  `filesDir/models/litert/` location and the exact-size install probe.
- User must **re-download** the bundle on device (delete the old 2,481,831,936-byte file
  first; the install probe rejects the wrong size).
- Risks: model is ~5 weeks older (predates the 2026-12-14 quality update and MTP); the
  0.16.1 runtime is still old — even with format 1.5, GPU compilation on this Adreno
  driver may hit the stale-runtime GPU issues newer runtimes fixed (Gallery #1528 class);
  the CPU rung is the expected-good path. Verify with Test engine, not assumption.

### Path C (hybrid): B now to unblock device testing tonight; A as a planned follow-up slice with its own ADR.

## 5. Guardrails (carry from the original hand-out)

- Stable engine (`llama.cpp`) behavior and UI completely unchanged.
- Whisper remains universal audio: `audioBackend = null` stays; never init LiteRT audio.
- Zero new dependencies without an ADR in `docs/decisions/`; never `@Suppress`; no
  `git commit`/`git push` unless explicitly requested.
- Verify before citing: re-run the header range-fetch and the Maven POM check yourself
  before writing the ADR — this hand-out's numbers were observed 2026-12-19.

## 6. On-device verification (both paths, Snapdragon 7s Gen 3)

1. Settings → Local AI → Experimental → **Test engine** reports `Ready (GPU)`,
   `Ready (GPU+CPU)`, or `Ready (CPU)` with latency — or surfaces the exact JNI error
   inline + `adb logcat -s EssenciaLiteRt:*`.
2. Text-only note ("call mom tomorrow"): title/summary/tags/task populated, no fallback notice.
3. Screenshot + voice capture: Stage 1 OCR seeds Whisper; Stage 2 concise summary, tags,
   `tasks = []`, zero silent fallback (notice only on genuine degradation).
4. Negative path: delete bundle → notice + one-tap "Use llama.cpp (Stable)" works.

## 7. Untrusted-source note

All upstream issue numbers/URLs above are pointers for re-verification, not gospel:
re-check #4860 and #1528 (google-ai-edge/LiteRT-LM, google-ai-edge/gallery) and the
Maven metadata (`dl.google.com/dl/android/maven2/com/google/ai/edge/litertlm/litertlm-android/maven-metadata.xml`,
versions through 0.21.0 observed) before acting.
