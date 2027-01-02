//! Pure hybrid-search math (ADR-0109 Phase 2): canonical embedding text,
//! content-hash staleness, f32 little-endian vector codecs, and Reciprocal
//! Rank Fusion (RRF).
//!
//! Deliberately feature-free: no `store` (rusqlite) or `ffi` (uniffi)
//! dependency, so the desktop `--no-default-features` build compiles it too.
//! The SQLite side (staleness queue, exact cosine scan, hybrid query) lives
//! in [`crate::store_embeddings`] and reuses these helpers verbatim.

use crate::crypto::content_hash;
use crate::domain::{Capture, normalize_tags};
use crate::ids::EntityId;

/// The canonical embedding text of a capture (ADR-0109 §1): title, summary,
/// body, transcript, normalized tags, and image caption, joined with single
/// spaces and blank parts dropped. Deterministic and hash-stable — an edit,
/// AI enrichment, or sync arrival that changes any part changes the text,
/// which flips [`embedding_content_hash`] and marks the stored vector stale.
///
/// Links are deliberately NOT part of the text: they are already covered by
/// the expanded FTS5 row (`0009_local_search_index.sql`), and embeddings
/// carry semantics, not URLs.
pub fn embedding_source_text(capture: &Capture) -> String {
    embedding_source_text_parts(
        &capture.title,
        &capture.summary,
        &capture.body,
        capture.transcript.as_deref(),
        &capture.tags,
        capture.image_caption.as_deref(),
    )
}

/// Parts-based form of [`embedding_source_text`] for callers that hold
/// the fields without a full [`Capture`] (the slim staleness scan in
/// `store_embeddings`). Byte-identical output to the capture form:
/// the capture form delegates here.
pub fn embedding_source_text_parts(
    title: &str,
    summary: &str,
    body: &str,
    transcript: Option<&str>,
    tags: &[String],
    image_caption: Option<&str>,
) -> String {
    let tags = normalize_tags(tags.iter()).join(" ");
    [
        title.trim(),
        summary.trim(),
        body.trim(),
        transcript.unwrap_or("").trim(),
        tags.trim(),
        image_caption.unwrap_or("").trim(),
    ]
    .into_iter()
    .filter(|part| !part.is_empty())
    .collect::<Vec<_>>()
    .join(" ")
}

/// BLAKE3 content hash of the canonical embedding text — the staleness
/// marker stored beside every vector ([`crate::store_embeddings`]).
pub fn embedding_content_hash(text: &str) -> String {
    content_hash(text.as_bytes())
}

/// L2-normalizes `vec` in place. Empty or all-zero vectors are left
/// untouched (a zero norm cannot be divided out); non-finite results are
/// guarded the same way, so the helper never produces NaN vectors.
pub fn l2_normalize(vec: &mut [f32]) {
    let sum_squares = vec.iter().map(|value| value * value).sum::<f32>();
    if !sum_squares.is_finite() || sum_squares <= 0.0 {
        return;
    }
    let norm = sum_squares.sqrt();
    if !norm.is_finite() || norm <= 0.0 {
        return;
    }
    for value in vec.iter_mut() {
        *value /= norm;
    }
}

/// Encodes `vec` as f32 little-endian bytes (the `capture_embeddings.vec`
/// storage format, `dims * 4` bytes).
pub fn encode_f32_le(vec: &[f32]) -> Vec<u8> {
    let mut out = Vec::with_capacity(vec.len() * 4);
    for value in vec {
        out.extend_from_slice(&value.to_le_bytes());
    }
    out
}

/// Cosine dot product of `a` against a stored little-endian blob. `None`
/// when the blob length does not match `a.len() * 4` (a stored vector from
/// a different model/dims can never be compared against this query).
pub fn dot_f32_le(a: &[f32], blob: &[u8]) -> Option<f32> {
    if blob.len() != a.len() * 4 {
        return None;
    }
    let mut sum = 0.0;
    for (value, chunk) in a.iter().zip(blob.as_chunks::<4>().0) {
        let stored = f32::from_le_bytes(*chunk);
        sum += value * stored;
    }
    Some(sum)
}

