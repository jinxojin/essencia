//! llama.cpp text + vision engine (ADR-0008 slices 1/5; feature
//! `native-llama`).
//!
//! Original Rust over the `llama-cpp-2` bindings: load a GGUF, tokenize
//! a fully rendered prompt, prefill, then greedily/temperature-sample
//! up to a token cap. The loaded model is cached process-wide
//! (ADR-0011 pre-warm: one resident model, fresh context per
//! generation) and dropped by [`unload_text_engine`]. Vision goes through
//! llama.cpp's mtmd (`generate_with_image`): the `<__media__>`
//! placeholder in the ChatML prompt is replaced by image embeddings
//! from the mmproj projector.
//!
//! Structural split (Pass 3, behavior-preserving): `cache` owns the
//! resident engine cache, `prefix_disk` the SYSTEM_PROMPT prefix
//! snapshot tiers, `vision` the mtmd path + downscaler, `bench` the
//! calibration runner. Text decode, config, and telemetry live here.

mod bench;
mod cache;
mod prefix_disk;
mod vision;

pub use bench::benchmark_text_model;
pub use cache::{unload_text_engine, warm_text_engine};
pub use prefix_disk::{clear_prefix_cache, set_prefix_cache_dir};
pub use vision::{
    MAX_IMAGE_PIXELS, MAX_IMAGE_SIDE, downscale_rgb_limit, generate_with_image,
    generate_with_image_with_options, generate_with_image_with_schema,
};

use std::num::NonZeroU32;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use llama_cpp_2::context::LlamaContext;
use llama_cpp_2::context::params::LlamaContextParams;
use llama_cpp_2::context::session::LlamaStateSeqFlags;
use llama_cpp_2::llama_backend::LlamaBackend;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::sampling::LlamaSampler;
use llama_cpp_2::token::LlamaToken;

use crate::extraction::InferenceError;

use cache::{CachedPrefixState, ENGINE_CACHE, cached_model, model_cache_key};
use prefix_disk::{
    MIN_PREFIX_CACHE_TOKENS, PREFIX_DISK_KEEP_FILES, extract_chatml_system_prefix,
    model_file_stamp, prefix_disk_key, prune_prefix_snapshots, remove_prefix_snapshot_files,
};

/// Runtime knobs for one generation. `gpu_layers = 0` is the CPU
/// baseline this spike ships; the calibration bench (ADR-0008 §6)
/// measures thread counts (and GPU layers when a Vulkan build exists).
/// `threads` sizes token decode; `threads_batch` sizes prefill/vision
/// batch work (`0` falls back to `threads` — see `effective_threads`).
#[derive(Debug, Clone)]
pub struct LlamaConfig {
    pub n_ctx: u32,
    pub threads: u32,
    /// Prefill/batch (and vision encoder) thread count; `0` means
    /// "use [`threads`]".
    pub threads_batch: u32,
    pub gpu_layers: i32,
    pub max_tokens: u32,
}

impl Default for LlamaConfig {
    fn default() -> Self {
        Self {
            n_ctx: 4096,
            threads: 4,
            threads_batch: 4,
            gpu_layers: 0,
            max_tokens: 1024,
        }
    }
}

impl LlamaConfig {
    /// Resolved (decode, batch) thread counts, both clamped to the
    /// llama.cpp sane range. `threads_batch == 0` falls back to
    /// `threads` so pre-split configs behave exactly as before.
    pub fn effective_threads(&self) -> (i32, i32) {
        let decode = i32::try_from(self.threads.clamp(1, 16)).unwrap_or(4);
        let raw_batch = if self.threads_batch == 0 {
            self.threads
        } else {
            self.threads_batch
        };
        let batch = i32::try_from(raw_batch.clamp(1, 16)).unwrap_or(decode);
        (decode, batch)
    }
}

/// Measured generation: text plus the timings calibration needs.
#[derive(Debug, Clone)]
pub struct GenerationStats {
    pub text: String,
    pub prompt_tokens: usize,
    pub generated_tokens: usize,
    pub load_ms: u64,
    pub prefill_ms: u64,
    pub decode_ms: u64,
    pub time_to_first_token_ms: u64,
}

pub(crate) fn backend() -> Result<&'static LlamaBackend, InferenceError> {
    static BACKEND: OnceLock<llama_cpp_2::Result<LlamaBackend>> = OnceLock::new();
    BACKEND
        .get_or_init(|| {
            // Vulkan spike (2026-12-15, device-confirmed): the first
            // Vulkan build lost the Adreno device on submit, and
            // ggml's device-fault print then crashed inside the
            // Qualcomm driver (vkGetDeviceFaultInfoEXT). The fragile
            // shader paths on Adreno are the coopmat family, so keep
            // them off unless a later device retest proves them safe.
            // ggml reads these once at Vulkan device init, which
            // happens inside LlamaBackend::init below; setting them
            // here (single init thread, before any backend exists)
            // is the only ordering that matters.
            #[cfg(feature = "native-llama-vulkan")]
            {
                for name in [
                    "GGML_VK_DISABLE_COOPMAT",
                    "GGML_VK_DISABLE_COOPMAT2",
                    "GGML_VK_DISABLE_COOPMAT2_DECODE_VECTOR",
                    "GGML_VK_DISABLE_INTEGER_DOT_PRODUCT",
                    "GGML_VK_DISABLE_BFLOAT16",
                    "GGML_VK_DISABLE_DOT2",
                    // Iteration 3 (2026-12-15): with the coopmat
                    // family off, Adreno rejected shader *links*
                    // ("Failed to link shaders / Pipeline create
                    // failed") — plausibly ggml's graph-optimized
                    // fused kernels exceeding the Adreno compiler.
                    "GGML_VK_DISABLE_GRAPH_OPTIMIZE",
                ] {
                    // SAFETY: runs inside the OnceLock initializer —
                    // exactly one thread, before the backend exists,
                    // and no other thread can be reading the
                    // environment yet (every engine call goes
                    // through backend() first).
                    unsafe { std::env::set_var(name, "1") };
                }
            }
            LlamaBackend::init()
        })
        .as_ref()
        .map_err(|err| InferenceError::Unavailable(format!("llama.cpp backend init failed: {err}")))
}

