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
/// vector; `target_dims >= raw.len()` keeps every dimension.
pub fn finalize_embedding(raw: &[f32], target_dims: usize) -> Vec<f32> {
    let mut out: Vec<f32> = raw.iter().copied().take(target_dims).collect();
    essencia_core::search_hybrid::l2_normalize(&mut out);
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
    }
}
