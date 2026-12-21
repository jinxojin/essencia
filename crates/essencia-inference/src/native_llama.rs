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

use std::num::NonZeroU32;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant, UNIX_EPOCH};

use llama_cpp_2::context::LlamaContext;
use llama_cpp_2::context::params::LlamaContextParams;
use llama_cpp_2::context::session::{LlamaStateSeqFlags, SeqState};
use llama_cpp_2::llama_backend::LlamaBackend;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::mtmd::{MtmdBitmap, MtmdContext, MtmdContextParams, MtmdInputText};
use llama_cpp_2::sampling::LlamaSampler;
use llama_cpp_2::token::LlamaToken;

use crate::bench::{BackendBench, BackendKind};
use crate::extraction::InferenceError;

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

fn backend() -> Result<&'static LlamaBackend, InferenceError> {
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

fn unavailable(message: String) -> InferenceError {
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
fn check_decode_deadline(deadline: Option<Instant>) -> Result<(), InferenceError> {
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

/// Single-entry resident-model + vision-projector cache (ADR-0011): keeping
/// both inside one mutex enforces drop order (`mtmd` always drops before
/// `model`) and makes [`unload_text_engine`] atomic.
struct CachedTextModel {
    key: String,
    model: Arc<llama_cpp_2::model::LlamaModel>,
}

struct CachedMtmdContext {
    key: String,
    ctx: MtmdContext,
}

/// One SYSTEM_PROMPT prefix snapshot: the ChatML system-block token prefix
/// plus its full sequence state (KV cache AND recurrent/GatedDeltaNet state,
/// captured with [`LlamaStateSeqFlags::empty()`]). `Arc<SeqState>` keeps a
/// cache hit a refcount bump instead of copying megabytes of state per
/// capture. Single-entry: RAM stays mutually exclusive with the resident
/// model (ADR-0011), and [`unload_text_engine`] frees it atomically.
struct CachedPrefixState {
    model_key: String,
    n_ctx: u32,
    prefix_tokens: Vec<LlamaToken>,
    state: Arc<SeqState>,
}

struct EngineCache {
    text: Option<CachedTextModel>,
    mtmd: Option<CachedMtmdContext>,
    prefix: Option<CachedPrefixState>,
    /// App-provided directory for the disk tier of the prefix snapshot
    /// (`<key>.bin` files). `None` (default) disables the disk tier —
    /// RAM-only behavior, exactly as before the disk cache existed.
    prefix_cache_dir: Option<PathBuf>,
}

static ENGINE_CACHE: Mutex<EngineCache> = Mutex::new(EngineCache {
    text: None,
    mtmd: None,
    prefix: None,
    prefix_cache_dir: None,
});

/// Hard schema tag for the disk snapshot format. Fed into the cache key,
/// so a format change invalidates every older `.bin` file by construction.
const PREFIX_DISK_SCHEMA_V1: &str = "PREFIX_DISK_SCHEMA_V1";

/// Pinned llama-cpp-2 binding version tag (bump together with the
/// dependency): a binding change can alter the state-file layout, and the
/// tag in the key guarantees an old file is never loaded across it.
const LLAMA_CPP_2_VERSION_TAG: &str = "0.1.161";

/// Disk snapshots kept after a successful save: the most recent N `.bin`
/// files (older ones pruned). Two is plenty — one per active model key.
const PREFIX_DISK_KEEP_FILES: usize = 2;

/// Smallest tokenized system block worth snapshotting. Tiny prompts (the
/// `2 + 2` bench probe and similar) stay below this so they never evict the
/// real SYSTEM_PROMPT snapshot.
const MIN_PREFIX_CACHE_TOKENS: usize = 64;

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

/// Extract the cacheable ChatML system block: everything from the prompt
/// start through the `<|im_end|>\n<|im_start|>user\n` marker that opens the
/// user turn (inclusive). `None` when the prompt does not open with a system
/// block or carries no user-turn marker.
fn extract_chatml_system_prefix(prompt: &str) -> Option<&str> {
    const SYSTEM_OPEN: &str = "<|im_start|>system\n";
    const USER_TURN_OPEN: &str = "<|im_end|>\n<|im_start|>user\n";
    let rest = prompt.strip_prefix(SYSTEM_OPEN)?;
    let idx = rest.find(USER_TURN_OPEN)?;
    Some(&prompt[..SYSTEM_OPEN.len() + idx + USER_TURN_OPEN.len()])
}

// -- Disk tier of the SYSTEM_PROMPT prefix cache --------------------------
//
// Tier 2 underneath the RAM snapshot: after a cold prefix prefill the
// captured state is saved to `<prefix_cache_dir>/<key>.bin` with the safe
// llama-cpp-2 file APIs (`state_seq_save_file` / `state_seq_load_file` —
// zero unsafe here), so a process restart (or the 120 s idle unload, which
// is RAM-only by design) reloads the prefix in milliseconds instead of
// re-prefilling the whole system block. Everything fails open: any error,
// mismatch, or missing file drops through to the cold-miss branch.

/// Dual-seed 64-bit FNV-1a over `input`: two independent streams (different
/// offset bases and primes) combined into a 128-bit key. Deterministic,
/// allocation-light, stdlib-only — no hash dependency.
fn fnv1a_pair(input: &[u8]) -> (u64, u64) {
    const PRIME_A: u64 = 0x0000_0100_0000_01B3;
    const OFFSET_A: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME_B: u64 = 0x0000_0001_0000_0119;
    const OFFSET_B: u64 = 0x9e37_79b9_7f4a_7c15;
    let mut h1 = OFFSET_A;
    let mut h2 = OFFSET_B;
    for byte in input {
        h1 ^= u64::from(*byte);
        h1 = h1.wrapping_mul(PRIME_A);
        h2 ^= u64::from(*byte);
        h2 = h2.wrapping_mul(PRIME_B);
    }
    (h1, h2)
}

/// Deterministic disk snapshot key (32 hex chars = dual 64-bit FNV-1a):
/// schema tag + binding version tag + canonical model path + file length +
/// mtime + gpu_layers + n_ctx + the exact prefix token slice. Pure — the
/// invalidation tests below pin every input.
fn prefix_disk_key(
    model_path: &str,
    model_len: u64,
    model_mtime_nanos: u128,
    gpu_layers: i32,
    n_ctx: u32,
    prefix_tokens: &[LlamaToken],
) -> String {
    let mut input: Vec<u8> = Vec::with_capacity(128 + prefix_tokens.len() * 4);
    input.extend_from_slice(PREFIX_DISK_SCHEMA_V1.as_bytes());
    input.push(0);
    input.extend_from_slice(LLAMA_CPP_2_VERSION_TAG.as_bytes());
    input.push(0);
    input.extend_from_slice(model_path.as_bytes());
    input.push(0);
    input.extend_from_slice(&model_len.to_le_bytes());
    input.extend_from_slice(&model_mtime_nanos.to_le_bytes());
    input.extend_from_slice(&gpu_layers.to_le_bytes());
    input.extend_from_slice(&n_ctx.to_le_bytes());
    input.push(0);
    for token in prefix_tokens {
        input.extend_from_slice(&token.0.to_le_bytes());
    }
    let (h1, h2) = fnv1a_pair(&input);
    format!("{h1:016x}{h2:016x}")
}

/// Length + mtime (nanos since epoch) of the model file: two of the key
/// inputs that must change whenever the GGUF on disk changes. `None` when
/// the file cannot be stat'ed (fail-open: caller skips the disk tier).
fn model_file_stamp(model_path: &str) -> Option<(u64, u128)> {
    let meta = std::fs::metadata(model_path).ok()?;
    let mtime = meta
        .modified()
        .ok()?
        .duration_since(UNIX_EPOCH)
        .ok()?
        .as_nanos();
    Some((meta.len(), mtime))
}

/// Both file names the disk tier owns for one key: the snapshot itself and
/// the atomic-write staging file (`<key>.bin.tmp` renamed onto `<key>.bin`).
fn prefix_snapshot_files(dir: &Path, key: &str) -> [PathBuf; 2] {
    let bin = dir.join(format!("{key}.bin"));
    let tmp = dir.join(format!("{key}.bin.tmp"));
    [bin, tmp]
}

/// Delete one key's snapshot + staging file. Used on every fail-open path
/// (corrupt/truncated/mismatched file) and by [`clear_prefix_cache`].
fn remove_prefix_snapshot_files(dir: &Path, key: &str) {
    for file in prefix_snapshot_files(dir, key) {
        let _ = std::fs::remove_file(&file);
    }
}

/// Prune the disk tier down to the `keep` most recent `.bin` snapshots
/// (mtime, filename tie-break for determinism). Staging `.tmp` files are
/// never counted. Best-effort: pruning failures are ignored — the next
/// save prunes again.
fn prune_prefix_snapshots(dir: &Path, keep: usize) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let mut snaps: Vec<(PathBuf, std::time::SystemTime)> = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("bin") {
            continue;
        }
        let mtime = entry
            .metadata()
            .and_then(|m| m.modified())
            .unwrap_or(UNIX_EPOCH);
        snaps.push((path, mtime));
    }
    if snaps.len() <= keep {
        return;
    }
    snaps.sort_by(|(a_path, a_mtime), (b_path, b_mtime)| {
        b_mtime.cmp(a_mtime).then_with(|| a_path.cmp(b_path))
    });
    for (path, _) in snaps.into_iter().skip(keep) {
        let _ = std::fs::remove_file(&path);
    }
}

