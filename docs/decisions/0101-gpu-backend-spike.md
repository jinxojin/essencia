# ADR-0101: GPU backend spike — Vulkan crashes, OpenCL slower than CPU; CPU remains the shipped engine

Status: accepted (2026-12-15 maintainer-run device spike)

## Context

On-device inference is CPU-only llama.cpp today. The maintainer's
phone (Snapdragon 7s Gen 3 / SM7635, Adreno 810, vendor driver
V@0800.77) measures, cool and idle-after-first-bench:

- CPU baseline (0.1.1 build, engine check): 4 threads,
  **prefill 69 tok/s · decode 10 tok/s · TTFT 657 ms**.

The calibration plumbing already supports a GPU candidate
(`benchmark_text_model` adds `(Gpu, 999 layers)` when
`supports_gpu_offload()`, correctness probe gates selection), so
both spikes were build-flag exercises with the engine check as the
measurement. Gate agreed up front: ship GPU only if ≥ ~1.8× CPU
decode with correct answers and no crashes.

Device facts used: Vulkan 1.3 loader API (0x00403000 in AdrenoVK
logs), `/vendor/lib64/libOpenCL.so` present (227 exported
symbols), thermal status 0 at idle between runs (CPU ~40 °C).

## Build recipe (both spikes, reproducible)

Opt-in only — default builds unchanged:

- Cargo features: `native-llama-vulkan` / `native-llama-opencl` in
  `essencia-inference`, mirrored as `vulkan`/`opencl` in
  `essencia-mobile-ffi`; Gradle `-PessenciaVulkan=true` /
  `-PessenciaOpencl=true` (OpenCL wins if both).
- Vulkan cross-build needs (llama-cpp-sys-2 Android branch):
  `VULKAN_INCLUDE_DIR` with `vulkan.hpp` (Vulkan-Headers v1.4.371),
  `SPIRV_HEADERS_DIR`+`SPIRV_HEADERS_INCLUDE_DIR` (SPIRV-Headers
  1.5.4, cmake-installed), host `glslc`, NDK loader. Build-time
  only; no shipped code changes beyond the feature.
- OpenCL cross-build needs `OPENCL_INCLUDE_DIR` (OpenCL-Headers
  v2026.05.29) and an aarch64 `OPENCL_LIBRARY`. Upstream leaves
  the final `-lOpenCL` link "to the top-level crate" and nothing
  links it — `essencia-inference/build.rs` now supplies the
  search path + `-lOpenCL` on Android, and the manifest declares
  `<uses-library libOpenCL.so required=false>` (without it,
  dlopen fails in the app namespace — device-confirmed).

## Results

**Vulkan — three device failures, no completion:**

1. Stock: submit lost the device; ggml's fault print then
   segfaulted inside `vkGetDeviceFaultInfoEXT` in
   `vulkan.adreno.so` (tombstone frames symbolized:
   `ggml_vk_submit` → `ggml_vk_print_device_lost_info` →
   `ggml_vk_print_device_fault_info` → driver).
2. Coopmat/coopmat2/intdot/bf16/dot2 disabled via ggml env keys:
   clean rejection instead — `AdrenoVK-0: Failed to link
   shaders / Pipeline create failed`, then a Rust panic across
   the UniFFI boundary aborted the process (second bug found:
   ggml errors inside llama-cpp-2 can panic instead of returning
   `Err`, and UniFFI turns that into abort — bench candidates
   must never be able to kill the app; hardening follow-up).
3. Iteration 2 + `GGML_VK_DISABLE_GRAPH_OPTIMIZE`: identical
   shader-link failure. Stopped per the agreed gate.

**OpenCL — runs, but slower than CPU:**

- Launch initially died (`UnsatisfiedLinkError: libOpenCL.so not
  found in namespace`) until the manifest declaration above.
- Engine check then completed all candidates without crashing.
  Winner: **CPU** (GPU candidate scored below it). In the same
  heat-soaked run even CPU measured prefill 46 / decode 5 /
  TTFT 988 ms vs the cool baseline 69/10/657. Idle thermal
  status afterwards was 0 at ~40 °C, so a >3× thermal correction
  — what GPU would need to reach the 1.8× gate — is not
  plausible. ggml-opencl's Adreno path (fp32-heavy dequant
  kernels) is simply slower than the dotprod CPU kernels here.

## Decision

- **CPU remains the shipped engine.** No GPU backend in release
  builds; CI does not enable the features. The opt-in plumbing
  (features, Gradle properties, env forwarding, `build.rs`,
  manifest declaration, Vulkan env kill-switches in `backend()`)
  stays in-tree, compiled out by default, as the spike apparatus
  for a future retry.
- **Revisit triggers:** a newer pinned llama.cpp with Adreno
  Vulkan/OpenCL fixes; a Nothing OS graphics-driver update;
  re-running this spike is then one flag + engine check.
- **QNN/NPU stays parked:** proprietary SDK redistribution
  conflicts with AGENTS.md's no-proprietary-dependency rule.
- **Robustness follow-up (from the Vulkan panic):** wrap
  bench/generation FFI entry points so a native panic becomes
  `load_ok=false`/error instead of aborting the app — required
  before any future GPU candidate is exposed to users.

## Addendum (later 2026-12-15): OpenCL deep-dive instrumentation

The first OpenCL verdict rested on a winner-only summary under
heat-soaked, first-run (cold kernel-cache) conditions — the GPU
candidate's own numbers/correctness were never visible. Before
any future retry: `BenchOutcomeFfi` now also returns per-candidate
diagnostics (shown in the engine-check banner, not persisted),
and the bench tries a partial-offload GPU candidate (16 layers)
beside full offload, at sane thread counts. Not device-retested
after the instrumentation change; the CPU-default conclusion
above stands until a cool-device, warm-cache run says otherwise.

## Addendum (2026-12-28): the robustness follow-up landed

Every native inference entry point now runs under
`catch_unwind`: the bench records a contained panic as one candidate
with `load_ok = false` plus its one-line reason (`BackendBench::
panic_reason`, shown in the engine-check candidate list), and the
bridge maps panics to honest typed errors (`InferenceFfiError` /
`CoreError`) through `essencia_inference::panic_payload_message`.
`[profile.release] panic = "unwind"` is pinned in the workspace
manifest so the guards cannot be silently disarmed by an `abort`
profile. Not re-run on a GPU device: the CPU-default conclusion above
is unchanged.

## Rejected alternatives

- **Ship Vulkan/OpenCL anyway behind the bench gate:** the
  bench itself crashes (Vulkan) or wins nothing (OpenCL);
  "correctness-gated" does not cover process death.
- **Switch engines (MNN/ncnn/MLC/MediaPipe/ExecuTorch):**
  converted/per-device model formats would break GGUF custom
  imports and phone↔desktop parity (ADR-0008) — assessed and
  rejected 2026-12-15; llama.cpp backends are the only options
  that preserve the model choice.