/// Whether this build was compiled with a GPU backend llama.cpp can
/// offload to (Vulkan/OpenCL features — off in the CPU spike build).
pub fn supports_gpu_offload() -> bool {
    backend().is_ok_and(|backend| backend.supports_gpu_offload())
}

pub(crate) fn unavailable(message: String) -> InferenceError {
    InferenceError::Unavailable(message)
}

/// Per-call wall-clock budget for CPU token decode (Slice 4).
pub const DEFAULT_CPU_DECODE_TIMEOUT: Duration = Duration::from_secs(90);

/// Internal decode controls passed from [`crate::native_backend`] so existing
/// `*_with_schema` helpers stay backwards-compatible for tests and spikes.
#[derive(Debug, Clone, Copy, Default)]
pub struct DecodeOptions<'a> {
    pub schema: Option<&'a str>,
    pub stop_on_json_close: bool,
    pub deadline: Option<Instant>,
}

/// Checks whether the per-call wall-clock decode deadline has elapsed.
pub(crate) fn check_decode_deadline(deadline: Option<Instant>) -> Result<(), InferenceError> {
    if let Some(deadline) = deadline
        && Instant::now() >= deadline
    {
        return Err(InferenceError::Timeout(
            "CPU decode exceeded wall-clock deadline".to_owned(),
        ));
    }
    Ok(())
}

/// Tracks the root JSON object's brace depth over streamed token bytes so
/// non-reasoning decodes stop immediately when the closing `}` is emitted
/// instead of continuing to `max_tokens`.
#[derive(Debug, Default, Clone, Copy)]
pub struct JsonObjectTracker {
    started: bool,
    in_string: bool,
    escaped: bool,
    depth: usize,
    closed: bool,
}

impl JsonObjectTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// Feeds raw UTF-8 bytes from a decoded token piece. Returns `true` once
    /// the root `{...}` object has closed.
    pub fn push_bytes(&mut self, bytes: &[u8]) -> bool {
        if self.closed {
            return true;
        }
        for &b in bytes {
            if self.in_string {
                if self.escaped {
                    self.escaped = false;
                } else if b == b'\\' {
                    self.escaped = true;
                } else if b == b'"' {
                    self.in_string = false;
                }
                continue;
            }
            match b {
                b'"' if self.started => self.in_string = true,
                b'{' => {
                    self.started = true;
                    self.depth = self.depth.saturating_add(1);
                }
                b'}' if self.started => {
                    self.depth = self.depth.saturating_sub(1);
                    if self.depth == 0 {
                        self.closed = true;
                        return true;
                    }
                }
                _ => {}
            }
        }
        false
    }

    /// Convenience wrapper over UTF-8 strings (used by unit tests).
    pub fn push_str(&mut self, piece: &str) -> bool {
        self.push_bytes(piece.as_bytes())
    }
}

/// Last text-engine run stats for the debug capture harness: integers and
/// one bool only — never prompts, replies, or any user text. Each successful
/// [`generate_measured_with_options`] call overwrites the snapshot; the
/// harness resets it before a run and reads it after, so the values always
/// describe the most recent generation of this process.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TextRunTelemetry {
    pub prefill_ms: u64,
    pub decode_ms: u64,
    pub prompt_tokens: usize,
    pub generated_tokens: usize,
    /// True when this run restored the SYSTEM_PROMPT prefix snapshot
    /// (RAM `state_seq_set` hit or disk `state_seq_load_file` hit with a
    /// clean, exactly-matching token load).
    pub prefix_cache_hit: bool,
    /// Where the hit came from: `"ram"` (in-process snapshot), `"disk"`
    /// (`cacheDir/prefix_cache/<key>.bin` restore, promoted back to RAM),
    /// or `"miss"` (cold prefix prefill + snapshot capture). `None` when
    /// the prompt carried no cacheable prefix at all.
    pub prefix_cache_source: Option<&'static str>,
}

static LAST_TEXT_RUN: Mutex<Option<TextRunTelemetry>> = Mutex::new(None);

/// Reset-scoped capture accumulator: a harness case can call the engine
/// several times (Stage 2 grammar retry), and each call overwrites
/// [`LAST_TEXT_RUN`], so the case's real cost and its first-attempt prefix
/// tier were lost. [`record_text_run_telemetry`] folds every call into this
/// snapshot: the FIRST call's `prefix_cache_hit`/`prefix_cache_source` is
/// preserved verbatim (the tier the case actually paid for), prefill/decode
/// sum via `saturating_add`, and token counts take the latest call. Cleared
/// only by [`reset_text_run_telemetry`].
static CAPTURE_TEXT_RUN: Mutex<Option<TextRunTelemetry>> = Mutex::new(None);

/// Store the latest run stats (debug harness only reads them). Also folds
/// the call into [`CAPTURE_TEXT_RUN`]: first call verbatim, later calls
/// keep the first attempt's prefix tier and sum the timings.
pub fn record_text_run_telemetry(telemetry: TextRunTelemetry) {
    if let Ok(mut slot) = LAST_TEXT_RUN.lock() {
        *slot = Some(telemetry);
    }
    if let Ok(mut acc) = CAPTURE_TEXT_RUN.lock() {
        let merged = match *acc {
            Some(existing) => TextRunTelemetry {
                prefill_ms: existing.prefill_ms.saturating_add(telemetry.prefill_ms),
                decode_ms: existing.decode_ms.saturating_add(telemetry.decode_ms),
                prompt_tokens: telemetry.prompt_tokens,
                generated_tokens: telemetry.generated_tokens,
                prefix_cache_hit: existing.prefix_cache_hit,
                prefix_cache_source: existing.prefix_cache_source,
            },
            None => telemetry,
        };
        *acc = Some(merged);
    }
}

