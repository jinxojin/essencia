//! Resident engine cache (ADR-0011): the single-entry text model,
//! vision projector, and prefix snapshot live behind one mutex so the
//! drop order (`mtmd` before `model`) and [`unload_text_engine`] stay
//! atomic.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use llama_cpp_2::context::session::SeqState;
use llama_cpp_2::llama_backend::LlamaBackend;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::mtmd::{MtmdContext, MtmdContextParams};
use llama_cpp_2::token::LlamaToken;

use crate::extraction::InferenceError;

use super::{backend, rejected, unavailable};

/// Single-entry resident-model + vision-projector cache (ADR-0011): keeping
/// both inside one mutex enforces drop order (`mtmd` always drops before
/// `model`) and makes [`unload_text_engine`] atomic.
pub(crate) struct CachedTextModel {
    key: String,
    model: Arc<llama_cpp_2::model::LlamaModel>,
}

pub(crate) struct CachedMtmdContext {
    key: String,
    ctx: MtmdContext,
}

/// One SYSTEM_PROMPT prefix snapshot: the ChatML system-block token prefix
/// plus its full sequence state (KV cache AND recurrent/GatedDeltaNet state,
/// captured with [`LlamaStateSeqFlags::empty()`]). `Arc<SeqState>` keeps a
/// cache hit a refcount bump instead of copying megabytes of state per
/// capture. Single-entry: RAM stays mutually exclusive with the resident
/// model (ADR-0011), and [`unload_text_engine`] frees it atomically.
pub(crate) struct CachedPrefixState {
    pub(crate) model_key: String,
    pub(crate) n_ctx: u32,
    pub(crate) prefix_tokens: Vec<LlamaToken>,
    pub(crate) state: Arc<SeqState>,
}

pub(crate) struct EngineCache {
    pub(crate) text: Option<CachedTextModel>,
    pub(crate) mtmd: Option<CachedMtmdContext>,
    pub(crate) prefix: Option<CachedPrefixState>,
    /// App-provided directory for the disk tier of the prefix snapshot
    /// (`<key>.bin` files). `None` (default) disables the disk tier —
    /// RAM-only behavior, exactly as before the disk cache existed.
    pub(crate) prefix_cache_dir: Option<PathBuf>,
}

pub(crate) static ENGINE_CACHE: Mutex<EngineCache> = Mutex::new(EngineCache {
    text: None,
    mtmd: None,
    prefix: None,
    prefix_cache_dir: None,
});

pub(crate) fn model_cache_key(model_path: &str, gpu_layers: i32) -> String {
    format!("{model_path}|gpu={gpu_layers}")
}

fn mtmd_cache_key(model_key: &str, mmproj_path: &str, threads: i32) -> String {
    format!("{model_key}|mmproj={mmproj_path}|t={threads}")
}

pub(crate) fn cached_model(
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

pub(crate) fn take_or_load_mtmd(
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

pub(crate) fn restore_mtmd(model_key: &str, key: String, ctx: MtmdContext) {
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

fn load_model(
    backend: &LlamaBackend,
    model_path: &str,
    params: &LlamaModelParams,
) -> Result<llama_cpp_2::model::LlamaModel, InferenceError> {
    llama_cpp_2::model::LlamaModel::load_from_file(backend, model_path, params)
        .map_err(|err| unavailable(format!("failed to load text model: {err}")))
}
