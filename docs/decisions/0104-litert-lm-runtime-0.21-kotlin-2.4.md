# ADR-0104: LiteRT-LM runtime 0.21.0 + Kotlin 2.4.21 — the Gemma 4 E2B bundle needs the format-1.9 loader

Status: accepted (2026-12-19 maintainer decision, device-verified incident)

## Context

The experimental engine (2026-12-19 slices) ships the Gemma 4 E2B
bundle `gemma-4-E2B-it.litertlm` (2,481,831,936 B, SHA-256
`3bbd6af6…7415`, HF commit `c6a1202a829ddd234650c1adaebfa7215c935c8b`,
uploaded 2026-12-17). Device verification on the Snapdragon 7s Gen 3
phone failed on **all three** fallback rungs (GPU, GPU+CPU, CPU) with
the identical factory-level error:

```
Failed to create engine: UNKNOWN: ERROR: [...llm_litert_compiled_model_executor_factory.cc:230]
```

Diagnosis (see `docs/LITERT_LM_AGENT_HANDOUT_2026-12-19.md`):

- The bundle's container header is `LITERTLM` + major 1 + minor 9
  (**format 1.9** — TFLiteWeights split sections).
- Upstream LiteRT-LM #4860: format-1.9 bundles carry
  `min_runtime_version: 0.19.0`; the loader floor is 0.19.1.
- The SDK was pinned at `litertlm-android:0.16.1` because 0.17.0+
  publishes Kotlin **2.4.0 metadata** that the project's Kotlin
  **2.2.20** compiler cannot read (verified via `javap -v` on the
  AARs). 0.16.1's runtime therefore cannot open the bundle at all —
  pre-backend failure, backend choice irrelevant.

## Decision

Upgrade the experimental engine's toolchain together (Path A; the
older format-1.5 re-pin path was rejected — it forces a 2.59 GB
re-download of a 5-weeks-older bundle and keeps the stale runtime):

- `org.jetbrains.kotlin.android` + `org.jetbrains.kotlin.plugin.compose`:
  **2.2.20 → 2.4.21** (mature supported line; no KSP/kapt in this
  repo; AGP 8.13.2 unchanged).
- `com.google.ai.edge.litertlm:litertlm-android`: **0.16.1 → 0.21.0**
  (fallback **0.20.1** if 0.21.0 trips the known manifest-merge snag;
  both ship the format-1.9 loader).
- `resolutionStrategy.force(...)`: kotlin-stdlib / kotlin-reflect
  **2.4.21**, kotlinx-coroutines-core / -core-jvm / -android
  **1.11.0** (0.21.0's POM-declared versions).
- `LiteRtPreset.DOWNLOAD_URL` pinned to the exact HF commit OID
  `c6a1202a829ddd234650c1adaebfa7215c935c8b` — never `main` — so the
  exact-size install probe and the already-downloaded phone bundle
  stay valid across future upstream container bumps. Size/SHA-256
  constants unchanged (the OID blob is byte-identical to the pin).

## Consequences

- The Gemma 4 E2B experimental engine can actually initialize on
  device (format-1.9 loader present); the llama.cpp (Stable) engine,
  whisper audio, and the shared Rust pipeline are untouched.
- Whole-project Kotlin 2.2.20 → 2.4.21: every Android module compiles
  under 2.4.21; the full unit-test suite is the regression gate.
- Future bundle updates must re-verify header format + bump the OID
  pin deliberately; `main` drift can no longer silently break the
  install probe.
- Coroutines 1.9/1.10 forced pins retire with the upgrade (1.11.0
  matches the SDK POM).