/// Point the disk tier at `dir` (app-owned cache directory; if it does
/// not exist yet, the first snapshot save creates it lazily). `None`
/// disables the disk tier — RAM-only behavior.
pub fn set_prefix_cache_dir(dir: Option<PathBuf>) {
    ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .prefix_cache_dir = dir;
}

/// Debug reset hook (DEBUG_CAPTURE `clear_cache` only): drops the RAM
/// snapshot AND every `.bin`/`.tmp` file under the configured cache dir.
/// Distinct from [`unload_text_engine`], which is RAM-only by design so
/// the 120 s idle unload preserves the disk snapshot for instant reload.
pub fn clear_prefix_cache() {
    let dir = ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .prefix_cache_dir
        .clone();
    if let Some(dir) = &dir {
        remove_prefix_snapshot_files_in(dir);
    }
    ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .prefix = None;
}

/// Delete every `.bin`/`.tmp` snapshot file under `dir` (the debug
/// reset's disk half; best-effort per file).
fn remove_prefix_snapshot_files_in(dir: &Path) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let ok_ext = matches!(
            path.extension().and_then(|e| e.to_str()),
            Some("bin") | Some("tmp")
        );
        if ok_ext && path.is_file() {
            let _ = std::fs::remove_file(&path);
        }
    }
}

fn model_cache_key(model_path: &str, gpu_layers: i32) -> String {
    format!("{model_path}|gpu={gpu_layers}")
}

fn mtmd_cache_key(model_key: &str, mmproj_path: &str, threads: i32) -> String {
    format!("{model_key}|mmproj={mmproj_path}|t={threads}")
}

fn cached_model(
    backend: &LlamaBackend,
    model_path: &str,
    params: &LlamaModelParams,
    gpu_layers: i32,
) -> Result<Arc<llama_cpp_2::model::LlamaModel>, InferenceError> {
    let key = model_cache_key(model_path, gpu_layers);
    let mut guard = ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let hit = guard
        .text
        .as_ref()
        .filter(|cached| cached.key == key)
        .map(|cached| cached.model.clone());
    if let Some(model) = hit {
        return Ok(model);
    }
    let model = Arc::new(load_model(backend, model_path, params)?);
    // Drop any cached vision projector and prefix snapshot before replacing
    // its backing model — the snapshot's state belongs to the old model.
    guard.mtmd = None;
    guard.prefix = None;
    guard.text = Some(CachedTextModel {
        key,
        model: model.clone(),
    });
    Ok(model)
}

fn take_or_load_mtmd(
    model_key: &str,
    model: &llama_cpp_2::model::LlamaModel,
    mmproj_path: &str,
    gpu_layers: i32,
    threads: i32,
) -> Result<(String, MtmdContext), InferenceError> {
    let key = mtmd_cache_key(model_key, mmproj_path, threads);
    {
        let mut guard = ENGINE_CACHE
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(cached) = guard.mtmd.take() {
            if cached.key == key {
                return Ok((key, cached.ctx));
            }
            drop(cached);
        }
    }
    let mtmd_params = MtmdContextParams {
        use_gpu: gpu_layers > 0,
        n_threads: threads,
        ..Default::default()
    };
    let mtmd_ctx = MtmdContext::init_from_file(mmproj_path, model, &mtmd_params)
        .map_err(|err| rejected(format!("vision projector failed to load: {err}")))?;
    Ok((key, mtmd_ctx))
}

fn restore_mtmd(model_key: &str, key: String, ctx: MtmdContext) {
    let mut guard = ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if guard
        .text
        .as_ref()
        .is_some_and(|cached| cached.key == model_key)
    {
        guard.mtmd = Some(CachedMtmdContext { key, ctx });
    }
}

/// Pre-warms the resident text model (ADR-0011) so the next generation
/// skips the load. No-op cost when already warm for this path.
pub fn warm_text_engine(model_path: &str, gpu_layers: i32) -> Result<(), InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    let backend = backend()?;
    let mut model_params = LlamaModelParams::default();
    if gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(gpu_layers).unwrap_or(u32::MAX));
    }
    cached_model(backend, model_path, &model_params, gpu_layers)?;
    Ok(())
}

