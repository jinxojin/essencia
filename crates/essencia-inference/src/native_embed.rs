//! GGUF embedding runner (ADR-0109 §2): a resident single-entry embedding
//! model cache plus a mean-pooling embedding call through the already-linked
//! `llama.cpp` (zero new native runtimes).
//!
//! Kept deliberately separate from the text engine's `ENGINE_CACHE`
//! (ADR-0011): the embedder is its own single resident entry so the shell can
//! hand RAM over cleanly (ADR-0109 §4 — unload the embedder before loading
//! LiteRT-LM, release LiteRT-LM before an embedding backfill burst), while
//! sharing the one process-wide [`backend`] via `native_llama::backend()`.
//! Behind the `native-llama` feature only; pure builds never compile it.

use std::num::NonZeroU32;
use std::path::Path;
use std::sync::{Arc, Mutex};

use llama_cpp_2::context::params::{LlamaContextParams, LlamaPoolingType};
use llama_cpp_2::llama_backend::LlamaBackend;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::LlamaModel;
use llama_cpp_2::model::params::LlamaModelParams;

use crate::embed::{
    EmbeddingProfile, effective_embed_ctx, finalize_embedding, format_embedding_input,
    truncate_embed_tokens,
};
use crate::extraction::InferenceError;
use crate::native_llama::{backend, unavailable};

struct CachedEmbeddingModel {
    key: String,
    model: Arc<LlamaModel>,
}

/// Single-entry resident embedding model (ADR-0011 discipline): one mutex,
/// replace-drops the previous entry. The cache lock is never held across a
/// context/decode call (same invariant as the text engine's cache).
static EMBED_CACHE: Mutex<Option<CachedEmbeddingModel>> = Mutex::new(None);

fn cached_embedding_model(
    backend: &LlamaBackend,
    model_path: &str,
) -> Result<Arc<LlamaModel>, InferenceError> {
    let key = model_path.to_owned();
    // Same shape as the text engine's `cached_model`: one lock scope, load
    // inside it (never across a decode), replace drops the previous entry.
    let mut guard = EMBED_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    // Same hit pattern as the text engine's `cached_model`.
    let hit = guard
        .as_ref()
        .filter(|cached| cached.key == key)
        .map(|cached| Arc::clone(&cached.model));
    if let Some(model) = hit {
        return Ok(model);
    }
    let model = Arc::new(
        LlamaModel::load_from_file(backend, model_path, &LlamaModelParams::default())
            .map_err(|err| unavailable(format!("failed to load embedding model: {err}")))?,
    );
    *guard = Some(CachedEmbeddingModel {
        key,
        model: Arc::clone(&model),
    });
    Ok(model)
}

/// Embeds one text as a query (`is_query = true`) or document with the
/// profile's asymmetric prefix, then truncates to `target_dims` and
/// L2-normalizes (ADR-0109 §2). `threads` clamps to 1..=16 like the text
/// engine. Mean pooling over the sequence via
/// [`LlamaContextParams::with_embeddings`] + [`LlamaPoolingType::Mean`].
pub fn embed_text(
    model_path: &str,
    profile: EmbeddingProfile,
    is_query: bool,
    text: &str,
    target_dims: usize,
    threads: i32,
) -> Result<Vec<f32>, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "embedding model file not found: {model_path}"
        )));
    }
    let backend = backend()?;
    let model = cached_embedding_model(backend, model_path)?;

    let input = format_embedding_input(profile, is_query, text);
    // `parse_special = false`: capture text must never inject special tokens.
    let mut tokens = model.vocab().tokenize(input.as_bytes(), true, false);
    if tokens.is_empty() {
        return Err(InferenceError::Rejected(
            "embedding input tokenized to nothing".to_owned(),
        ));
    }

    let effective_ctx = effective_embed_ctx(model.n_ctx_train());
    let ctx_params = LlamaContextParams::default()
        .with_n_ctx(NonZeroU32::new(effective_ctx))
        .with_n_batch(effective_ctx)
        .with_n_ubatch(effective_ctx)
        .with_n_threads(threads.clamp(1, 16))
        .with_embeddings(true)
        .with_pooling_type(LlamaPoolingType::Mean);
    let mut ctx = model
        .new_context(backend, ctx_params)
        .map_err(|err| unavailable(format!("llama.cpp embedding context failed: {err}")))?;

    let max_tokens = (ctx.n_ubatch() as usize)
        .min(ctx.n_ctx() as usize)
        .min(effective_ctx as usize)
        .max(1);
    truncate_embed_tokens(&mut tokens, max_tokens);

    let mut batch = LlamaBatch::new(tokens.len(), 1);
    for (pos, token) in tokens.iter().enumerate() {
        // Mean pooling expects every token marked as an output.
        batch
            .add(*token, pos as i32, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp embedding batch failed: {err}")))?;
    }
    ctx.decode(&mut batch)
        .map_err(|err| unavailable(format!("llama.cpp embedding decode failed: {err}")))?;

    let pooled = ctx
        .embeddings_seq_ith(0)
        .map_err(|_| unavailable("embedding model produced no pooled vector".to_owned()))?;
    Ok(finalize_embedding(pooled, target_dims))
}

/// Drops the resident embedding model, freeing RAM for the next engine
/// (ADR-0011 / ADR-0109 §4 handoff). Idempotent; never fails.
pub fn unload_embedding_engine() {
    let mut guard = EMBED_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    *guard = None;
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Host GGUF parity check (manual, needs a real embedding GGUF):
    /// `ESSENCIA_EMBED_GGUF=/path/to/embedding.gguf cargo test -p
    /// essencia-inference --features native-llama -- --ignored --nocapture`.
    /// Proves the runner yields a unit-normalized vector of the requested
    /// MRL dims and is deterministic across calls (pooling parity baseline
    /// before pinning a catalog SHA-256, ADR-0109 §2).
    #[test]
    #[ignore = "requires a host GGUF embedding model via ESSENCIA_EMBED_GGUF"]
    fn gguf_embedding_parity() {
        let path = std::env::var("ESSENCIA_EMBED_GGUF").expect("set ESSENCIA_EMBED_GGUF");
        let vec = embed_text(
            &path,
            EmbeddingProfile::E5,
            false,
            "root canal filling",
            256,
            4,
        )
        .expect("embedding run");
        assert_eq!(vec.len(), 256);
        let norm: f32 = vec.iter().map(|v| v * v).sum::<f32>().sqrt();
        assert!((norm - 1.0).abs() < 0.01, "not unit-normalized: {norm}");
        let again = embed_text(
            &path,
            EmbeddingProfile::E5,
            false,
            "root canal filling",
            256,
            4,
        )
        .expect("second embedding run");
        assert_eq!(vec, again, "pooling must be deterministic");
    }

    #[test]
    #[ignore = "requires a host GGUF embedding model via ESSENCIA_EMBED_GGUF"]
    fn gguf_embedding_long_tape_input_never_aborts() {
        let path = std::env::var("ESSENCIA_EMBED_GGUF").expect("set ESSENCIA_EMBED_GGUF");
        let long_transcript =
            "quarterly roadmap review discussing release dates audio chunking and testing notes. "
                .repeat(140);
        assert!(long_transcript.len() > 10_000);
        let vec = embed_text(&path, EmbeddingProfile::E5, false, &long_transcript, 256, 4)
            .expect("long embedding run must truncate safely instead of aborting");
        assert_eq!(vec.len(), 256);
        let norm: f32 = vec.iter().map(|v| v * v).sum::<f32>().sqrt();
        assert!((norm - 1.0).abs() < 0.01, "not unit-normalized: {norm}");
    }
}
