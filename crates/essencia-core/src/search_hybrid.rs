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

/// Hard cap on embedding dimensions accepted from callers or compared in
/// cosine scans. Covers every supported embedding model (current built-in
/// is 384 dims, MRL targets 256–768) while rejecting hostile or corrupt
/// oversized vectors before they can bloat the database or scan cost.
pub const MAX_EMBEDDING_DIMS: usize = 4096;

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

/// L2-normalizes `vec` in place, returning `true` when `vec` now holds
/// a unit vector. The norm accumulates in `f64` (as in
/// [`crate::diarization::l2_normalize`]), so finite extremes normalize
/// correctly instead of overflowing to `inf` (`[1e20, 1e20]`) or
/// underflowing to zero (`[3e-30, 4e-30]`) the way an `f32` sum of
/// squares did — both used to slip through un-normalized and distort
/// or silently miss every cosine comparison.
///
/// Empty, all-zero, and non-finite (`NaN`/`±inf` component) vectors have
/// no direction to normalize: they return `false` and are zeroed, so
/// the helper never leaves a `NaN`/`inf` vector behind for a caller
/// that ignores the result. Callers that persist or query with the
/// vector must check the return value and reject/skip on `false`
/// (a zero vector is not a usable embedding).
pub fn l2_normalize(vec: &mut [f32]) -> bool {
    if vec.is_empty() || vec.iter().any(|value| !value.is_finite()) {
        vec.fill(0.0);
        return false;
    }
    let sum_squares: f64 = vec
        .iter()
        .map(|value| f64::from(*value) * f64::from(*value))
        .sum();
    let norm = sum_squares.sqrt();
    if !norm.is_finite() || norm <= 0.0 {
        vec.fill(0.0);
        return false;
    }
    for value in vec.iter_mut() {
        *value = (f64::from(*value) / norm) as f32;
    }
    true
}

/// Validates an embedding vector before storage or comparison: non-empty,
/// within [`MAX_EMBEDDING_DIMS`], all finite, and with a finite positive
/// squared norm (rejects all-zero and overflow/normalization hazards).
pub fn validate_embedding_vector(vec: &[f32]) -> Result<(), &'static str> {
    if vec.is_empty() {
        return Err("embedding vector is empty");
    }
    if vec.len() > MAX_EMBEDDING_DIMS {
        return Err("embedding vector has too many dimensions");
    }
    if vec.iter().any(|value| !value.is_finite()) {
        return Err("embedding vector contains non-finite values");
    }
    let sum_squares: f64 = vec.iter().map(|v| f64::from(*v) * f64::from(*v)).sum();
    if !sum_squares.is_finite() || sum_squares <= 0.0 {
        return Err("embedding vector is zero or overflows its norm");
    }
    Ok(())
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

/// Dot product of `a` against a stored little-endian blob. `None`
/// when the blob length does not match `a.len() * 4` (a stored vector from
/// a different model/dims can never be compared against this query), or
/// when either side carries a non-finite component / the result is
/// non-finite (a corrupt or pre-hygiene stored row must never score —
/// an `inf` dot used to clear every noise floor and rank first).
/// Accumulates in `f64` so extreme stored components cannot overflow
/// the sum before the caller range-checks it.
pub fn dot_f32_le(a: &[f32], blob: &[u8]) -> Option<f32> {
    if a.is_empty() || a.len() > MAX_EMBEDDING_DIMS {
        return None;
    }
    if blob.len() != a.len() * 4 {
        return None;
    }
    let mut sum = 0.0_f64;
    let mut query_nonzero = false;
    let mut stored_nonzero = false;
    for (value, chunk) in a.iter().zip(blob.as_chunks::<4>().0) {
        if !value.is_finite() {
            return None;
        }
        let stored = f32::from_le_bytes(*chunk);
        if !stored.is_finite() {
            return None;
        }
        query_nonzero |= *value != 0.0;
        stored_nonzero |= stored != 0.0;
        sum += f64::from(*value) * f64::from(stored);
    }
    if !query_nonzero || !stored_nonzero {
        return None;
    }
    let sum = sum as f32;
    sum.is_finite().then_some(sum)
}