/// Drops the resident text model, cached vision projector, and prefix
/// snapshot, freeing RAM (ADR-0011 unload). Always drops `mtmd` before
/// `text`.
pub fn unload_text_engine() {
    let mut guard = ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard.mtmd = None;
    guard.text = None;
    guard.prefix = None;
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
fn build_sampler(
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
struct PrefillToken {
    pos: usize,
    is_last_token: bool,
}

/// Plan chunked prefill batches for `prompt_tokens[start..end]` at absolute
/// positions `start..end`; only the final token of the range gets
/// `is_last_token` (logits). `start == end` yields no batches.
fn prefill_batches_from(start: usize, end: usize, n_batch: usize) -> Vec<Vec<PrefillToken>> {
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

fn prefill_batches(prompt_len: usize, n_batch: usize) -> Vec<Vec<PrefillToken>> {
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

fn generate_measured_with_schema(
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

fn generate_measured_with_options(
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

    let decode_started = Instant::now();
    let mut output: Vec<llama_cpp_2::token::LlamaToken> = Vec::new();
    let mut first_token_ms = prefill_ms;
    // One reused batch across decode steps (no per-token FFI
    // alloc/drop), and the final token never pays for a forward
    // pass: ctx is dropped right after the loop, so decoding the
    // last token would be pure waste.
    let mut next = LlamaBatch::new(1, 1);
    for step in 0..max_new {
        check_decode_deadline(options.deadline)?;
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

/// Image token budget guard (mobile CPU ViT tuning): cap total pixels at
/// 896² so worst-case ViT compute and memory stay fixed, and allow a
/// 1344 px long side so tall 20:9 phone screenshots scale by the pixel
/// cap (~599×1339 for a 1080×2412 capture) instead of being crushed to
/// 401×896 by the old side cap — nearly 1.5× sharper text within the
/// exact same pixel budget.
pub const MAX_IMAGE_SIDE: u32 = 1344;
pub const MAX_IMAGE_PIXELS: u64 = 896 * 896;

/// Bilinear downscale of packed RGB24 pixels to fit the vision budget.
/// Pure; unit-tested. Pixel-center sampling averages neighboring samples
/// so 1-2 px UI text stays legible where nearest-neighbor aliasing drops
/// it to a single hard sample.
pub fn downscale_rgb_limit(
    nx: u32,
    ny: u32,
    rgb: &[u8],
    max_side: u32,
    max_pixels: u64,
) -> (u32, u32, Vec<u8>) {
    let pixels = u64::from(nx) * u64::from(ny);
    if nx == 0 || ny == 0 || rgb.len() < (pixels as usize) * 3 {
        return (nx, ny, rgb.to_vec());
    }
    if nx.max(ny) <= max_side && pixels <= max_pixels {
        return (nx, ny, rgb.to_vec());
    }
    let scale_side = f64::from(max_side) / f64::from(nx.max(ny));
    let scale_pixels = (max_pixels as f64 / pixels as f64).sqrt();
    let scale = scale_side.min(scale_pixels).min(1.0);
    let new_nx = ((f64::from(nx) * scale) as u32).max(1);
    let new_ny = ((f64::from(ny) * scale) as u32).max(1);
    let mut out = vec![0u8; (new_nx * new_ny * 3) as usize];
    let max_x = nx as usize - 1;
    let max_y = ny as usize - 1;
    for y in 0..new_ny {
        let src_y = ((f64::from(y) + 0.5) * f64::from(ny) / f64::from(new_ny) - 0.5)
            .clamp(0.0, max_y as f64);
        let y0 = src_y.floor() as usize;
        let y1 = (y0 + 1).min(max_y);
        let fy = (src_y - y0 as f64) as f32;
        let wy0 = 1.0 - fy;
        for x in 0..new_nx {
            let src_x = ((f64::from(x) + 0.5) * f64::from(nx) / f64::from(new_nx) - 0.5)
                .clamp(0.0, max_x as f64);
            let x0 = src_x.floor() as usize;
            let x1 = (x0 + 1).min(max_x);
            let fx = (src_x - x0 as f64) as f32;
            let wx0 = 1.0 - fx;
            let top = (y0 * nx as usize + x0) * 3;
            let top_right = (y0 * nx as usize + x1) * 3;
            let bottom = (y1 * nx as usize + x0) * 3;
            let bottom_right = (y1 * nx as usize + x1) * 3;
            let dst = (y as usize * new_nx as usize + x as usize) * 3;
            for channel in 0..3usize {
                let row_top =
                    rgb[top + channel] as f32 * wx0 + rgb[top_right + channel] as f32 * fx;
                let row_bottom =
                    rgb[bottom + channel] as f32 * wx0 + rgb[bottom_right + channel] as f32 * fx;
                out[dst + channel] = (row_top * wy0 + row_bottom * fy).round() as u8;
            }
        }
    }
    (new_nx, new_ny, out)
}

fn rejected(message: String) -> InferenceError {
    InferenceError::Rejected(message)
}

/// Generates completion text for a prompt containing the
/// `<__media__>` placeholder, with `image_path` encoded through the
/// mmproj projector at `mmproj_path` (ADR-0008 slice 5). Failures in
/// the vision-specific stages (projector load, image decode,
/// tokenize, eval) map to `Rejected` so the pipeline's ladder can
/// degrade to its text-only attempt; text-model load failures stay
/// `Unavailable`.
pub fn generate_with_image(
    model_path: &str,
    mmproj_path: &str,
    image_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
) -> Result<String, InferenceError> {
    generate_with_image_with_schema(
        model_path,
        mmproj_path,
        image_path,
        prompt,
        config,
        temperature,
        None,
    )
}

/// Vision generation with optional JSON-schema grammar enforcement
/// (Stage 1 Vision Gate strict structured output).
pub fn generate_with_image_with_schema(
    model_path: &str,
    mmproj_path: &str,
    image_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    schema: Option<&str>,
) -> Result<String, InferenceError> {
    generate_with_image_with_options(
        model_path,
        mmproj_path,
        image_path,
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

/// Vision generation with full [`DecodeOptions`] (cached `MtmdContext`,
/// retry grammar, root JSON early-stop, and wall-clock deadline).
pub fn generate_with_image_with_options(
    model_path: &str,
    mmproj_path: &str,
    image_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    options: DecodeOptions<'_>,
) -> Result<String, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    if !Path::new(mmproj_path).is_file() {
        return Err(rejected(format!(
            "vision projector file not found: {mmproj_path}"
        )));
    }
    if !Path::new(image_path).is_file() {
        return Err(rejected(format!("image file not found: {image_path}")));
    }
    let backend = backend()?;

    let mut model_params = LlamaModelParams::default();
    if config.gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(config.gpu_layers).unwrap_or(u32::MAX));
    }
    let model_key = model_cache_key(model_path, config.gpu_layers);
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

    // ViT patch encoding is prefill-shaped work: keep it on the full
    // batch thread count even when decode is calibrated lower.
    let (mtmd_key, mut mtmd_ctx) =
        take_or_load_mtmd(&model_key, &model, mmproj_path, config.gpu_layers, batch)?;
    if !mtmd_ctx.support_vision() {
        return Err(rejected(
            "this projector/model does not support vision input".to_owned(),
        ));
    }

    let result = (|| -> Result<String, InferenceError> {
        let bitmap = MtmdBitmap::from_file(&mtmd_ctx, image_path, false)
            .map_err(|err| rejected(format!("image could not be decoded: {err}")))?;
        // Apply the pixel budget before encoding (see downscale docs).
        let bitmap_owned;
        let bitmap = if bitmap.nx().max(bitmap.ny()) > MAX_IMAGE_SIDE
            || u64::from(bitmap.nx()) * u64::from(bitmap.ny()) > MAX_IMAGE_PIXELS
        {
            let (nx, ny, rgb) = downscale_rgb_limit(
                bitmap.nx(),
                bitmap.ny(),
                bitmap.data(),
                MAX_IMAGE_SIDE,
                MAX_IMAGE_PIXELS,
            );
            bitmap_owned = MtmdBitmap::from_image_data(nx, ny, &rgb)
                .map_err(|err| rejected(format!("image resize failed: {err}")))?;
            &bitmap_owned
        } else {
            &bitmap
        };

        let chunks = mtmd_ctx
            .tokenize(
                MtmdInputText {
                    text: prompt.to_owned(),
                    add_special: false,
                    parse_special: true,
                },
                &[bitmap],
            )
            .map_err(|err| rejected(format!("vision tokenize failed: {err}")))?;
        let prompt_tokens = chunks.total_tokens();
        let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens);
        if budget == 0 {
            return Err(rejected(format!(
                "prompt + image ({prompt_tokens} tokens) does not fit the {}-token context",
                config.n_ctx
            )));
        }
        let max_new = (config.max_tokens as usize).min(budget);

        let n_batch = i32::try_from(ctx.n_batch()).unwrap_or(512);
        let n_past = chunks
            .eval_chunks(&mut mtmd_ctx, &mut ctx, 0, 0, n_batch, true)
            .map_err(|err| rejected(format!("vision encode/prefill failed: {err}")))?;

        let mut sampler = build_sampler(&model, temperature, options.schema)?;
        let mut json_tracker = options.stop_on_json_close.then(JsonObjectTracker::new);
        let mut piece_buf = Vec::with_capacity(16);
        let mut output: Vec<llama_cpp_2::token::LlamaToken> = Vec::new();
        // Reused batch + no forward pass after the final token (ctx is
        // dropped right after the loop) — same cleanup as the text path.
        let mut next = LlamaBatch::new(1, 1);
        for step in 0..max_new {
            check_decode_deadline(options.deadline)?;
            // `LlamaSampler::sample` calls `llama_sampler_accept` internally; calling
            // `sampler.accept(token)` again double-feeds grammar samplers and aborts
            // with `GGML_ASSERT(!stacks.empty())`.
            let token = sampler.sample(&ctx, -1);
            if vocab.is_eog(token) {
                break;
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
            let pos = n_past + i32::try_from(output.len() - 1).unwrap_or(i32::MAX);
            next.clear();
            next.add(token, pos, &[0], true)
                .map_err(|err| rejected(format!("llama.cpp batch failed: {err}")))?;
            ctx.decode(&mut next)
                .map_err(|err| rejected(format!("llama.cpp decode failed: {err}")))?;
        }
        let bytes = vocab.detokenize(&output, true, false);
        Ok(String::from_utf8_lossy(&bytes).into_owned())
    })();

    // Reuse the loaded projector across captures; drop on fatal decode error so
    // a poisoned state never carries over.
    if result.is_ok() {
        restore_mtmd(&model_key, mtmd_key, mtmd_ctx);
    }
    result
}

fn load_model(
    backend: &LlamaBackend,
    model_path: &str,
    params: &LlamaModelParams,
) -> Result<llama_cpp_2::model::LlamaModel, InferenceError> {
    llama_cpp_2::model::LlamaModel::load_from_file(backend, model_path, params)
        .map_err(|err| unavailable(format!("failed to load text model: {err}")))
}

const BENCH_PROMPT: &str = "What is 2 + 2? Answer with just the number, nothing else.";
const BENCH_EXPECTED: &str = "4";

/// Fixed ~256-token calibration passage for the timed speed pass: long
/// enough that prefill dominates the first window, plus a count-up
/// instruction that keeps the model generating for the full forced
/// decode budget.
const BENCH_TIMED_PROMPT: &str = "You are calibrating a local inference engine on a phone. The following passage is a fixed, deliberate measurement workload: read all of it, then count upward from one.\n\
Essencia keeps every capture on the device first and syncs later. A capture may be text, an audio recording, or a photograph. The phone transcribes audio locally, describes photographs locally, and extracts titles, notes, and tags locally before anything leaves the device. Sync carries sealed bytes to the desktop and back without ever exposing the vault key. The home screen lists what is due today, what is overdue, and what is coming up this week. The library shows every capture in a two column masonry grid, and the inspector sheet opens any item for editing. Search runs over titles, notes, and tags with the same text the extraction pipeline produced. Models, pairing, trash, and appearance settings each live in their own screen so the main tabs stay quiet. The engine check measures prefill and decode throughput so the calibration can pick the fastest backend honestly.\n\
Prefill throughput counts the tokens this prompt consumes per second. Decode throughput counts the tokens the answer produces per second. The calibration bench ignores the end-of-generation token inside the timed loop so the measurement always covers the full forced token count.\n\
Now count from 1 to 60, one number per line.";

/// Forced decode tokens for the timed pass (EOG/EOS ignored inside the
/// bench loop so throughput is always measurable over the full budget).
const BENCH_TIMED_TOKENS: u32 = 64;
/// Discarded warmup decode tokens: kernels/allocator hot before timing.
const BENCH_WARMUP_TOKENS: u32 = 12;

/// Timed speed measurement for one benchmark candidate (decoupled from
/// the correctness probe): prefill/decode tok/s from a warmup + forced
/// decode pass, plus time-to-first-token at token 0.
struct BenchTiming {
    prefill_tok_s: f64,
    decode_tok_s: f64,
    ttft_ms: u64,
}

/// Decode [forced_tokens] tokens greedily into [ctx], ignoring EOG/EOS
/// (bench throughput must cover the full budget), feeding one reused
/// [LlamaBatch] per step. Returns the number of tokens actually decoded.
fn bench_decode_forced(
    ctx: &mut llama_cpp_2::context::LlamaContext<'_>,
    sampler: &mut LlamaSampler,
    prompt_len: usize,
    forced_tokens: u32,
) -> Result<usize, InferenceError> {
    let mut batch = LlamaBatch::new(1, 1);
    let mut decoded = 0usize;
    while decoded < forced_tokens as usize {
        let token = sampler.sample(ctx, -1);
        let pos = i32::try_from(prompt_len + decoded).unwrap_or(i32::MAX);
        batch.clear();
        batch
            .add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
        decoded += 1;
    }
    Ok(decoded)
}

/// Prefill `prompt_tokens` into [ctx] in n_batch-sized chunks.
fn bench_prefill(
    ctx: &mut llama_cpp_2::context::LlamaContext<'_>,
    prompt_tokens: &[llama_cpp_2::token::LlamaToken],
) -> Result<(), InferenceError> {
    let n_batch = usize::try_from(ctx.n_batch()).unwrap_or(1).max(1);
    let batches = prefill_batches(prompt_tokens.len(), n_batch);
    let batch_capacity = batches.iter().map(Vec::len).max().unwrap_or(1);
    let mut batch = LlamaBatch::new(batch_capacity, 1);
    for planned in &batches {
        batch.clear();
        for entry in planned {
            let token_pos = i32::try_from(entry.pos).unwrap_or(i32::MAX);
            batch
                .add(
                    prompt_tokens[entry.pos],
                    token_pos,
                    &[0],
                    entry.is_last_token,
                )
                .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        }
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp prefill failed: {err}")))?;
    }
    Ok(())
}

/// Dedicated benchmark pass for one candidate config (never used by
/// production generation): a discarded warmup pass on a fresh context,
/// then a timed pass on another fresh context (clean KV cache) with the
/// fixed ~256-token [BENCH_TIMED_PROMPT] and [BENCH_TIMED_TOKENS] forced
/// decode tokens — EOG/EOS ignored inside the loop, one reused
/// [LlamaBatch] across decode steps, ttft recorded at token 0, and
/// decode tok/s strictly over the (N - 1) inter-token intervals after
/// token 0.
fn run_candidate_bench(
    model_path: &str,
    config: &LlamaConfig,
) -> Result<BenchTiming, InferenceError> {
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
    // Fresh params per context (LlamaContextParams is not Copy): the
    // warmup and timed passes each get their own clean context.
    let new_ctx_params = || {
        let (decode, batch) = config.effective_threads();
        LlamaContextParams::default()
            .with_n_ctx(NonZeroU32::new(config.n_ctx.max(64)))
            .with_n_threads(decode)
            .with_n_threads_batch(batch)
    };
    let mut sampler = build_sampler(&model, 0.0, None)?;

    // Discarded warmup: fresh context, forced tokens (EOG ignored) so
    // kernels and the allocator are hot before the timed pass starts.
    {
        let mut ctx = model
            .new_context(backend, new_ctx_params())
            .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;
        let warmup_prompt = crate::prompt::build_chat_prompt(
            "You are a helpful assistant. Answer concisely.",
            BENCH_PROMPT,
            false,
        );
        let warmup_tokens = vocab.tokenize(warmup_prompt.as_bytes(), false, true);
        if warmup_tokens.is_empty() {
            return Err(InferenceError::Rejected(
                "warmup prompt tokenized to nothing".to_owned(),
            ));
        }
        bench_prefill(&mut ctx, &warmup_tokens)?;
        bench_decode_forced(
            &mut ctx,
            &mut sampler,
            warmup_tokens.len(),
            BENCH_WARMUP_TOKENS,
        )?;
    }

    // Timed pass: fresh context so the KV cache starts clean.
    let prompt_tokens = vocab.tokenize(BENCH_TIMED_PROMPT.as_bytes(), false, true);
    if prompt_tokens.is_empty() {
        return Err(InferenceError::Rejected(
            "bench prompt tokenized to nothing".to_owned(),
        ));
    }
    let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens.len());
    if budget == 0 {
        return Err(InferenceError::Rejected(format!(
            "bench prompt ({} tokens) does not fit the {}-token context",
            prompt_tokens.len(),
            config.n_ctx
        )));
    }
    let forced = (BENCH_TIMED_TOKENS as usize).min(budget);
    let mut ctx = model
        .new_context(backend, new_ctx_params())
        .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;

    let prefill_started = Instant::now();
    bench_prefill(&mut ctx, &prompt_tokens)?;
    let prefill_secs = prefill_started.elapsed().as_secs_f64();

    // Token 0: first sample ends prefill wait — that is ttft.
    let first_token = sampler.sample(&ctx, -1);
    let ttft_ms = prefill_started.elapsed().as_millis() as u64;
    let mut batch = LlamaBatch::new(1, 1);
    let first_pos = i32::try_from(prompt_tokens.len()).unwrap_or(i32::MAX);
    batch
        .add(first_token, first_pos, &[0], true)
        .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
    ctx.decode(&mut batch)
        .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;

    // Inter-token timing: (N - 1) intervals strictly after token 0.
    let decode_started = Instant::now();
    let mut decoded = 1usize;
    while decoded < forced {
        let token = sampler.sample(&ctx, -1);
        let pos = i32::try_from(prompt_tokens.len() + decoded).unwrap_or(i32::MAX);
        batch.clear();
        batch
            .add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
        decoded += 1;
    }
    let decode_secs = decode_started.elapsed().as_secs_f64();

    let decode_tok_s = if decoded > 1 && decode_secs > 0.0 {
        (decoded as f64 - 1.0) / decode_secs
    } else {
        0.0
    };
    let prefill_tok_s = if prefill_secs > 0.0 {
        prompt_tokens.len() as f64 / prefill_secs
    } else {
        0.0
    };
    Ok(BenchTiming {
        prefill_tok_s,
        decode_tok_s,
        ttft_ms,
    })
}

/// Run one benchmark candidate end to end: correctness probe on the
/// production generation path, speed from the dedicated
/// [`run_candidate_bench`] pass. A candidate that fails to load,
/// generate, or answer the probe is reported with `load_ok`/
/// `correct_text` false — speed can never rescue wrong answers (the
/// selection policy enforces that).
fn bench_candidate(
    model_path: &str,
    kind: BackendKind,
    threads: u32,
    threads_batch: u32,
    gpu_layers: i32,
) -> BackendBench {
    let config = LlamaConfig {
        threads,
        threads_batch,
        gpu_layers,
        max_tokens: 32,
        ..LlamaConfig::default()
    };
    // Correctness probe: production path, strictly text.
    let probe = crate::prompt::build_chat_prompt(
        "You are a helpful assistant. Answer concisely.",
        BENCH_PROMPT,
        false,
    );
    let correct_text = match generate_measured(model_path, &probe, &config, 0.0) {
        Ok(stats) => stats.text.contains(BENCH_EXPECTED),
        Err(_) => false,
    };
    // Speed: dedicated warmup + forced-decode timed pass.
    match run_candidate_bench(model_path, &config) {
        Ok(timing) => BackendBench {
            backend: kind,
            threads,
            threads_batch,
            gpu_layers: (kind == BackendKind::Cpu).then_some(0).or(Some(gpu_layers)),
            load_ok: true,
            prefill_tok_s: timing.prefill_tok_s,
            decode_tok_s: timing.decode_tok_s,
            time_to_first_token_ms: timing.ttft_ms,
            peak_rss_kib: peak_rss_kib(),
            correct_text,
            // Vision probe lands with the mtmd slice (slice 5).
            correct_vision: None,
        },
        Err(_) => BackendBench {
            backend: kind,
            threads,
            threads_batch,
            gpu_layers: Some(gpu_layers),
            load_ok: false,
            prefill_tok_s: 0.0,
            decode_tok_s: 0.0,
            time_to_first_token_ms: 0,
            peak_rss_kib: None,
            correct_text: false,
            correct_vision: None,
        },
    }
}

/// Calibration runner (ADR-0008 §6): measures each candidate config
/// (CPU thread counts, plus a GPU-offload entry when this build has a
/// GPU backend) and returns one [`BackendBench`] per candidate. After
/// the symmetric CPU runs, the empirical split candidate is probed too
/// (2026-12-20 Snapdragon 7s Gen 3): decode peaks at fewer threads
/// than prefill, so when the best decode and prefill thread counts
/// differ, one `(best_decode, best_prefill)` candidate is appended —
/// [`crate::bench::choose_config`] then picks whatever wins wall time.
pub fn benchmark_text_model(model_path: &str, thread_counts: &[u32]) -> Vec<BackendBench> {
    let mut candidates: Vec<(BackendKind, u32, u32, i32)> = thread_counts
        .iter()
        .map(|&threads| (BackendKind::Cpu, threads, threads, 0))
        .collect();
    if supports_gpu_offload() {
        // GPU candidates at the largest CPU thread count (CPU-side
        // tokenization of partial graphs needs the threads), in two
        // splits (2026-12-15 OpenCL deep-dive): partial offload is
        // frequently the Adreno winner — all-GPU forces fp32-heavy
        // kernels for every layer, partial keeps sensitive ops on
        // the dotprod CPU path. The correctness probe gates both.
        let threads = thread_counts.last().copied().unwrap_or(4);
        candidates.push((BackendKind::Gpu, threads, threads, 16));
        candidates.push((BackendKind::Gpu, threads, threads, 999));
    }
    let mut results: Vec<BackendBench> = candidates
        .into_iter()
        .map(|(kind, threads, threads_batch, gpu_layers)| {
            bench_candidate(model_path, kind, threads, threads_batch, gpu_layers)
        })
        .collect();

    // Empirical split calibration: among the passing CPU runs, take
    // the thread count that won decode and the one that won prefill.
    // A mismatch means the device has a distinct split winner, so run
    // exactly one extra candidate pairing them (decode threads for
    // token generation, batch threads for prefill) and let the
    // wall-time selection policy decide against the symmetric runs.
    let passing_cpu: Vec<&BackendBench> = results
        .iter()
        .filter(|result| {
            result.backend == BackendKind::Cpu && result.load_ok && result.correct_text
        })
        .collect();
    let best_decode = passing_cpu
        .iter()
        .max_by(|a, b| a.decode_tok_s.total_cmp(&b.decode_tok_s));
    let best_prefill = passing_cpu
        .iter()
        .max_by(|a, b| a.prefill_tok_s.total_cmp(&b.prefill_tok_s));
    if let (Some(decode), Some(prefill)) = (best_decode, best_prefill)
        && decode.threads != prefill.threads
    {
        results.push(bench_candidate(
            model_path,
            BackendKind::Cpu,
            decode.threads,
            prefill.threads,
            0,
        ));
    }
    results
}

/// Peak RSS (KiB) from /proc/self/status where available (Linux /
/// Android); `None` elsewhere. The bench tie-break treats unknown as
/// worst-case.
fn peak_rss_kib() -> Option<u64> {
    let status = std::fs::read_to_string("/proc/self/status").ok()?;
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("VmHWM:") {
            return rest.trim().strip_suffix("kB")?.trim().parse().ok();
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Serializes the synthetic-GGUF tests that share the process-wide
    /// ENGINE_CACHE (resident model, projector, prefix snapshot) so parallel
    /// cargo test threads cannot unload/reload each other's state
    /// mid-assertion.
    static ENGINE_TEST_LOCK: Mutex<()> = Mutex::new(());

    fn lock_engine_test() -> std::sync::MutexGuard<'static, ()> {
        ENGINE_TEST_LOCK
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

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
    fn downscale_noop_within_budget() {
        let data = vec![7u8; 4 * 3 * 3];
        let (nx, ny, out) = downscale_rgb_limit(4, 3, &data, 1280, 1280 * 1280);
        assert_eq!((nx, ny), (4, 3));
        assert_eq!(out, data);
    }

    #[test]
    fn downscale_caps_long_side() {
        let (nx, ny) = (2560, 1440);
        let data = vec![128u8; (nx * ny * 3) as usize];
        let (out_x, out_y, out) = downscale_rgb_limit(nx, ny, &data, 1280, u64::MAX);
        assert_eq!(out_x, 1280);
        assert_eq!(out_y, 720);
        assert_eq!(out.len(), (out_x * out_y * 3) as usize);
    }

    #[test]
    fn downscale_caps_total_pixels() {
        // Square image over the pixel cap but under the side cap is
        // impossible (side cap squared == pixel cap); use a custom
        // smaller pixel budget to exercise that branch.
        let data = vec![9u8; 100 * 100 * 3];
        let (nx, ny, _) = downscale_rgb_limit(100, 100, &data, 10_000, 2500);
        assert_eq!(nx * ny, 2500);
    }

    #[test]
    fn downscale_averages_pixels_bilinearly() {
        // 2x1: red, green -> 1x1 averages to half-intensity red+green.
        let data = vec![255, 0, 0, 0, 255, 0];
        let (nx, ny, out) = downscale_rgb_limit(2, 1, &data, 1, u64::MAX);
        assert_eq!((nx, ny), (1, 1));
        assert_eq!(out, vec![128, 128, 0]);
    }

    #[test]
    fn downscale_checkerboard_averages_not_aliases() {
        // 8x8 single-pixel checkerboard -> 4x4 bilinear: every output
        // pixel straddles a black/white border and averages to mid-gray
        // 128. Nearest-neighbor aliasing would emit pure 0/255 blocks.
        let (nx, ny) = (8u32, 8u32);
        let mut data = Vec::with_capacity((nx * ny * 3) as usize);
        for y in 0..ny {
            for x in 0..nx {
                let level = if (x + y) % 2 == 0 { 255 } else { 0 };
                data.extend_from_slice(&[level, level, level]);
            }
        }
        let (out_x, out_y, out) = downscale_rgb_limit(nx, ny, &data, 4, u64::MAX);
        assert_eq!((out_x, out_y), (4, 4));
        assert_eq!(out.len(), (out_x * out_y * 3) as usize);
        for pixel in out.as_chunks::<3>().0 {
            assert_eq!(
                *pixel,
                [128, 128, 128],
                "checkerboard must average to mid-gray"
            );
        }
    }

    #[test]
    fn downscale_stripe_produces_smooth_intermediates() {
        // 20x1 alternating 1px stripes -> 8x1 bilinear: sample positions
        // land at quarter/three-quarter weights, so the output carries
        // smooth intermediates (64/191), never hard 0/255 drops.
        let (nx, ny) = (20u32, 1u32);
        let mut data = Vec::with_capacity((nx * ny * 3) as usize);
        for x in 0..nx {
            let level = if x % 2 == 0 { 255 } else { 0 };
            data.extend_from_slice(&[level, level, level]);
        }
        let (out_x, out_y, out) = downscale_rgb_limit(nx, ny, &data, 8, u64::MAX);
        assert_eq!((out_x, out_y), (8, 1));
        let levels: Vec<u8> = out.as_chunks::<3>().0.iter().map(|px| px[0]).collect();
        assert_eq!(levels, vec![64, 64, 191, 191, 64, 64, 191, 191]);
        for level in &levels {
            assert!(
                (1..=254).contains(level),
                "expected smooth intermediate, got {level}"
            );
        }
    }

    #[test]
    fn downscale_respects_max_image_side_bound() {
        // 2000x1500 through the shipped budget constants is pixel-bound
        // (the pixel cap is stricter than the 1344 side cap): both bounds
        // must hold and the pixel budget must stay fully used.
        let (nx, ny) = (2000u32, 1500u32);
        let data = vec![90u8; (nx * ny * 3) as usize];
        let (out_x, out_y, out) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        assert!(out_x <= MAX_IMAGE_SIDE);
        assert!(out_y <= MAX_IMAGE_SIDE);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
        assert!(u64::from(out_x) * u64::from(out_y) >= MAX_IMAGE_PIXELS * 99 / 100);
        assert_eq!(out.len(), (out_x * out_y * 3) as usize);
        // A wide-but-thin image (700k px, under the pixel cap) is
        // side-bound instead: the long side lands exactly on MAX_IMAGE_SIDE.
        let (nx, ny) = (1400u32, 500u32);
        let data = vec![90u8; (nx * ny * 3) as usize];
        let (out_x, out_y, _) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        assert_eq!(out_x, MAX_IMAGE_SIDE);
        assert_eq!(out_y, 480);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
    }

    #[test]
    fn downscale_tall_phone_screenshot_keeps_pixel_budget() {
        // 1080x2412 (20:9 Android screenshot): the pixel cap binds, not
        // the side cap — width must no longer be crushed to ~401 px by
        // MAX_IMAGE_SIDE = 896, and the budget must stay respected.
        let (nx, ny) = (1080u32, 2412u32);
        let data = vec![90u8; (nx * ny * 3) as usize];
        let (out_x, out_y, _) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        assert!(out_x >= 580, "width crushed: {out_x}");
        assert!(out_y <= MAX_IMAGE_SIDE);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
        assert!(
            u64::from(out_x) * u64::from(out_y) >= MAX_IMAGE_PIXELS * 99 / 100,
            "pixel budget underused: {}",
            u64::from(out_x) * u64::from(out_y)
        );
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
    fn extract_chatml_system_prefix_matches_system_block_only() {
        // Valid ChatML: everything up to and including the user-turn marker.
        let prompt = "<|im_start|>system\nRULES<|im_end|>\n<|im_start|>user\nbuy milk<|im_end|>\n<|im_start|>assistant\n";
        assert_eq!(
            extract_chatml_system_prefix(prompt),
            Some("<|im_start|>system\nRULES<|im_end|>\n<|im_start|>user\n")
        );
        // extra_instructions appended inside the system block stay cached.
        let with_extra = "<|im_start|>system\nRULES\n\nAdditional user instructions:\nbe terse<|im_end|>\n<|im_start|>user\nhi<|im_end|>\n<|im_start|>assistant\n";
        assert_eq!(
            extract_chatml_system_prefix(with_extra),
            Some(
                "<|im_start|>system\nRULES\n\nAdditional user instructions:\nbe terse<|im_end|>\n<|im_start|>user\n"
            )
        );
        // Missing user-turn marker: nothing cacheable.
        assert_eq!(
            extract_chatml_system_prefix("<|im_start|>system\nRULES<|im_end|>\n"),
            None
        );
        // Not a system prompt at all (bench / raw prompts).
        assert_eq!(extract_chatml_system_prefix("What is 2 + 2?"), None);
        // Production builder round-trip: prefix is exactly the system block,
        // and the remainder starts with the user turn.
        let built = crate::prompt::build_chat_prompt(crate::prompt::SYSTEM_PROMPT, "task", false);
        let prefix = extract_chatml_system_prefix(&built).expect("production prompt extracts");
        assert!(prefix.starts_with("<|im_start|>system\n"));
        assert!(prefix.ends_with("<|im_end|>\n<|im_start|>user\n"));
        assert!(built[prefix.len()..].starts_with("task"));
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

    fn write_test_gguf_string(buf: &mut Vec<u8>, s: &str) {
        buf.extend_from_slice(&(s.len() as u64).to_le_bytes());
        buf.extend_from_slice(s.as_bytes());
    }

    fn align_up(buf: &mut Vec<u8>, alignment: usize) {
        let rem = buf.len() % alignment;
        if rem != 0 {
            buf.resize(buf.len() + (alignment - rem), 0);
        }
    }

    /// Build a minimal valid 1-layer F32 GGUF v3 file in temp storage so
    /// CI (`--features native-llama`) exercises real `llama.cpp` model
    /// loading, chunked prefill, and `LlamaSampler::grammar` decode
    /// without external model weights.
    fn write_synthetic_llama_gguf(path: &Path) {
        const ALIGNMENT: usize = 32;
        const N_EMBD: usize = 16;
        const N_FF: usize = 32;

        // SPM requires `<unk>`, `<s>`, `</s>`, BYTE fallback `<0x00>..<0xFF>`
        // (type 6) so `byte_to_token` never throws, plus normal ASCII tokens
        // (type 1) so `llama_grammar` matches JSON delimiters cleanly.
        let mut tokens: Vec<(String, i32)> = vec![
            ("<unk>".into(), 3),
            ("<s>".into(), 3),
            ("</s>".into(), 3),
            ("\n".into(), 1),
            ("\u{2581}".into(), 1),
        ];
        for b in 0u8..=255u8 {
            tokens.push((format!("<0x{b:02X}>"), 6));
        }
        for b in 32u8..=126u8 {
            tokens.push(((b as char).to_string(), 1));
        }
        let n_vocab = tokens.len();

        let kv_count: u64 = 16;
        let tensor_specs: [(&str, &[usize]); 11] = [
            ("token_embd.weight", &[N_EMBD, n_vocab]),
            ("output_norm.weight", &[N_EMBD]),
            ("blk.0.attn_norm.weight", &[N_EMBD]),
            ("blk.0.attn_q.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.attn_k.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.attn_v.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.attn_output.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.ffn_norm.weight", &[N_EMBD]),
            ("blk.0.ffn_gate.weight", &[N_EMBD, N_FF]),
            ("blk.0.ffn_down.weight", &[N_FF, N_EMBD]),
            ("blk.0.ffn_up.weight", &[N_EMBD, N_FF]),
        ];

        let mut buf = Vec::new();
        buf.extend_from_slice(b"GGUF");
        buf.extend_from_slice(&3u32.to_le_bytes());
        buf.extend_from_slice(&(tensor_specs.len() as u64).to_le_bytes());
        buf.extend_from_slice(&kv_count.to_le_bytes());

        let write_u32 = |b: &mut Vec<u8>, k: &str, v: u32| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&4u32.to_le_bytes());
            b.extend_from_slice(&v.to_le_bytes());
        };
        let write_bool = |b: &mut Vec<u8>, k: &str, v: bool| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&7u32.to_le_bytes());
            b.push(u8::from(v));
        };
        let write_f32 = |b: &mut Vec<u8>, k: &str, v: f32| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&6u32.to_le_bytes());
            b.extend_from_slice(&v.to_le_bytes());
        };
        let write_str = |b: &mut Vec<u8>, k: &str, v: &str| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&8u32.to_le_bytes());
            write_test_gguf_string(b, v);
        };

        write_str(&mut buf, "general.architecture", "llama");
        write_u32(&mut buf, "llama.context_length", 4096);
        write_u32(&mut buf, "llama.embedding_length", N_EMBD as u32);
        write_u32(&mut buf, "llama.block_count", 1);
        write_u32(&mut buf, "llama.feed_forward_length", N_FF as u32);
        write_u32(&mut buf, "llama.attention.head_count", 1);
        write_u32(&mut buf, "llama.attention.head_count_kv", 1);
        write_f32(&mut buf, "llama.attention.layer_norm_rms_epsilon", 1e-5);
        write_str(&mut buf, "tokenizer.ggml.model", "llama");

        write_test_gguf_string(&mut buf, "tokenizer.ggml.tokens");
        buf.extend_from_slice(&9u32.to_le_bytes());
        buf.extend_from_slice(&8u32.to_le_bytes());
        buf.extend_from_slice(&(n_vocab as u64).to_le_bytes());
        for (tok, _) in &tokens {
            write_test_gguf_string(&mut buf, tok);
        }

        write_test_gguf_string(&mut buf, "tokenizer.ggml.scores");
        buf.extend_from_slice(&9u32.to_le_bytes());
        buf.extend_from_slice(&6u32.to_le_bytes());
        buf.extend_from_slice(&(n_vocab as u64).to_le_bytes());
        for _ in 0..n_vocab {
            buf.extend_from_slice(&0.0f32.to_le_bytes());
        }

        write_test_gguf_string(&mut buf, "tokenizer.ggml.token_type");
        buf.extend_from_slice(&9u32.to_le_bytes());
        buf.extend_from_slice(&5u32.to_le_bytes());
        buf.extend_from_slice(&(n_vocab as u64).to_le_bytes());
        for &(_, kind) in &tokens {
            buf.extend_from_slice(&kind.to_le_bytes());
        }

        write_u32(&mut buf, "tokenizer.ggml.bos_token_id", 1);
        write_u32(&mut buf, "tokenizer.ggml.eos_token_id", 2);
        write_u32(&mut buf, "tokenizer.ggml.unknown_token_id", 0);
        write_bool(&mut buf, "tokenizer.ggml.add_space_prefix", false);

        let mut data_offset: u64 = 0;
        let mut tensor_bytes = Vec::new();
        for (name, dims) in tensor_specs {
            write_test_gguf_string(&mut buf, name);
            buf.extend_from_slice(&(dims.len() as u32).to_le_bytes());
            for &d in dims {
                buf.extend_from_slice(&(d as u64).to_le_bytes());
            }
            buf.extend_from_slice(&0u32.to_le_bytes());
            buf.extend_from_slice(&data_offset.to_le_bytes());

            let elems: usize = dims.iter().product();
            let byte_len = elems * 4;
            let val: f32 = if name.ends_with("norm.weight") {
                1.0
            } else {
                0.0
            };
            for _ in 0..elems {
                tensor_bytes.extend_from_slice(&val.to_le_bytes());
            }
            let padded = byte_len.next_multiple_of(ALIGNMENT);
            tensor_bytes.resize(tensor_bytes.len() + (padded - byte_len), 0);
            data_offset += padded as u64;
        }
        align_up(&mut buf, ALIGNMENT);
        buf.extend_from_slice(&tensor_bytes);
        std::fs::write(path, &buf).expect("write synthetic GGUF");
    }

    #[test]
    fn grammar_and_chunked_prefill_work_on_synthetic_gguf() {
        let _engine_guard = lock_engine_test();
        let model_path = std::env::temp_dir().join("essencia_synthetic_native_llama_test.gguf");
        write_synthetic_llama_gguf(&model_path);
        let path_str = model_path.to_str().expect("utf8 path");

        // 1. Real LlamaSampler::grammar decode across both prompt schemas:
        // would abort with `GGML_ASSERT(!stacks.empty())` on token 1 if
        // `sample()` + `accept()` double-fed the grammar state.
        for schema in [
            crate::prompt::EXTRACTION_JSON_SCHEMA,
            crate::prompt::VISION_GATE_JSON_SCHEMA,
        ] {
            let config = LlamaConfig {
                n_ctx: 4096,
                threads: 2,
                threads_batch: 0,
                gpu_layers: 0,
                max_tokens: 16,
            };
            let stats = generate_measured_with_schema(
                path_str,
                "Call dentist tomorrow",
                &config,
                0.1,
                Some(schema),
            )
            .expect("grammar-constrained decode must not fail or double-accept abort");
            assert!(
                stats.text.starts_with('{'),
                "expected grammar-constrained output to start with '{{', got {:?}",
                stats.text
            );
        }

        // 2. Real multi-batch chunked prefill (> default n_batch=2048).
        let long_prompt = "ab ".repeat(800);
        let prefill_config = LlamaConfig {
            n_ctx: 4096,
            threads: 2,
            threads_batch: 0,
            gpu_layers: 0,
            max_tokens: 4,
        };
        let prefill_stats =
            generate_measured_with_schema(path_str, &long_prompt, &prefill_config, 0.0, None)
                .expect("multi-batch prefill must decode cleanly");
        assert!(
            prefill_stats.prompt_tokens > 2048,
            "expected > 2048 tokens to exercise chunked prefill, got {}",
            prefill_stats.prompt_tokens
        );

        // 3. Elapsed wall-clock deadline returns Timeout cleanly before sampling.
        let expired = Instant::now() - Duration::from_secs(1);
        let timeout_err = generate_measured_with_options(
            path_str,
            "Call dentist tomorrow",
            &prefill_config,
            0.0,
            DecodeOptions {
                schema: None,
                stop_on_json_close: true,
                deadline: Some(expired),
            },
        )
        .expect_err("expired deadline must return Timeout");
        assert!(
            matches!(timeout_err, InferenceError::Timeout(_)),
            "expected Timeout, got {timeout_err:?}"
        );

        // 4. Decode-loop boundary: max_new = 1 and max_new = N return
        // exactly the capped token count — the final token never pays a
        // wasted forward pass (ctx is dropped right after the loop) and
        // the loop never decodes past max_new. The synthetic model's
        // zero weights tie every logit, so greedy sampling always picks
        // token 0 (`<unk>`, not EOG) and never stops early.
        for max_tokens in [1usize, 4] {
            let boundary_config = LlamaConfig {
                n_ctx: 4096,
                threads: 2,
                threads_batch: 4,
                gpu_layers: 0,
                max_tokens: max_tokens as u32,
            };
            let stats = generate_measured_with_schema(
                path_str,
                "Call dentist tomorrow",
                &boundary_config,
                0.0,
                None,
            )
            .expect("boundary generation must not panic");
            assert_eq!(
                stats.generated_tokens, max_tokens,
                "expected exactly {max_tokens} tokens, got {}",
                stats.generated_tokens
            );
        }

        unload_text_engine();
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.text.is_none());
            assert!(guard.mtmd.is_none());
            assert!(guard.prefix.is_none());
        }
        let _ = std::fs::remove_file(&model_path);
    }

    #[test]
    fn prefix_snapshot_capture_restore_parity_on_synthetic_gguf() {
        let _engine_guard = lock_engine_test();
        let model_path = std::env::temp_dir().join("essencia_synthetic_prefix_cache_test.gguf");
        write_synthetic_llama_gguf(&model_path);
        let path_str = model_path.to_str().expect("utf8 path");
        unload_text_engine();

        let config = LlamaConfig {
            n_ctx: 1024,
            threads: 2,
            threads_batch: 4,
            gpu_layers: 0,
            max_tokens: 8,
        };
        // A >= 64-token synthetic system block exercises the exact
        // MIN_PREFIX_CACHE_TOKENS guard end-to-end (the byte-level
        // tokenizer maps ~1 char to 1 token, so 216 chars clears the
        // threshold comfortably while fitting the test context).
        let system = "Extract structured JSON from a personal note. Never invent facts. ".repeat(3);
        assert!(system.len() >= MIN_PREFIX_CACHE_TOKENS);
        let prompt_a = crate::prompt::build_chat_prompt(&system, "call mom", false);
        let prompt_b = crate::prompt::build_chat_prompt(&system, "buy milk", false);

        // Call 1: cold cache -> split prefill + snapshot capture.
        let stats_a = generate_measured_with_options(
            path_str,
            &prompt_a,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("first capture must not fail");
        // Clone the entry out first: `cached_model` below locks ENGINE_CACHE
        // too, and the mutex is not reentrant.
        let (captured_state, captured_tokens, captured_key, captured_nctx) = {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let cached = guard
                .prefix
                .as_ref()
                .expect("call 1 must capture the prefix snapshot");
            (
                Arc::clone(&cached.state),
                cached.prefix_tokens.clone(),
                cached.model_key.clone(),
                cached.n_ctx,
            )
        };
        assert_eq!(captured_key, model_cache_key(path_str, 0));
        assert_eq!(captured_nctx, config.n_ctx);
        let expected_prefix = extract_chatml_system_prefix(&prompt_a).expect("chatml prefix");
        let model = cached_model(
            backend().expect("backend"),
            path_str,
            &LlamaModelParams::default(),
            0,
        )
        .expect("cached model");
        assert_eq!(
            captured_tokens,
            model
                .vocab()
                .tokenize(expected_prefix.as_bytes(), false, true)
        );
        assert!(captured_tokens.len() >= MIN_PREFIX_CACHE_TOKENS);

        // Call 2: warm cache, different user turn -> restore hit, not
        // recapture (a recapture would swap the Arc; a failed restore drops
        // the entry entirely).
        let stats_b = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("restore hit must not fail");
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let cached = guard
                .prefix
                .as_ref()
                .expect("restore must not drop the snapshot");
            assert!(
                Arc::ptr_eq(&cached.state, &captured_state),
                "call 2 must restore the captured snapshot, not recapture"
            );
        }

        // Uncached baseline: cold cache forces the full token-stream prefill.
        unload_text_engine();
        let baseline_b = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("baseline must not fail");
        assert_eq!(
            stats_b.text, baseline_b.text,
            "restore hit must match the uncached baseline byte-for-byte"
        );
        assert_eq!(stats_b.generated_tokens, baseline_b.generated_tokens);
        assert_eq!(stats_a.prompt_tokens, stats_b.prompt_tokens);

        // unload_text_engine frees the snapshot with the model (ADR-0011).
        unload_text_engine();
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.text.is_none());
            assert!(guard.mtmd.is_none());
            assert!(guard.prefix.is_none());
        }
        let _ = std::fs::remove_file(&model_path);
    }

    /// Disk-tier key hygiene: the deterministic key must change whenever
    /// ANY input changes (model path/len/mtime, gpu_layers, n_ctx, prefix
    /// tokens, schema tag, binding tag) and stay stable for identical
    /// inputs — a stale key can never serve a wrong snapshot.
    #[test]
    fn prefix_disk_key_invalidates_on_every_input() {
        let tokens = vec![LlamaToken(1), LlamaToken(2), LlamaToken(3)];
        let base = prefix_disk_key("/models/a.gguf", 1000, 42, 0, 4096, &tokens);
        assert_eq!(base.len(), 32, "dual 64-bit hex key");
        assert_eq!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 0, 4096, &tokens),
            "identical inputs must hash identically"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/b.gguf", 1000, 42, 0, 4096, &tokens),
            "path"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1001, 42, 0, 4096, &tokens),
            "len"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 43, 0, 4096, &tokens),
            "mtime"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 1, 4096, &tokens),
            "gpu_layers"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 0, 2048, &tokens),
            "n_ctx"
        );
        assert_ne!(
            base,
            prefix_disk_key(
                "/models/a.gguf",
                1000,
                42,
                0,
                4096,
                &[LlamaToken(1), LlamaToken(2), LlamaToken(4)]
            ),
            "token slice"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 0, 4096, &tokens[..2]),
            "token count"
        );
        // Schema + binding tags are hard constants fed into the key:
        // bumping either (format/binding change) invalidates every old
        // `.bin` by construction — pin both values here.
        assert_eq!(PREFIX_DISK_SCHEMA_V1, "PREFIX_DISK_SCHEMA_V1");
        assert_eq!(LLAMA_CPP_2_VERSION_TAG, "0.1.161");
        assert_eq!(PREFIX_DISK_KEEP_FILES, 2);
    }

    /// Bounded pruning: only the `keep` most recent `.bin` files survive;
    /// `.tmp` staging files and other extensions are never counted.
    #[test]
    fn prune_prefix_snapshots_keeps_only_most_recent() {
        let dir = std::env::temp_dir().join(format!(
            "essencia_prune_test_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0),
        ));
        std::fs::create_dir_all(&dir).expect("create prune test dir");
        let mut names = Vec::new();
        for i in 0..4 {
            let name = format!("snap{i}.bin");
            std::fs::write(dir.join(&name), b"x").expect("write snap");
            names.push(name);
            // Distinct mtimes (tmpfs ns resolution is enough, but sleep
            // makes the ordering assertion deterministic everywhere).
            std::thread::sleep(Duration::from_millis(5));
        }
        std::fs::write(dir.join("stale.bin.tmp"), b"x").expect("write tmp");
        std::fs::write(dir.join("notes.txt"), b"x").expect("write unrelated");
        prune_prefix_snapshots(&dir, 2);
        let mut remaining: Vec<String> = std::fs::read_dir(&dir)
            .expect("read dir")
            .flatten()
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        remaining.sort();
        // Only the two newest `.bin` snapshots survive; the `.tmp` staging
        // file and the unrelated extension are untouched.
        assert_eq!(
            remaining,
            vec![
                "notes.txt".to_owned(),
                "snap2.bin".to_owned(),
                "snap3.bin".to_owned(),
                "stale.bin.tmp".to_owned()
            ],
        );
        // Idempotent: pruning an under-cap dir is a no-op.
        prune_prefix_snapshots(&dir, 2);
        assert_eq!(std::fs::read_dir(&dir).expect("read dir").count(), 4);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// End-to-end disk tier on the synthetic GGUF: cold miss saves the
    /// snapshot atomically, a RAM-only unload preserves it, the next run
    /// hits Tier 2 (promoted to RAM, byte-identical to the cold baseline),
    /// a truncated file fails open (corrupt cleanup -> cold miss), and
    /// `clear_prefix_cache` wipes both tiers.
    #[test]
    fn disk_prefix_tier_roundtrip_and_corrupt_cleanup_on_synthetic_gguf() {
        let _engine_guard = lock_engine_test();
        let model_path = std::env::temp_dir().join("essencia_synthetic_prefix_disk_test.gguf");
        write_synthetic_llama_gguf(&model_path);
        let path_str = model_path.to_str().expect("utf8 path");
        let dir = std::env::temp_dir().join(format!(
            "essencia_prefix_disk_dir_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0),
        ));
        std::fs::create_dir_all(&dir).expect("create disk cache dir");
        unload_text_engine();
        set_prefix_cache_dir(Some(dir.clone()));

        let config = LlamaConfig {
            n_ctx: 1024,
            threads: 2,
            threads_batch: 4,
            gpu_layers: 0,
            max_tokens: 8,
        };
        let system = "Extract structured JSON from a personal note. Never invent facts. ".repeat(3);
        let prompt_a = crate::prompt::build_chat_prompt(&system, "call mom", false);
        let prompt_b = crate::prompt::build_chat_prompt(&system, "buy milk", false);

        // Deterministic key for this model + prefix.
        let (len, mtime) = model_file_stamp(path_str).expect("model stamp");
        let prefix_text = extract_chatml_system_prefix(&prompt_a).expect("chatml prefix");
        let model = cached_model(
            backend().expect("backend"),
            path_str,
            &LlamaModelParams::default(),
            0,
        )
        .expect("cached model");
        let tokens = model.vocab().tokenize(prefix_text.as_bytes(), false, true);
        let key = prefix_disk_key(path_str, len, mtime, 0, config.n_ctx, &tokens);
        let snapshot = dir.join(format!("{key}.bin"));
        let staging = dir.join(format!("{key}.bin.tmp"));

        // 1. Cold run: miss -> capture + atomic disk save (no .tmp left).
        let stats_a = generate_measured_with_options(
            path_str,
            &prompt_a,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("cold run must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after cold run");
        assert!(!tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("miss"));
        assert!(stats_a.prompt_tokens > 0, "cold run must tokenize");
        assert!(snapshot.is_file(), "cold run must save the disk snapshot");
        assert!(!staging.exists(), "atomic save must leave no .tmp behind");

        // 2. RAM-only unload (the 120 s idle rule) preserves the disk tier.
        unload_text_engine();
        assert!(
            snapshot.is_file(),
            "idle unload must not delete the snapshot"
        );

        // 3. Next run: Tier 2 disk hit, promoted to RAM, output identical
        //    to the uncached cold baseline.
        let stats_b = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("disk hit run must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after disk run");
        assert!(tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("disk"));
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.prefix.is_some(), "disk hit must promote to RAM");
        }

        // 4. Truncated snapshot: fail open — corrupt file deleted, run
        //    falls back to cold miss and re-saves a valid snapshot. The
        //    RAM-only unload mirrors the 120 s idle path: RAM tier empty,
        //    disk file present (but truncated here).
        unload_text_engine();
        std::fs::write(&snapshot, b"truncated").expect("truncate snapshot");
        let stats_c = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("corrupt snapshot must fail open");
        let tel = last_text_run_telemetry().expect("telemetry after corrupt run");
        assert!(!tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("miss"));
        assert_eq!(
            stats_c.text, stats_b.text,
            "fail-open run must match the healthy restore byte-for-byte"
        );
        assert!(
            snapshot.is_file(),
            "fail-open run must re-save a valid snapshot"
        );
        assert!(std::fs::metadata(&snapshot).expect("stat").len() > 9);

        // 5. Debug reset hook wipes both tiers.
        clear_prefix_cache();
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.prefix.is_none());
        }
        assert!(!snapshot.exists());

        // 6. Missing-dir defense in depth: hand the engine a directory that
        //    does not exist yet (no pre-create_dir_all). The cold save must
        //    create it lazily and write the snapshot; after a RAM-only
        //    unload the next run must hit the disk tier.
        let missing_dir = dir.join("nested_missing");
        assert!(!missing_dir.exists());
        set_prefix_cache_dir(Some(missing_dir.clone()));
        generate_measured_with_options(path_str, &prompt_a, &config, 0.0, DecodeOptions::default())
            .expect("cold run into missing dir must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after missing-dir run");
        assert!(!tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("miss"));
        assert!(missing_dir.is_dir(), "cold save must create the dir");
        assert!(
            missing_dir.join(format!("{key}.bin")).is_file(),
            "cold save must write the snapshot into the new dir"
        );
        unload_text_engine();
        generate_measured_with_options(path_str, &prompt_b, &config, 0.0, DecodeOptions::default())
            .expect("disk hit after lazy mkdir must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after lazy-mkdir hit run");
        assert!(tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("disk"));

        set_prefix_cache_dir(None);
        unload_text_engine();
        let _ = std::fs::remove_file(&model_path);
        let _ = std::fs::remove_dir_all(&dir);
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
    fn image_budget_caps_pixels_and_1344_long_side() {
        assert_eq!(MAX_IMAGE_SIDE, 1344);
        assert_eq!(MAX_IMAGE_PIXELS, 896 * 896);
        let (nx, ny) = (1920, 1080);
        let data = vec![0u8; (nx * ny * 3) as usize];
        let (out_x, out_y, _) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        // Pixel-bound: under the 1344 side cap, budget fully used.
        assert!(out_x < MAX_IMAGE_SIDE);
        assert!(out_y < MAX_IMAGE_SIDE);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
        assert!(u64::from(out_x) * u64::from(out_y) >= MAX_IMAGE_PIXELS * 99 / 100);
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
}