/// Fuses the FTS5 leg (rank order, best first) and the semantic leg
/// (`(capture_id, cosine)` pairs, any order) by Reciprocal Rank Fusion
/// (ADR-0109 §3): `score(id) = Σ 1 / (k + rank)` over the legs an id
/// appears in, ranks 1-based. Semantic entries below `min_cosine` are
/// dropped before ranking, so unrelated queries never inject semantic noise.
/// Returns at most `limit` ids, best score first; ties break by id ascending
/// so results are deterministic.
pub fn rrf_fuse(
    fts_ids: &[EntityId],
    vec_scored: &[(EntityId, f32)],
    k: f32,
    min_cosine: f32,
    limit: usize,
) -> Vec<EntityId> {
    let mut scores: Vec<(EntityId, f32)> = Vec::new();
    fn bump(scores: &mut Vec<(EntityId, f32)>, k: f32, id: &EntityId, rank: usize) {
        let contribution = 1.0 / (k + rank as f32 + 1.0);
        match scores.iter_mut().find(|(existing, _)| existing == id) {
            Some((_, score)) => *score += contribution,
            None => scores.push((id.clone(), contribution)),
        }
    }
    for (rank, id) in fts_ids.iter().enumerate() {
        bump(&mut scores, k, id, rank);
    }
    // Rank the semantic leg by cosine (descending), keeping only entries at
    // or above the noise floor.
    let mut ranked: Vec<&(EntityId, f32)> = vec_scored
        .iter()
        .filter(|(_, cosine)| *cosine >= min_cosine)
        .collect();
    ranked.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
    for (rank, (id, _)) in ranked.iter().enumerate() {
        bump(&mut scores, k, id, rank);
    }
    scores.sort_by(|a, b| {
        b.1.partial_cmp(&a.1)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| a.0.cmp(&b.0))
    });
    scores.truncate(limit);
    scores.into_iter().map(|(id, _)| id).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::{CaptureLink, SyncStamp};

    fn note(title: &str, body: &str) -> Capture {
        Capture::note(title, body, SyncStamp::legacy())
    }

    #[test]
    fn source_text_joins_parts_and_drops_blanks() {
        let mut capture = note("Dentist", "Root canal filling");
        capture.transcript = Some("called the clinic".to_string());
        capture.tags = vec!["  #Health ".to_string(), "health".to_string()];
        capture.image_caption = Some("x-ray".to_string());
        assert_eq!(
            embedding_source_text(&capture),
            "Dentist Root canal filling called the clinic Health x-ray"
        );
    }

    #[test]
    fn source_text_of_blank_capture_is_blank() {
        // Only ignorable decoration: still blank, so the capture is not
        // worth embedding (the staleness queue skips it).
        let mut capture = note("   ", "  ");
        capture.transcript = Some("  ".to_string());
        capture.image_caption = Some(String::new());
        capture.links = vec![CaptureLink {
            url: "https://example.com".to_string(),
            title: "Example".to_string(),
            domain: "example.com".to_string(),
        }];
        assert!(embedding_source_text(&capture).trim().is_empty());
    }

    #[test]
    fn content_hash_changes_on_any_text_edit() {
        let text = embedding_source_text(&note("Idea", "body"));
        let mut edited = note("Idea", "body");
        edited.body = "edited body".to_string();
        let edited_text = embedding_source_text(&edited);
        assert_ne!(
            embedding_content_hash(&text),
            embedding_content_hash(&edited_text)
        );
        // Same text always hashes the same (staleness only on real change).
        assert_eq!(embedding_content_hash(&text), embedding_content_hash(&text));
    }

    #[test]
    fn l2_normalize_reaches_unit_norm_and_guards_degenerate_vectors() {
        let mut vec = vec![3.0, 4.0];
        l2_normalize(&mut vec);
        assert!((vec.iter().map(|v| v * v).sum::<f32>().sqrt() - 1.0).abs() < 1e-6);
        assert!((vec[0] - 0.6).abs() < 1e-6);
        // Empty and all-zero vectors are untouched (no panic, no NaN).
        let mut empty: Vec<f32> = Vec::new();
        l2_normalize(&mut empty);
        assert!(empty.is_empty());
        let mut zero = vec![0.0, 0.0];
        l2_normalize(&mut zero);
        assert_eq!(zero, vec![0.0, 0.0]);
    }

    #[test]
    fn f32_le_codec_round_trips_in_little_endian_order() {
        let vec = vec![1.0, -2.5];
        let blob = encode_f32_le(&vec);
        assert_eq!(blob.len(), 8);
        assert_eq!(&blob[..4], &1.0f32.to_le_bytes());
        assert_eq!(dot_f32_le(&vec, &blob), Some(1.0 * 1.0 + (-2.5) * (-2.5)));
    }

    #[test]
    fn dot_f32_le_rejects_length_mismatch() {
        let vec = vec![1.0, 2.0, 3.0];
        assert_eq!(dot_f32_le(&vec, &encode_f32_le(&vec[..2])), None);
        assert_eq!(dot_f32_le(&[], &[]), Some(0.0));
    }

    #[test]
    fn rrf_fuses_both_legs_and_respects_noise_floor_and_limit() {
        let a = EntityId::new();
        let b = EntityId::new();
        let c = EntityId::new();
        // Both legs hit `a` (b only FTS, c only semantic) → a ranks first.
        let fused = rrf_fuse(
            &[a.clone(), b.clone()],
            &[(a.clone(), 0.9), (c.clone(), 0.8), (b.clone(), 0.4)],
            60.0,
            0.35,
            10,
        );
        assert_eq!(fused, vec![a.clone(), b.clone(), c]);
        // `b`'s 0.4 cosine is below the floor → its semantic leg is dropped,
        // leaving it FTS-only.
        let fused = rrf_fuse(
            std::slice::from_ref(&b),
            &[(b.clone(), 0.34)],
            60.0,
            0.35,
            10,
        );
        assert_eq!(fused.len(), 1);
        assert_eq!(fused[0], b);
        // `limit` truncates best-first.
        let fused = rrf_fuse(&[a.clone(), b.clone()], &[], 60.0, 0.35, 1);
        assert_eq!(fused, vec![a]);
    }
}