/// The latest recorded text-run stats, or `None` when no run happened
/// since the last [`reset_text_run_telemetry`].
pub fn last_text_run_telemetry() -> Option<TextRunTelemetry> {
    let guard = LAST_TEXT_RUN
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    *guard
}

/// The reset-scoped capture accumulation: summed prefill/decode across
/// every engine call since the last [`reset_text_run_telemetry`], the
/// first call's prefix tier preserved, latest token counts. `None` when no
/// run happened since the last reset.
pub fn last_capture_text_run_telemetry() -> Option<TextRunTelemetry> {
    let guard = CAPTURE_TEXT_RUN
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    *guard
}

/// Clear both snapshots so the next read cannot mistake stale stats for a
/// fresh run.
pub fn reset_text_run_telemetry() {
    if let Ok(mut slot) = LAST_TEXT_RUN.lock() {
        *slot = None;
    }
    if let Ok(mut acc) = CAPTURE_TEXT_RUN.lock() {
        *acc = None;
    }
}

/// Generates completion text for a fully rendered `prompt`.
pub fn generate_text(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
) -> Result<String, InferenceError> {
    Ok(generate_measured(model_path, prompt, config, temperature)?.text)
}

/// Generates completion text with optional JSON-schema grammar enforcement
/// (Prompt v8 / Vision Gate strict structured output).
pub fn generate_text_with_schema(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    schema: Option<&str>,
) -> Result<String, InferenceError> {
    Ok(generate_measured_with_schema(model_path, prompt, config, temperature, schema)?.text)
}

/// Generates completion text using full [`DecodeOptions`] (retry grammar,
/// root JSON early-stop, and wall-clock deadline).
pub fn generate_text_with_options(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    options: DecodeOptions<'_>,
) -> Result<String, InferenceError> {
    Ok(generate_measured_with_options(model_path, prompt, config, temperature, options)?.text)
}

/// Build a sampler chain with an optional JSON schema grammar plus
/// temperature (or greedy) sampling. Loop protection comes from
/// JsonObjectTracker, tight max_tokens caps, the decode timeout, and the
/// GBNF grammar retry — not from repetition penalties.
pub(crate) fn build_sampler(
    model: &llama_cpp_2::model::LlamaModel,
    temperature: f32,
    schema: Option<&str>,
) -> Result<LlamaSampler, InferenceError> {
    let mut samplers = Vec::new();
    if let Some(schema) = schema {
        let grammar = llama_cpp_2::json_schema_to_grammar(schema)
            .map_err(|err| rejected(format!("json schema to grammar failed: {err}")))?;
        let grammar_sampler = LlamaSampler::grammar(model, &grammar, "root")
            .map_err(|err| rejected(format!("grammar sampler init failed: {err}")))?;
        samplers.push(grammar_sampler);
    }
    if temperature <= 0.01 {
        samplers.push(LlamaSampler::greedy());
    } else {
        samplers.push(LlamaSampler::temp(temperature));
        samplers.push(LlamaSampler::dist(42));
    }
    if samplers.len() == 1 {
        Ok(samplers.remove(0))
    } else {
        Ok(LlamaSampler::chain(samplers, false))
    }
}