#[cfg(test)]
mod spike_tests {
    use super::*;

    /// Slice-1 host proof: loads a tiny GGUF and generates text.
    /// Run with: ESSENCIA_SPIKE_GGUF=/path/to/stories15M-q4_0.gguf \
    ///   cargo test -p essencia-inference --features native-llama \
    ///   spike_tiny_gguf -- --ignored --nocapture
    #[test]
    #[ignore = "requires a tiny GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_tiny_gguf_generates() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a tiny GGUF path");
        let config = LlamaConfig {
            max_tokens: 24,
            ..LlamaConfig::default()
        };
        let stats = generate_measured(&model, "Hello, my name is", &config, 0.0)
            .expect("tiny GGUF generation");
        eprintln!(
            "generated {} tokens (prefill {} ms, decode {} ms): {:?}",
            stats.generated_tokens, stats.prefill_ms, stats.decode_ms, stats.text
        );
        assert!(!stats.text.trim().is_empty(), "model produced no text");
    }

    /// ADR-0011 pre-warm proof: warm → generate twice (second hits the
    /// resident cache with a fresh context/KV) → unload → generate
    /// again (reloads). Run like the tiny-GGUF spike above.
    #[test]
    #[ignore = "requires a tiny GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_warm_cache_generates_repeatedly() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a tiny GGUF path");
        let config = LlamaConfig {
            max_tokens: 16,
            ..LlamaConfig::default()
        };
        warm_text_engine(&model, 0).expect("warm should load the tiny model");
        // Second warm for the same key must be a cheap cache hit.
        warm_text_engine(&model, 0).expect("re-warm should hit the cache");
        let first = generate_text(&model, "Hello, my name is", &config, 0.0)
            .expect("generation 1 (warm cache)");
        let second = generate_text(&model, "The capital of France is", &config, 0.0)
            .expect("generation 2 (fresh context on cached model)");
        assert!(!first.trim().is_empty(), "first generation produced text");
        assert!(!second.trim().is_empty(), "second generation produced text");
        unload_text_engine();
        let third = generate_text(&model, "Once upon a time", &config, 0.0)
            .expect("generation 3 (reload after unload)");
        assert!(
            !third.trim().is_empty(),
            "post-unload generation produced text"
        );
        unload_text_engine();
    }

    /// Regression proof for the v0.3.0 double-accept grammar abort:
    /// runs `generate_text_with_schema` with `EXTRACTION_JSON_SCHEMA`
    /// end-to-end against a real Qwen3.5 GGUF (`LlamaSampler::sample`
    /// already accepts tokens internally; calling `accept` again
    /// emptied `grammar.stacks` and aborted on token 1).
    #[test]
    #[ignore = "requires an instruction GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_extraction_schema_completes_without_double_accept() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a Qwen3.5 GGUF path");
        let prompt = crate::prompt::build_chat_prompt(
            crate::prompt::SYSTEM_PROMPT,
            "Call dentist tomorrow",
            false,
        );
        let config = LlamaConfig {
            max_tokens: 256,
            ..LlamaConfig::default()
        };
        let raw = generate_text_with_schema(
            &model,
            &prompt,
            &config,
            0.1,
            Some(crate::prompt::EXTRACTION_JSON_SCHEMA),
        )
        .expect("grammar-constrained generation must not abort");
        assert!(
            crate::extraction::parse_llm_json(&raw).is_ok(),
            "expected valid extraction JSON, got: {raw:?}"
        );
    }

    /// Slice-5 host proof: loads a multimodal GGUF + projector and
    /// describes the test image. Run with ESSENCIA_SPIKE_GGUF,
    /// ESSENCIA_SPIKE_MMPROJ and ESSENCIA_SPIKE_IMAGE set (see the
    /// text spike test for the cargo invocation).
    #[test]
    #[ignore = "requires GGUF + mmproj + image via ESSENCIA_SPIKE_*"]
    fn spike_vision_describes_image() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a multimodal GGUF path");
        let mmproj = std::env::var("ESSENCIA_SPIKE_MMPROJ")
            .expect("set ESSENCIA_SPIKE_MMPROJ to the mmproj path");
        let image = std::env::var("ESSENCIA_SPIKE_IMAGE")
            .expect("set ESSENCIA_SPIKE_IMAGE to a PNG/JPEG path");
        let prompt = crate::prompt::build_chat_prompt(
            "You are a helpful assistant. Answer concisely.",
            "What is shown in this image? Answer in one short sentence.",
            true,
        );
        let config = LlamaConfig {
            max_tokens: 128,
            ..LlamaConfig::default()
        };
        let text = generate_with_image(&model, &mmproj, &image, &prompt, &config, 0.0)
            .expect("vision generation");
        eprintln!("vision reply: {text:?}");
        assert!(!text.trim().is_empty(), "model produced no text");
    }

    /// Slice-1 calibration proof on the host: benchmarks CPU thread
    /// counts and shows the selection policy picking a winner.
    #[test]
    #[ignore = "requires a tiny GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_benchmark_and_choose() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a tiny GGUF path");
        let results = benchmark_text_model(&model, &[1, 2, 4]);
        for result in &results {
            eprintln!(
                "{} threads={} load_ok={} correct={} prefill={:.0} tok/s decode={:.0} tok/s ttft={} ms rss={:?} KiB",
                result.backend.as_str(),
                result.threads,
                result.load_ok,
                result.correct_text,
                result.prefill_tok_s,
                result.decode_tok_s,
                result.time_to_first_token_ms,
                result.peak_rss_kib
            );
        }
        let winner = crate::bench::choose_config(&results, "tiny.gguf");
        eprintln!("chosen: {winner:?}");
        // The tiny story model is a base model: it loads and runs (the
        // measurements above are the spike proof) but cannot pass the
        // instruction correctness probe, so no winner is expected
        // here — `choose_config` declines honestly. Winner selection
        // itself is covered by the synthetic policy tests in bench.rs
        // and will be exercised end-to-end with an instruct model.
        assert!(results.iter().any(|r| r.load_ok));
        assert!(
            results
                .iter()
                .any(|r| r.prefill_tok_s > 0.0 && r.decode_tok_s > 0.0)
        );
    }
}
