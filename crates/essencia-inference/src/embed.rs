//! Embedding profile formatting and MRL finalization (ADR-0109 §2).
//!
//! Pure module — always compiled, zero native dependencies. The native
//! runner ([`crate::native_embed`]) applies these helpers around the
//! llama.cpp pooling call; the prefix table below mirrors the model-declared
//! query/document formats so query and document legs stay asymmetric.

/// Asymmetric prompt families supported by the optional GGUF embedder.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EmbeddingProfile {
    /// `multilingual-e5-small` style: `query: ` / `passage: ` prefixes.
    E5,
    /// EmbeddingGemma style: `task: search result | query: ` for queries,
    /// `title: none | text: ` for documents.
    EmbeddingGemma,
}

impl EmbeddingProfile {
    /// Prefix for query-side text.
    pub fn query_prefix(self) -> &'static str {
        match self {
            Self::E5 => "query: ",
            Self::EmbeddingGemma => "task: search result | query: ",
        }
    }

    /// Prefix for document-side text.
    pub fn passage_prefix(self) -> &'static str {
        match self {
            Self::E5 => "passage: ",
            Self::EmbeddingGemma => "title: none | text: ",
        }
    }
}

/// Upper cap for embedding context windows.
pub const EMBED_N_CTX_CAP: u32 = 2048;

/// Effective context/batch/ubatch limit for an embedding model: never
/// exceed `EMBED_N_CTX_CAP` OR the model's trained context (`n_ctx_train`),
/// guarding non-causal BERT/E5 models (512-token limit) against GGML
/// `n_tokens <= n_ubatch` / positional-embedding `SIGABRT`s on long Tapes.
pub fn effective_embed_ctx(model_n_ctx_train: u32) -> u32 {
    let trained = if model_n_ctx_train == 0 {
        EMBED_N_CTX_CAP
    } else {
        model_n_ctx_train
    };
    EMBED_N_CTX_CAP.min(trained).max(1)
}

/// Truncates tokenized embedding input to `max_tokens`. When truncation
/// occurs and `max_tokens >= 2`, preserves the first `max_tokens - 1` tokens
/// plus the original trailing token so BERT/E5 EOS/SEP termination stays intact.
pub fn truncate_embed_tokens<T: Copy>(tokens: &mut Vec<T>, max_tokens: usize) {
    if tokens.len() <= max_tokens {
        return;
    }
    if max_tokens == 0 {
        tokens.clear();
    } else if max_tokens == 1 {
        tokens.truncate(1);
    } else {
        let last = tokens[tokens.len() - 1];
        tokens.truncate(max_tokens - 1);
        tokens.push(last);
    }
}

/// Applies the model-declared query/document prefix (ADR-0109 §2): every
/// indexed passage and every query goes through the same formatter, so the
/// two legs of hybrid search stay symmetric with training-time formatting.
pub fn format_embedding_input(profile: EmbeddingProfile, is_query: bool, text: &str) -> String {
    let prefix = if is_query {
        profile.query_prefix()
    } else {
        profile.passage_prefix()
    };
    format!("{prefix}{text}")
}

/// MRL finalize (ADR-0109 §2): truncate to `target_dims`, then
/// L2-normalize — reusing the core's single normalization helper so storage
/// and query vectors share one code path. `target_dims = 0` yields an empty
/// vector; `target_dims >= raw.len()` keeps every dimension. A raw vector
/// with no usable direction (all-zero or non-finite components) finalizes
/// to all zeros: the core rejects it on upsert and ignores it as a query,
/// so a failed embed can never persist or rank.
pub fn finalize_embedding(raw: &[f32], target_dims: usize) -> Vec<f32> {
    let mut out: Vec<f32> = raw.iter().copied().take(target_dims).collect();
    // Invalid raw vectors finalize to zeros (see above); the upsert /
    // query guards downstream reject them, so the result is unused.
    let _ = essencia_core::search_hybrid::l2_normalize(&mut out);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profiles_prefix_query_and_passage_inputs() {
        assert_eq!(
            format_embedding_input(EmbeddingProfile::E5, true, "dentist"),
            "query: dentist"
        );
        assert_eq!(
            format_embedding_input(EmbeddingProfile::E5, false, "root canal"),
            "passage: root canal"
        );
        assert_eq!(
            format_embedding_input(EmbeddingProfile::EmbeddingGemma, true, "dentist"),
            "task: search result | query: dentist"
        );
        assert_eq!(
            format_embedding_input(EmbeddingProfile::EmbeddingGemma, false, "root canal"),
            "title: none | text: root canal"
        );
    }

    #[test]
    fn finalize_truncates_then_normalizes() {
        // MRL prefix [3, 4, ...] truncates to 2 dims → [3, 4] → normalize →
        // [0.6, 0.8].
        let raw = [3.0_f32, 4.0, 99.0];
        let out = finalize_embedding(&raw, 2);
        assert_eq!(out.len(), 2);
        assert!((out[0] - 0.6).abs() < 1e-6);
        assert!((out[1] - 0.8).abs() < 1e-6);
        // Zero dims yields nothing; over-wide targets keep every dim.
        assert!(finalize_embedding(&raw, 0).is_empty());
        assert_eq!(finalize_embedding(&raw, 8).len(), 3);
    }

    #[test]
    fn finalize_guards_degenerate_vectors() {
        // All-zero / empty raw vectors normalize to themselves (no NaN).
        assert_eq!(finalize_embedding(&[0.0, 0.0], 2), vec![0.0, 0.0]);
        assert!(finalize_embedding(&[], 4).is_empty());
        // Non-finite raw components finalize to zeros, never NaN/inf.
        assert_eq!(finalize_embedding(&[f32::NAN, 1.0], 2), vec![0.0, 0.0]);
        assert_eq!(finalize_embedding(&[f32::INFINITY, 0.0], 2), vec![0.0, 0.0]);
        // Finite extremes normalize by direction, not magnitude.
        let huge = finalize_embedding(&[3e20, 4e20], 2);
        assert!((huge[0] - 0.6).abs() < 1e-6 && (huge[1] - 0.8).abs() < 1e-6);
        let tiny = finalize_embedding(&[3e-30, 4e-30], 2);
        assert!((tiny[0] - 0.6).abs() < 1e-6 && (tiny[1] - 0.8).abs() < 1e-6);
    }

    #[test]
    fn effective_embed_ctx_clamps_to_trained_and_cap() {
        assert_eq!(effective_embed_ctx(512), 512);
        assert_eq!(effective_embed_ctx(2048), 2048);
        assert_eq!(effective_embed_ctx(8192), 2048);
        assert_eq!(effective_embed_ctx(0), 2048);
    }

    #[test]
    fn truncate_embed_tokens_preserves_trailing_terminator() {
        let mut short = vec![1, 2, 3];
        truncate_embed_tokens(&mut short, 5);
        assert_eq!(short, vec![1, 2, 3]);

        let mut long = vec![1, 2, 3, 4, 5, 99];
        truncate_embed_tokens(&mut long, 4);
        assert_eq!(long, vec![1, 2, 3, 99]);

        let mut single = vec![1, 2, 99];
        truncate_embed_tokens(&mut single, 1);
        assert_eq!(single, vec![1]);

        let mut empty = vec![1, 2, 99];
        truncate_embed_tokens(&mut empty, 0);
        assert!(empty.is_empty());
    }
}