/// Like [`generate_text`] but also returns load/prefill/decode timings
/// for the calibration bench.
pub fn generate_measured(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
) -> Result<GenerationStats, InferenceError> {
    generate_measured_with_schema(model_path, prompt, config, temperature, None)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct PrefillToken {
    pub(crate) pos: usize,
    pub(crate) is_last_token: bool,
}

/// Plan chunked prefill batches for `prompt_tokens[start..end]` at absolute
/// positions `start..end`; only the final token of the range gets
/// `is_last_token` (logits). `start == end` yields no batches.
pub(crate) fn prefill_batches_from(
    start: usize,
    end: usize,
    n_batch: usize,
) -> Vec<Vec<PrefillToken>> {
    let n_batch = n_batch.max(1);
    let mut batches = Vec::new();
    let mut pos = start;
    while pos < end {
        let batch_end = pos.saturating_add(n_batch).min(end);
        let batch = (pos..batch_end)
            .map(|token_pos| PrefillToken {
                pos: token_pos,
                is_last_token: token_pos + 1 == end,
            })
            .collect();
        batches.push(batch);
        pos = batch_end;
    }
    batches
}

pub(crate) fn prefill_batches(prompt_len: usize, n_batch: usize) -> Vec<Vec<PrefillToken>> {
    prefill_batches_from(0, prompt_len, n_batch)
}

/// Run planned prefill batches over `tokens` ([`PrefillToken::pos`] indexes
/// into it). Used for both full prompts and suffix-only prefills after a
/// prefix state restore.
fn run_prefill_batches(
    ctx: &mut LlamaContext<'_>,
    tokens: &[LlamaToken],
    batches: &[Vec<PrefillToken>],
) -> Result<(), InferenceError> {
    let batch_capacity = batches.iter().map(Vec::len).max().unwrap_or(1);
    let mut batch = LlamaBatch::new(batch_capacity, 1);
    for planned in batches {
        batch.clear();
        for entry in planned {
            let token_pos = i32::try_from(entry.pos).unwrap_or(i32::MAX);
            batch
                .add(tokens[entry.pos], token_pos, &[0], entry.is_last_token)
                .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        }
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp prefill failed: {err}")))?;
    }
    Ok(())
}

pub(crate) fn generate_measured_with_schema(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    schema: Option<&str>,
) -> Result<GenerationStats, InferenceError> {
    generate_measured_with_options(
        model_path,
        prompt,
        config,
        temperature,
        DecodeOptions {
            schema,
            stop_on_json_close: false,
            deadline: None,
        },
    )
}

pub(crate) fn generate_measured_with_options(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    options: DecodeOptions<'_>,
) -> Result<GenerationStats, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    let backend = backend()?;

    let load_started = Instant::now();
    let mut model_params = LlamaModelParams::default();
    if config.gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(config.gpu_layers).unwrap_or(u32::MAX));
    }
    let model = cached_model(backend, model_path, &model_params, config.gpu_layers)?;
    let vocab = model.vocab();

    let (decode, batch) = config.effective_threads();
    let ctx_params = LlamaContextParams::default()
        .with_n_ctx(NonZeroU32::new(config.n_ctx.max(64)))
        .with_n_threads(decode)
        .with_n_threads_batch(batch);
    let mut ctx = model
        .new_context(backend, ctx_params)
        .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;
    let load_ms = load_started.elapsed().as_millis() as u64;

    // ChatML special tokens (<|im_start|> etc.) must tokenize as
    // specials; plain text is unaffected by parse_special.
    let prompt_tokens = vocab.tokenize(prompt.as_bytes(), false, true);
    if prompt_tokens.is_empty() {
        return Err(InferenceError::Rejected(
            "empty prompt tokenized to nothing".to_owned(),
        ));
    }
    let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens.len());
    if budget == 0 {
        return Err(InferenceError::Rejected(format!(
            "prompt ({} tokens) does not fit the {}-token context",
            prompt_tokens.len(),
            config.n_ctx
        )));
    }
    let max_new = (config.max_tokens as usize).min(budget);

    let prefill_started = Instant::now();
    let n_batch = usize::try_from(ctx.n_batch()).unwrap_or(1).max(1);

    // ChatML system-prefix snapshot cache: every Stage 2 extraction prompt
    // shares the same SYSTEM_PROMPT block, so after the first capture later
    // captures restore the prefix state (KV cache + recurrent state via
    // `LlamaStateSeqFlags::empty()`) and prefill only the user suffix.
    // Fail-open: any capture/restore error falls back to full prefill. The
    // ENGINE_CACHE lock is never held across a decode/state call.
    let model_key = model_cache_key(model_path, config.gpu_layers);
    let n_ctx = config.n_ctx.max(64);
    let candidate_prefix: Option<Vec<LlamaToken>> =
        extract_chatml_system_prefix(prompt).and_then(|prefix_text| {
            let prefix_tokens = vocab.tokenize(prefix_text.as_bytes(), false, true);
            (prefix_tokens.len() >= MIN_PREFIX_CACHE_TOKENS
                && prompt_tokens.len() > prefix_tokens.len()
                && prompt_tokens.starts_with(&prefix_tokens))
            .then_some(prefix_tokens)
        });
    let cached_state = candidate_prefix.as_ref().and_then(|prefix_tokens| {
        ENGINE_CACHE
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .prefix
            .as_ref()
            .filter(|cached| {
                cached.model_key == model_key
                    && cached.n_ctx == n_ctx
                    && cached.prefix_tokens == *prefix_tokens
            })
            .map(|cached| cached.state.clone())
    });

    // Disk-tier inputs (fail-open): the configured cache dir plus the
    // deterministic key (model file stamp + gpu_layers + n_ctx + exact
    // prefix tokens + schema/binding tags). Computed only when a cacheable
    // prefix exists; any stat failure disables the disk tier for this run.
    let prefix_disk: Option<(PathBuf, String)> = candidate_prefix.as_ref().and_then(|tokens| {
        let dir = ENGINE_CACHE
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .prefix_cache_dir
            .clone()?;
        let (len, mtime) = model_file_stamp(model_path)?;
        let key = prefix_disk_key(model_path, len, mtime, config.gpu_layers, n_ctx, tokens);
        Some((dir, key))
    });

    let mut prefix_cache_hit = false;
    let mut prefix_cache_source: Option<&'static str> = None;
    match (candidate_prefix, cached_state) {
        // Tier 1 (RAM hit): restore the in-process snapshot and prefill
        // only the user suffix.
        (Some(prefix_tokens), Some(state)) => {
            match ctx.state_seq_set(&state, 0) {
                Ok(()) => {
                    let batches =
                        prefill_batches_from(prefix_tokens.len(), prompt_tokens.len(), n_batch);
                    run_prefill_batches(&mut ctx, &prompt_tokens, &batches)?;
                    prefix_cache_hit = true;
                    prefix_cache_source = Some("ram");
                }
                Err(_) => {
                    // Stale/incompatible snapshot (shape or n_ctx mismatch):
                    // clear the partial KV state, drop the entry, and fall
                    // through to full prefill below.
                    ctx.clear_kv_cache();
                    ENGINE_CACHE
                        .lock()
                        .unwrap_or_else(|poisoned| poisoned.into_inner())
                        .prefix = None;
                    run_prefill_batches(
                        &mut ctx,
                        &prompt_tokens,
                        &prefill_batches(prompt_tokens.len(), n_batch),
                    )?;
                }
            }
        }
        // RAM miss with a cacheable prefix: try the disk snapshot (Tier 2),
        // then fall through to the cold prefill + capture (Tier 3).
        (Some(prefix_tokens), None) => {
            let mut disk_restored = false;
            if let Some((dir, key)) = prefix_disk.as_ref() {
                let snapshot = dir.join(format!("{key}.bin"));
                if snapshot.is_file() {
                    // Safe llama-cpp-2 file API (no unsafe): load the saved
                    // state into seq 0 and read back its tokens.
                    match ctx.state_seq_load_file(&snapshot, 0, prefix_tokens.len()) {
                        // Strict verification: the loaded token slice must
                        // match the prefix exactly — anything else is a
                        // corrupt/incompatible file: clear the partial KV,
                        // delete the file, and fall through to cold miss.
                        Ok((loaded, _bytes)) if loaded == prefix_tokens => {
                            match ctx.state_seq_get(0, LlamaStateSeqFlags::empty()) {
                                Ok(state) => {
                                    // Promote to the RAM tier: subsequent
                                    // captures restore with a refcount bump.
                                    ENGINE_CACHE
                                        .lock()
                                        .unwrap_or_else(|poisoned| poisoned.into_inner())
                                        .prefix = Some(CachedPrefixState {
                                        model_key: model_key.clone(),
                                        n_ctx,
                                        prefix_tokens: prefix_tokens.clone(),
                                        state: Arc::new(state),
                                    });
                                    let suffix_batches = prefill_batches_from(
                                        prefix_tokens.len(),
                                        prompt_tokens.len(),
                                        n_batch,
                                    );
                                    run_prefill_batches(&mut ctx, &prompt_tokens, &suffix_batches)?;
                                    prefix_cache_hit = true;
                                    prefix_cache_source = Some("disk");
                                    disk_restored = true;
                                }
                                Err(_) => {
                                    ctx.clear_kv_cache();
                                    remove_prefix_snapshot_files(dir, key);
                                }
                            }
                        }
                        Err(_) | Ok((_, _)) => {
                            ctx.clear_kv_cache();
                            remove_prefix_snapshot_files(dir, key);
                        }
                    }
                }
            }
            if !disk_restored {
                // Tier 3 (cold miss): decode the prefix first so the snapshot
                // can be captured (fail-open on capture error), then continue
                // with the suffix — the same token stream as a full prefill,
                // just batch-split.
                let prefix_len = prefix_tokens.len();
                run_prefill_batches(
                    &mut ctx,
                    &prompt_tokens[..prefix_len],
                    &prefill_batches_from(0, prefix_len, n_batch),
                )?;
                if let Ok(state) = ctx.state_seq_get(0, LlamaStateSeqFlags::empty()) {
                    ENGINE_CACHE
                        .lock()
                        .unwrap_or_else(|poisoned| poisoned.into_inner())
                        .prefix = Some(CachedPrefixState {
                        model_key,
                        n_ctx,
                        prefix_tokens: prefix_tokens.clone(),
                        state: Arc::new(state),
                    });
                    // Persist the snapshot for the next process (invisible
                    // disk tier): create the dir lazily (defense in depth —
                    // a shell may hand us a path that does not exist yet),
                    // then atomic tmp+rename, prune to the two most recent
                    // files. Fail-open throughout: a failed mkdir/save just
                    // skips the disk tier for this run.
                    if let Some((dir, key)) = prefix_disk.as_ref()
                        && std::fs::create_dir_all(dir).is_ok()
                    {
                        let tmp = dir.join(format!("{key}.bin.tmp"));
                        match ctx.state_seq_save_file(&tmp, 0, &prefix_tokens) {
                            Ok(_) => {
                                let target = dir.join(format!("{key}.bin"));
                                match std::fs::rename(&tmp, &target) {
                                    Ok(()) => prune_prefix_snapshots(dir, PREFIX_DISK_KEEP_FILES),
                                    Err(_) => {
                                        let _ = std::fs::remove_file(&tmp);
                                    }
                                }
                            }
                            Err(_) => {
                                let _ = std::fs::remove_file(&tmp);
                            }
                        }
                    }
                }
                prefix_cache_source = Some("miss");
                let suffix_batches = prefill_batches_from(prefix_len, prompt_tokens.len(), n_batch);
                run_prefill_batches(&mut ctx, &prompt_tokens, &suffix_batches)?;
            }
        }
        // No cacheable prefix (or a too-short prompt): plain full prefill.
        (None, _) => {
            run_prefill_batches(
                &mut ctx,
                &prompt_tokens,
                &prefill_batches(prompt_tokens.len(), n_batch),
            )?;
        }
    }
    let prefill_ms = prefill_started.elapsed().as_millis() as u64;

    let mut sampler = build_sampler(&model, temperature, options.schema)?;
    let mut json_tracker = options.stop_on_json_close.then(JsonObjectTracker::new);
    let mut piece_buf = Vec::with_capacity(16);

    // Cooperative cancel (Stop in the inspector): sampled once when this
    // run's decode starts and checked per step, so a Stop aimed at an
    // earlier run never cancels this one (see `crate::cancel`). Halting
    // here returns the partial text as `Ok` — cancellation is never an
    // error — and the caller's write guard drops the discarded result.
    let cancel = crate::CancelToken::snapshot();

    let decode_started = Instant::now();
    let mut output: Vec<llama_cpp_2::token::LlamaToken> = Vec::new();
    let mut first_token_ms = prefill_ms;
    // One reused batch across decode steps (no per-token FFI
    // alloc/drop), and the final token never pays for a forward
    // pass: ctx is dropped right after the loop, so decoding the
    // last token would be pure waste.
    let mut next = LlamaBatch::new(1, 1);
    for step in 0..max_new {
        // A deadline miss returns the honest partial numbers, not zeros:
        // the harness needs to see the prefill/decode time this run
        // actually burned before it fell back.
        if let Err(err) = check_decode_deadline(options.deadline) {
            record_text_run_telemetry(TextRunTelemetry {
                prefill_ms,
                decode_ms: decode_started.elapsed().as_millis() as u64,
                prompt_tokens: prompt_tokens.len(),
                generated_tokens: output.len(),
                prefix_cache_hit,
                prefix_cache_source,
            });
            return Err(err);
        }
        if cancel.cancelled() {
            break;
        }
        // `LlamaSampler::sample` calls `llama_sampler_accept` internally; calling
        // `sampler.accept(token)` again double-feeds grammar samplers and aborts
        // with `GGML_ASSERT(!stacks.empty())`.
        let token = sampler.sample(&ctx, -1);
        if vocab.is_eog(token) {
            break;
        }
        if output.is_empty() {
            first_token_ms = prefill_ms + decode_started.elapsed().as_millis() as u64;
        }
        output.push(token);
        if let Some(tracker) = json_tracker.as_mut() {
            piece_buf.clear();
            vocab.token_to_piece_into(token, &mut piece_buf, false, None);
            if tracker.push_bytes(&piece_buf) {
                break;
            }
        }
        if step + 1 >= max_new {
            break;
        }
        // Generation-step tokens continue at position prompt_len + i
        // (`add_sequence` always starts at 0, which llama.cpp rejects
        // once the KV cache is non-empty — spike finding).
        let pos = i32::try_from(prompt_tokens.len() + output.len() - 1).unwrap_or(i32::MAX);
        next.clear();
        next.add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut next)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
    }
    let decode_ms = decode_started.elapsed().as_millis() as u64;

    let bytes = vocab.detokenize(&output, true, false);
    let text = String::from_utf8_lossy(&bytes).into_owned();
    record_text_run_telemetry(TextRunTelemetry {
        prefill_ms,
        decode_ms,
        prompt_tokens: prompt_tokens.len(),
        generated_tokens: output.len(),
        prefix_cache_hit,
        prefix_cache_source,
    });
    Ok(GenerationStats {
        text,
        prompt_tokens: prompt_tokens.len(),
        generated_tokens: output.len(),
        load_ms,
        prefill_ms,
        decode_ms,
        time_to_first_token_ms: first_token_ms,
    })
}

