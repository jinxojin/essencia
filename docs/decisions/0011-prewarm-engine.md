# ADR-0011: Pre-warm resident engines on capture engagement

- **Status:** Accepted (2026-12-11, maintainer direction)
- **Extends:** ADR-0010 (automatic processing). Supersedes ADR-0010's
  "warm cache is a deferred follow-up" only.

## Context

Engines loaded per process call (llama GGUF parse + whisper `.bin` load
on every capture). With automatic processing (ADR-0010), back-to-back
captures would pay that load each time even though the user is actively
composing on the Capture tab.

## Decision

Single-entry **resident model caches** in `essencia-inference`:

- `native_llama`: one `Arc<LlamaModel>` keyed by (path, GPU layers),
  reused across generations; a fresh llama context (fresh KV) is still
  created per generation. Vision reuses the same resident model;
  mtmd projector context is created per vision call.
- `native_whisper`: one `Arc<WhisperContext>` keyed by path, reused
  across transcriptions; a fresh whisper state per transcription.
  Exposed to the bridge through additive facade symbols
  (`essencia_whisper_warm`/`_unload`, ABI stays 1).

Lifecycle, owned by the Android shell via bridge calls
(`warm_processing_engine` / `unload_processing_engine`, best-effort):

- **Warm** when the user engages: workspace transport ready on the
  Capture tab, note field gains focus, or Record is tapped. Paths and
  the CPU gate come from the same `resolveSelection()` the processor
  uses — warming with no selected model is a no-op.
- **Unload** after 120 s without typing/processing/recording, and when
  the Capture tab leaves composition. Processing itself never unloads
  mid-queue; the idle timer governs.

## Alternatives rejected

- **Caching full llama contexts:** self-referential lifetimes
  (context borrows model) and KV-reset correctness risk for marginal
  gain over model-only caching — context creation is the cheap part.
- **OS page cache only (status quo):** mmap pages still cost parse +
  allocation per load; measured load is seconds on device-class CPUs.
- **Background warm service:** violates foreground-only (ADR-0010).

## Consequences

- RAM: one resident text model (~0.8B Q4 ≈ 0.6 GB RSS) plus whisper
  base (~150 MB) while the Capture tab is engaged recently; bounded by
  the idle unload. Single-entry cache preserves the
  mutually-exclusive-engines discipline.
- Calibration bench reuses the resident model across thread
  candidates (load measured once) — rates remain comparable.
- Warm failures are silent by design; process-time errors stay honest.
