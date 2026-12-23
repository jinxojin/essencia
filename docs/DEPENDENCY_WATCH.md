# Dependency & engine watch policy

This note records the 2026-12-22 maintainer policy for dependency and
model updates. It keeps the hardening rules of `docs/PRINCIPLES.md` and
the release gate of `docs/RELEASE_GATE.md` intact.

## Automated PRs (in repo)

`.github/dependabot.yml` opens one grouped PR per ecosystem per week:
cargo, gradle (`android/`), and github-actions. Patch and minor bumps
stay in one PR per ecosystem so the queue does not flood.

## Manual-review-only bumps

Never auto-merge these; a person reviews each one:

- Inference engine bumps: llama.cpp and LiteRT-LM.
- Crypto and Keystore bumps: identity and vault cipher crates.
- Transport bumps: `essencia-transport` and the iroh dependency.

Before merging any of these, run on arm64-v8a:

1. `scripts/adb-smoke.sh` (Gate B checks C0–C6).
2. The prefix-cache and latency checks of `tools/device_bench` on the
   bundled models.

Record the results in the PR. A merge without both is not allowed.

## Engine and model watch (weekly)

`.github/workflows/model-engine-watch.yml` runs every Monday. It reads
the latest release tags of the inference engines on GitHub and the
newest sub-4B model repos from Hugging Face. It opens or updates one
tracking issue with the label `model-engine-watch` only when a new
entry appears, and it persists every new entry into the issue body so
no entry is reported twice. The job never writes to main.

Watch sources: GitHub releases (tag fallback) for `ggml-org/llama.cpp`
and `google-ai-edge/LiteRT-LM`; the Hugging Face APIs of the curated
authors `Qwen`, `google`, `litert-community`, and `ggml-org`, filtered
to sub-4B repository names (for example `270M`, `0.8B`, `1.7B`, `E2B`,
`4B`) by a size regex. Watch targets: llama.cpp and LiteRT-LM for
arm64-v8a, GPU/NPU backend changes, KV and prefix-cache fixes, and
decode regressions. Sub-4B model repos for compact instruct and
tool-calling releases in GGUF (Q4_K_M, Q6_K) and LiteRT format. Judge
models on real on-device constraints: RAM next to SQLite and MCP
overhead, time to first token, tokens per second, and tool-call
accuracy.

## Local agent workflow

When the watch issue flags a candidate, run the local benchmark harness
(`tools/device_bench`) before any change. Never swap the bundled or
recommended on-device models without a recorded latency and memory
delta in the PR.