pub(crate) fn rejected(message: String) -> InferenceError {
    InferenceError::Rejected(message)
}

/// Streams one grounded Ask Vault turn (ADR-0109 §5): the same cached
/// model, context, prefill, and [`build_sampler`] sampling as
/// [`generate_measured_with_options`], except every decoded token is
/// handed to `on_token` as soon as it forms complete UTF-8 (incomplete
/// multi-byte tails stay buffered for the next token). When `on_token`
/// returns `false` (user stop / session reset), decoding halts cleanly
/// and the partial text accumulated so far is returned as `Ok` —
/// cancellation is never an error. Deliberately lean: no prefix-snapshot
/// cache, no JSON tracking, no telemetry — one short conversational turn.
pub fn stream_text_with_callback(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    on_token: &mut dyn FnMut(&str) -> bool,
) -> Result<String, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    let backend = backend()?;

    let mut model_params = LlamaModelParams::default();
    if config.gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(config.gpu_layers).unwrap_or(u32::MAX));
    }
    let model = cached_model(backend, model_path, &model_params, config.gpu_layers)?;
    let vocab = model.vocab();

    let (decode, batch) = config.effective_threads();
    let ctx_params = LlamaContextParams::default()
        .with_n_ctx(NonZeroU32::new(config.n_ctx.max(64)))
        .with_n_threads(decode)
        .with_n_threads_batch(batch);
    let mut ctx = model
        .new_context(backend, ctx_params)
        .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;

    // ChatML special tokens (<|im_start|> etc.) must tokenize as
    // specials; plain text is unaffected by parse_special.
    let prompt_tokens = vocab.tokenize(prompt.as_bytes(), false, true);
    if prompt_tokens.is_empty() {
        return Err(InferenceError::Rejected(
            "empty prompt tokenized to nothing".to_owned(),
        ));
    }
    let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens.len());
    if budget == 0 {
        return Err(InferenceError::Rejected(format!(
            "prompt ({} tokens) does not fit the {}-token context",
            prompt_tokens.len(),
            config.n_ctx
        )));
    }
    let max_new = (config.max_tokens as usize).min(budget);

    let n_batch = usize::try_from(ctx.n_batch()).unwrap_or(1).max(1);
    run_prefill_batches(
        &mut ctx,
        &prompt_tokens,
        &prefill_batches(prompt_tokens.len(), n_batch),
    )?;

    let mut sampler = build_sampler(&model, temperature, None)?;
    let mut accumulated = String::new();
    // Byte buffer for token pieces: llama.cpp may split a multi-byte
    // UTF-8 character across tokens, so only complete sequences are
    // emitted and an incomplete tail waits for the next token.
    let mut pending: Vec<u8> = Vec::new();
    let mut piece_buf = Vec::with_capacity(16);
    let mut stopped = false;
    // One reused batch across decode steps (no per-token FFI
    // alloc/drop), mirroring the measured path.
    let mut next = LlamaBatch::new(1, 1);
    for step in 0..max_new {
        // `LlamaSampler::sample` calls `llama_sampler_accept` internally.
        let token = sampler.sample(&ctx, -1);
        if vocab.is_eog(token) {
            break;
        }
        piece_buf.clear();
        vocab.token_to_piece_into(token, &mut piece_buf, false, None);
        pending.extend_from_slice(&piece_buf);
        // Resolve the buffer to an owned piece first so the borrow ends
        // before `pending.clear()`: complete UTF-8 emits, an incomplete
        // multi-byte tail stays buffered for the next token, and
        // genuinely invalid bytes flush lossily once.
        let piece = match std::str::from_utf8(&pending) {
            Ok(text) => Some(text.to_owned()),
            Err(err) if err.error_len().is_none() => None,
            Err(_) => Some(String::from_utf8_lossy(&pending).into_owned()),
        };
        if let Some(text) = piece {
            pending.clear();
            if !text.is_empty() {
                accumulated.push_str(&text);
                if !on_token(&text) {
                    stopped = true;
                    break;
                }
            }
        }
        if step + 1 >= max_new {
            break;
        }
        // Generation-step tokens continue at position prompt_len + i
        // (`add_sequence` always starts at 0, which llama.cpp rejects
        // once the KV cache is non-empty).
        let pos = i32::try_from(prompt_tokens.len() + step).unwrap_or(i32::MAX);
        next.clear();
        next.add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut next)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
    }
    if !stopped && !pending.is_empty() {
        let text = String::from_utf8_lossy(&pending).into_owned();
        accumulated.push_str(&text);
        let _ = on_token(&text);
    }
    Ok(accumulated)
}

