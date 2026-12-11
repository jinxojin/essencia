# X0D4N_REFERENCE.md — study notes on X0D4N/Open-Essential (reference only)

Cloned 2026-12-11 to `~/Projects/x0d4n-open-essential-reference`
(shallow, **not vendored into this repo**). Upstream:
<https://github.com/X0D4N/Open-Essential>, **MIT** (see its `LICENSE`).
Per project direction we **reference behavior and architecture only** —
we do not fork, vendor, or copy its code; Essencia Mobile's
implementation is original Rust/Kotlin in this repo (the desktop repo
remains the primary behavioral reference, `docs/AI_PROCESSING.md`).
Model/engine pins below are facts (versions/hashes), not code.

## What it is

Kotlin/Compose Android app ("Open Essential" / CaptureSpace) with
on-device AI: llama.cpp + libmtmd (text/vision) and whisper.cpp
(speech), both vendored as pinned source archives fetched by a
PowerShell script with SHA-256 verification (`tools/fetch-engines.ps1`,
`third_party/ENGINES.md`): llama.cpp `v1.0.0`, whisper.cpp `v1.9.5`.
Two native libs (`oe_llama`, `oe_whisper`) built arm64-v8a-only,
CPU-only, statically linked with hidden visibility (separate ggml
copies can't clash), `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16`,
no OpenMP/Vulkan/OpenCL, 16 KiB page size. Wired as a Gradle module
`:whisper` plus the app's own CMake JNI bridge (`llama_jni.cpp`,
`whisper_jni.cpp`).

## Models (single fixed set, ~928 MB)

| File | Role | Size | SHA-256 (upstream record) |
|---|---|---|---|
| Qwen3.5-0.8B-Q4_K_M.gguf | text+vision LLM | 532,517,120 | `bd2587…c517` |
| mmproj-F16.gguf | vision projector | 204,987,232 | `56e4c6…2453` |
| ggml-small-q5_1.bin | Whisper speech | 190,085,487 | `ae85e4…114bb` |

Identical files to our **Lite** text/vision and our **Standard**
speech choice (hashes match — verified against HF records 2026-12-11).
Retired set kept deletable by exact name+size. No weights in repo/APK;
download (Wi-Fi-only by default, resumable, size+SHA-256 verified,
foreground service) or import *exact catalog files only* by
name/size/SHA-256. Verified-once stamps (`model_ok_<name>` = mtime)
skip re-hashing on later launches.

## Behaviors worth referencing (adopted/adapt-first in our ADR-0008)

1. **GBNF grammar-constrained JSON** (`NotesGrammar`): bounded fields
   can't loop or truncate; measured on-device that unconstrained
   decoding sometimes burned output tokens and needed a repeat.
   → Adoption: llama.cpp grammar sampling in the native backend
   (spike decides binding support; prompt+parse remains the fallback).
2. **Hand-rendered ChatML prompt** with empty `<think></think>` prefill
   for Qwen3.5 thinking-off (`LocalAi.chatPrompt`). → Adopted as
   `essencia-inference::prompt::build_chat_prompt` (our own code,
   same format — it's the model's template, not creative code).
3. **Parse-retry-once**: invalid JSON → one corrected re-ask
   ("Reply with only the JSON object") → plain-text salvage.
   → Adopted in our pipeline (retry once, then deterministic fallback;
   no raw-text-as-summary salvage — our fallback is the honest label).
4. **Image policy**: scale long side ≤768px (1280 for screenshots/
   detail), hard cap 1280² pixels — token budget before the model
   ever sees pixels. → Adopt in bridge image hand-off.
5. **Engines never co-loaded** (loading one frees the other), threads
   clamped 1–4, ctx 4096, sampling profiles per task (their NOTES
   profile temp 0.1 / topP 0.8 / topK 20 / presence 0 matches our
   prompt's JSON discipline). → Adopt in native backend design.
6. **CPU capability gate** before load: arm64-v8a + `asimddp` +
   `fphp`/`asimdhp` from `/proc/cpuinfo`, honest unavailable reason.
   → Adopt in Kotlin before downloads/load.
7. **Self-test ("Check the engine")**: real text+picture prompts
   whose answers must contain expected content; pass is cached per
   app version (`engine_selftest_ok_<versionCode>`). → Adopt later
   in Models screen.
8. **Downloader discipline**: Range-resume from `.part`, free-space
   check (+50 MB margin), Wi-Fi-only setting, foreground service,
   verified-stamp caching. → Adopted (resume + space check now;
   Wi-Fi-only setting + stamp caching follow).
9. **Per-type watchdog timeouts** with native cancel
   (voice 25m / image 6m / text 12m), stale-result revision tokens,
   reanalyse coalescing. → Adopt timeouts/cancel in bridge process
   path when native lands; revision tokens map to our ai_stamp
   ordering (newer result wins by HLC — no token needed).
10. **Long-text digest**: head verbatim + up to 5 spread part-summaries
    under a time budget, retry once at half length on context overflow.
    → Later slice (note captures are short today).

## Deliberately not adopted

- Kotlin/JNI/CMake vendoring (we build Rust; ADR-0008 spike decides
  binding approach) and its PowerShell-only fetcher (we use pinned
  hashes + our downloader, cross-platform).
- Auto-processing on capture was manual-only here at study time;
  superseded by ADR-0010 (automatic foreground processing).
- Its richer notes schema (highlights/details/events/places/
  collections/embeddings search): our schema is the desktop's
  (title/summary/tags/tasks), which is the sync contract.
- English-only whisper pin ("en" hardcoded there): we keep
  multilingual models and auto language.
- Import restricted to exact catalog files: our custom import
  accepts any valid GGUF/whisper file (user's choice, ADR-0008 §4).

## Implemented from this study (2026-12-11, ADR-0012)

Capture accessibles reimplemented natively (patterns only): Essential
Key/volume-down accessibility hotkeys with screenshot capture, opt-in
capture notification actions, VoiceInteractionService default-assistant
trio (recognition honestly declines), and image share-sheet intake.
Gesture timings (hold 600 ms, double window 350 ms) and the
scanCode-250 Essential Key identity follow the reference mechanics;
single-press remapping (Shizuku/package-disable) deliberately not
adopted. See `docs/decisions/0012-capture-accessibles.md`.

## License posture

Upstream MIT; this study records *behavioral facts and public
metadata* (engine pins, model hashes, format conventions). No code,
prompts, or assets are copied into this repo. Engine/model licenses
for our own build are tracked in `THIRD_PARTY_NOTICES.md` when the
native spike lands.