/// Fuses the FTS5 leg (rank order, best first) and the semantic leg
/// (`(capture_id, cosine)` pairs, any order) by Reciprocal Rank Fusion
/// (ADR-0109 §3): `score(id) = Σ 1 / (k + rank)` over the legs an id
/// appears in, ranks 1-based. Semantic entries below `min_cosine` (or
/// with a non-finite cosine) are dropped before ranking, so unrelated
/// queries never inject semantic noise. Duplicate ids count once per
/// leg (FTS keeps its first rank, semantic keeps its best cosine).
/// Returns at most `limit` ids, best score first; every tie — equal
/// cosines in the semantic leg and equal fused scores — breaks by id
/// ascending, so the output never depends on the semantic leg's input
/// order.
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
    let mut fts_rank = 0;
    for (index, id) in fts_ids.iter().enumerate() {
        if fts_ids[..index].contains(id) {
            continue;
        }
        bump(&mut scores, k, id, fts_rank);
        fts_rank += 1;
    }
    // Rank the semantic leg by cosine (descending, ties by id
    // ascending), keeping only finite entries at or above the noise
    // floor, one per id (its best cosine).
    let mut ranked: Vec<&(EntityId, f32)> = Vec::new();
    for entry in vec_scored
        .iter()
        .filter(|(_, cosine)| cosine.is_finite() && *cosine >= min_cosine)
    {
        match ranked.iter_mut().find(|existing| existing.0 == entry.0) {
            Some(existing) if entry.1 > existing.1 => *existing = entry,
            Some(_) => {}
            None => ranked.push(entry),
        }
    }
    ranked.sort_by(|a, b| {
        b.1.partial_cmp(&a.1)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| a.0.cmp(&b.0))
    });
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
        assert!(l2_normalize(&mut vec));
        assert!((vec.iter().map(|v| v * v).sum::<f32>().sqrt() - 1.0).abs() < 1e-6);
        assert!((vec[0] - 0.6).abs() < 1e-6);
        // Empty and all-zero vectors have no direction: rejected.
        let mut empty: Vec<f32> = Vec::new();
        assert!(!l2_normalize(&mut empty));
        assert!(empty.is_empty());
        let mut zero = vec![0.0, 0.0];
        assert!(!l2_normalize(&mut zero));
        assert_eq!(zero, vec![0.0, 0.0]);
    }

    #[test]
    fn l2_normalize_handles_finite_extremes_and_rejects_non_finite() {
        // Huge components: an f32 sum of squares overflowed to inf and
        // left the vector un-normalized; f64 accumulation must not.
        for raw in [
            [1e20, 1e20],
            [f32::MAX, 0.0],
            [1.8e38, 2.4e38], // 3-4-5 direction at f32 scale
            [3e-30, 4e-30],   // f32 squares underflow to zero
            [1e-40, 0.0],     // subnormal-adjacent magnitude
        ] {
            let mut vec = raw.to_vec();
            assert!(l2_normalize(&mut vec), "finite extreme {raw:?} rejected");
            let norm = vec.iter().map(|v| v * v).sum::<f32>().sqrt();
            assert!((norm - 1.0).abs() < 1e-6, "{raw:?} -> {vec:?}");
            assert!(vec.iter().all(|v| v.is_finite()));
        }
        let mut scaled = vec![1.8e38, 2.4e38];
        assert!(l2_normalize(&mut scaled));
        assert!((scaled[0] - 0.6).abs() < 1e-6 && (scaled[1] - 0.8).abs() < 1e-6);
        let mut tiny = vec![3e-30, 4e-30];
        assert!(l2_normalize(&mut tiny));
        assert!((tiny[0] - 0.6).abs() < 1e-6 && (tiny[1] - 0.8).abs() < 1e-6);
        // Non-finite components are rejected and zeroed, never left
        // behind for a caller that ignores the result.
        for raw in [
            [f32::NAN, 1.0],
            [1.0, f32::INFINITY],
            [f32::NEG_INFINITY, 0.0],
        ] {
            let mut vec = raw.to_vec();
            assert!(!l2_normalize(&mut vec), "non-finite {raw:?} accepted");
            assert_eq!(vec, vec![0.0, 0.0]);
        }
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
    fn validate_embedding_vector_rejects_degenerate_and_oversized_vectors() {
        assert!(validate_embedding_vector(&[1.0, 0.0]).is_ok());
        assert!(validate_embedding_vector(&[]).is_err());
        assert!(validate_embedding_vector(&[0.0, -0.0]).is_err());
        assert!(validate_embedding_vector(&[f32::NAN, 1.0]).is_err());
        assert!(validate_embedding_vector(&[f32::INFINITY, 1.0]).is_err());
        assert!(validate_embedding_vector(&[f32::MAX, 1.0]).is_ok()); // f64 norm: finite extremes normalize
        assert!(validate_embedding_vector(&vec![1.0; MAX_EMBEDDING_DIMS + 1]).is_err());
        assert!(validate_embedding_vector(&vec![1.0; MAX_EMBEDDING_DIMS]).is_ok());
    }

    #[test]
    fn dot_f32_le_rejects_length_mismatch_and_invalid_vectors() {
        let vec = vec![1.0, 2.0, 3.0];
        assert_eq!(dot_f32_le(&vec, &encode_f32_le(&vec[..2])), None);
        assert_eq!(dot_f32_le(&[], &[]), None);
        assert_eq!(dot_f32_le(&[0.0, 0.0], &encode_f32_le(&[1.0, 0.0])), None);
        assert_eq!(dot_f32_le(&[1.0, 0.0], &encode_f32_le(&[0.0, 0.0])), None);
        assert_eq!(
            dot_f32_le(&[f32::NAN, 0.0], &encode_f32_le(&[1.0, 0.0])),
            None
        );
        assert_eq!(
            dot_f32_le(&[1.0, 0.0], &encode_f32_le(&[f32::NAN, 0.0])),
            None
        );
        let oversized = vec![1.0; MAX_EMBEDDING_DIMS + 1];
        assert_eq!(dot_f32_le(&oversized, &encode_f32_le(&oversized)), None);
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

    #[test]
    fn rrf_ties_break_by_id_regardless_of_semantic_input_order() {
        let mut ids = [EntityId::new(), EntityId::new(), EntityId::new()];
        ids.sort();
        let (a, b, c) = (ids[0].clone(), ids[1].clone(), ids[2].clone());
        // Equal cosines: semantic ranks (and the fused order) follow id
        // ascending, whichever order the caller supplied them in.
        let forward = rrf_fuse(
            &[],
            &[(a.clone(), 0.9), (b.clone(), 0.9), (c.clone(), 0.9)],
            60.0,
            0.35,
            10,
        );
        let shuffled = rrf_fuse(
            &[],
            &[(c.clone(), 0.9), (a.clone(), 0.9), (b.clone(), 0.9)],
            60.0,
            0.35,
            10,
        );
        assert_eq!(forward, vec![a, b, c]);
        assert_eq!(shuffled, forward);
    }

    #[test]
    fn rrf_counts_duplicate_ids_once_per_leg_and_drops_non_finite() {
        let x = EntityId::new();
        let y = EntityId::new();
        // Duplicate semantic entries for `y` must not double-count:
        // deduped, `x` (both legs) beats `y` (semantic only).
        let fused = rrf_fuse(
            std::slice::from_ref(&x),
            &[(y.clone(), 0.9), (y.clone(), 0.9), (x.clone(), 0.8)],
            60.0,
            0.35,
            10,
        );
        assert_eq!(fused, vec![x.clone(), y.clone()]);
        // Duplicate FTS entries likewise keep only the first rank.
        let fused = rrf_fuse(
            &[y.clone(), y.clone(), x.clone()],
            &[(x.clone(), 0.9)],
            60.0,
            0.35,
            10,
        );
        assert_eq!(fused, vec![x.clone(), y.clone()]);
        // NaN/inf cosines never enter the semantic leg.
        let fused = rrf_fuse(
            &[],
            &[(x.clone(), f32::NAN), (y.clone(), f32::INFINITY)],
            60.0,
            0.35,
            10,
        );
        assert!(fused.is_empty());
    }
}