/// Serializes the synthetic-GGUF tests that share the process-wide
/// ENGINE_CACHE (resident model, projector, prefix snapshot) so parallel
/// cargo test threads cannot unload/reload each other's state
/// mid-assertion. Lives at module scope so every submodule's tests share
/// one lock.
#[cfg(test)]
pub(crate) static ENGINE_TEST_LOCK: Mutex<()> = Mutex::new(());

#[cfg(test)]
pub(crate) fn lock_engine_test() -> std::sync::MutexGuard<'static, ()> {
    ENGINE_TEST_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Reset-scoped accumulator, (miss + ram) retry: first call stored
    /// verbatim, retry keeps Attempt 1's tier, sums prefill/decode, takes
    /// the latest token counts — while `last_text_run_telemetry()` still
    /// returns the last individual call untouched.
    #[test]
    fn capture_accumulator_miss_then_ram_retry_folds_case_totals() {
        let _engine_guard = lock_engine_test();
        reset_text_run_telemetry();
        let miss = TextRunTelemetry {
            prefill_ms: 900,
            decode_ms: 400,
            prompt_tokens: 640,
            generated_tokens: 120,
            prefix_cache_hit: false,
            prefix_cache_source: Some("miss"),
        };
        let ram = TextRunTelemetry {
            prefill_ms: 30,
            decode_ms: 110,
            prompt_tokens: 655,
            generated_tokens: 98,
            prefix_cache_hit: true,
            prefix_cache_source: Some("ram"),
        };
        record_text_run_telemetry(miss);
        let acc = last_capture_text_run_telemetry().expect("first call folds verbatim");
        assert_eq!(acc, miss, "first call must store verbatim");
        assert_eq!(
            last_text_run_telemetry(),
            Some(miss),
            "single-call semantics untouched"
        );

        record_text_run_telemetry(ram);
        let acc = last_capture_text_run_telemetry().expect("retry folds");
        assert_eq!(acc.prefill_ms, 930);
        assert_eq!(acc.decode_ms, 510);
        assert_eq!(acc.prompt_tokens, 655, "latest call's tokens win");
        assert_eq!(acc.generated_tokens, 98);
        assert!(!acc.prefix_cache_hit, "Attempt 1 tier preserved");
        assert_eq!(
            acc.prefix_cache_source,
            Some("miss"),
            "Attempt 1 tier preserved"
        );
        assert_eq!(
            last_text_run_telemetry(),
            Some(ram),
            "single-call semantics untouched"
        );

        reset_text_run_telemetry();
        assert_eq!(
            last_capture_text_run_telemetry(),
            None,
            "reset clears accumulator"
        );
        assert_eq!(last_text_run_telemetry(), None, "reset clears snapshot");
    }

    /// Reset-scoped accumulator, (disk + ram) retry: the case's honest
    /// first-attempt tier stays `disk` (the restore it actually paid for)
    /// even though the retry hit RAM.
    #[test]
    fn capture_accumulator_disk_then_ram_retry_preserves_first_tier() {
        let _engine_guard = lock_engine_test();
        reset_text_run_telemetry();
        let disk = TextRunTelemetry {
            prefill_ms: 45,
            decode_ms: 90,
            prompt_tokens: 640,
            generated_tokens: 120,
            prefix_cache_hit: true,
            prefix_cache_source: Some("disk"),
        };
        let ram = TextRunTelemetry {
            prefill_ms: 12,
            decode_ms: 40,
            prompt_tokens: 655,
            generated_tokens: 98,
            prefix_cache_hit: true,
            prefix_cache_source: Some("ram"),
        };
        record_text_run_telemetry(disk);
        record_text_run_telemetry(ram);
        let acc = last_capture_text_run_telemetry().expect("retry folds");
        assert_eq!(acc.prefill_ms, 57);
        assert_eq!(acc.decode_ms, 130);
        assert_eq!(acc.prompt_tokens, 655);
        assert_eq!(acc.generated_tokens, 98);
        assert!(acc.prefix_cache_hit);
        assert_eq!(
            acc.prefix_cache_source,
            Some("disk"),
            "Attempt 1 disk tier must survive the RAM retry"
        );
        assert_eq!(
            last_text_run_telemetry(),
            Some(ram),
            "single-call semantics untouched"
        );
        reset_text_run_telemetry();
    }

    #[test]
    fn prompt_v8_and_vision_gate_schemas_convert_to_grammar() {
        for schema in [
            crate::prompt::EXTRACTION_JSON_SCHEMA,
            crate::prompt::VISION_GATE_JSON_SCHEMA,
        ] {
            let grammar = llama_cpp_2::json_schema_to_grammar(schema)
                .expect("schema must convert to llama.cpp grammar");
            assert!(grammar.contains("root"));
        }
    }

    #[test]
    fn prefill_chunks_by_n_batch_and_marks_only_final_token_logits() {
        let batches = prefill_batches(5000, 2048);
        assert_eq!(batches.len(), 3);
        let ranges: Vec<(usize, usize)> = batches
            .iter()
            .map(|batch| (batch[0].pos, batch[batch.len() - 1].pos + 1))
            .collect();
        assert_eq!(ranges, vec![(0, 2048), (2048, 4096), (4096, 5000)]);
        assert_eq!(
            batches.iter().map(Vec::len).collect::<Vec<_>>(),
            vec![2048, 2048, 904]
        );
        let mut expected_pos = 0usize;
        for batch in &batches {
            for entry in batch {
                assert_eq!(entry.pos, expected_pos);
                assert_eq!(entry.is_last_token, expected_pos == 4999);
                expected_pos += 1;
            }
        }
        assert_eq!(expected_pos, 5000);

        // n_batch = 0 is clamped to 1 so each chunk still advances.
        let tiny = prefill_batches(3, 0);
        assert_eq!(tiny.len(), 3);
        assert_eq!(tiny.iter().map(Vec::len).collect::<Vec<_>>(), vec![1, 1, 1]);
        assert!(!tiny[0][0].is_last_token);
        assert!(!tiny[1][0].is_last_token);
        assert!(tiny[2][0].is_last_token);
    }

    #[test]
    fn prefill_batches_from_offsets_and_last_token_math() {
        // Suffix range 10..25 in chunks of 4: positions stay absolute and
        // only the final token of the range carries logits.
        let batches = prefill_batches_from(10, 25, 4);
        let ranges: Vec<(usize, usize)> = batches
            .iter()
            .map(|batch| (batch[0].pos, batch[batch.len() - 1].pos + 1))
            .collect();
        assert_eq!(ranges, vec![(10, 14), (14, 18), (18, 22), (22, 25)]);
        assert_eq!(
            batches.iter().map(Vec::len).collect::<Vec<_>>(),
            vec![4, 4, 4, 3]
        );
        let mut pos = 10usize;
        for batch in &batches {
            for entry in batch {
                assert_eq!(entry.pos, pos);
                assert_eq!(entry.is_last_token, pos == 24);
                pos += 1;
            }
        }
        // Empty range yields no batches; n_batch clamps like the full path.
        assert!(prefill_batches_from(5, 5, 4).is_empty());
        assert_eq!(prefill_batches_from(0, 3, 0).len(), 3);
        // Wrapper parity with the explicit full-range call.
        assert_eq!(
            prefill_batches(5000, 2048),
            prefill_batches_from(0, 5000, 2048)
        );
    }

    #[test]
    fn effective_threads_resolves_decode_batch_pairs_and_clamps() {
        // Explicit split: decode 2, batch 4.
        let split = LlamaConfig {
            threads: 2,
            threads_batch: 4,
            ..LlamaConfig::default()
        };
        assert_eq!(split.effective_threads(), (2, 4));
        // Pre-split config (threads_batch = 0) falls back to decode.
        let legacy = LlamaConfig {
            threads: 2,
            threads_batch: 0,
            ..LlamaConfig::default()
        };
        assert_eq!(legacy.effective_threads(), (2, 2));
        // Clamp bounds: below 1 and above 16 are normalized.
        let low = LlamaConfig {
            threads: 0,
            threads_batch: 0,
            ..LlamaConfig::default()
        };
        assert_eq!(low.effective_threads(), (1, 1));
        let high = LlamaConfig {
            threads: 32,
            threads_batch: 32,
            ..LlamaConfig::default()
        };
        assert_eq!(high.effective_threads(), (16, 16));
        // Default config is symmetric.
        assert_eq!(LlamaConfig::default().effective_threads(), (4, 4));
    }

    #[test]
    fn json_object_tracker_handles_whitespace_nesting_strings_and_escapes() {
        let mut t = JsonObjectTracker::new();
        assert!(!t.push_str("  \n\t"));
        assert!(!t.push_str("{\"title\":\"text with } brace\""));
        assert!(!t.push_str(",\"escaped\":\"\\\"}\""));
        assert!(!t.push_str(",\"extracted_tasks\":[{\"title\":\"Pay bill\"}]"));
        assert!(!t.push_str(",\"slash\":\"\\\\\""));
        assert!(t.push_str("}"));
        // Once closed, subsequent chunks stay closed.
        assert!(t.push_str(" trailing junk"));
    }

    #[test]
    fn check_decode_deadline_rejects_elapsed_and_accepts_future() {
        assert!(check_decode_deadline(None).is_ok());
        assert!(check_decode_deadline(Some(Instant::now() + Duration::from_secs(60))).is_ok());
        assert!(matches!(
            check_decode_deadline(Some(Instant::now() - Duration::from_millis(1))),
            Err(InferenceError::Timeout(_))
        ));
    }

    /// Every tape stage schema converts to a GBNF grammar with the `root`
    /// rule the sampler asks for: the grammar retry only helps when the
    /// conversion itself succeeds (a failed build is a Rejected error the
    /// ladder cannot recover from).
    #[test]
    fn tape_schemas_convert_to_llama_grammar() {
        for schema in [
            crate::prompt::TAPE_CLASSIFY_JSON_SCHEMA,
            crate::prompt::MEETING_MAP_JSON_SCHEMA,
            crate::prompt::MEETING_REDUCE_JSON_SCHEMA,
        ] {
            let grammar = llama_cpp_2::json_schema_to_grammar(schema)
                .unwrap_or_else(|err| panic!("grammar build failed: {err}"));
            assert!(
                grammar.contains("root"),
                "grammar has no root rule: {grammar}"
            );
        }
    }
}
