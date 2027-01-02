//! Local-only capture embeddings persistence (ADR-0109).
//!
//! Phase 1 landed the schema only: migration `0009_local_search_index.sql`
//! creates the `capture_embeddings` table (L2-normalized f32 vectors in
//! little-endian bytes, plus a `content_hash` staleness marker) and
//! `idx_capture_embeddings_model`. Phase 2 adds the CRUD, the staleness
//! queue, index stats, exact-cosine candidate scan, and the RRF hybrid
//! search on top of this module.
//!
//! Embeddings are model-specific derived artifacts: never synced, never
//! exported in `backup.json`, and recomputed lazily when a capture's
//! canonical embedding text no longer matches its stored `content_hash`.
//! Hard deletes (trash purge / unpair GC) cascade away the row via the
//! table's `ON DELETE CASCADE` foreign key.

use std::cmp::Ordering;
use std::collections::HashMap;

use rusqlite::params;

use crate::domain::Capture;
use crate::ids::EntityId;
use crate::search_hybrid::{
    MAX_EMBEDDING_DIMS, dot_f32_le, embedding_content_hash, embedding_source_text_parts,
    encode_f32_le, l2_normalize, rrf_fuse, validate_embedding_vector,
};
use crate::store::{Database, StoreError};

/// Candidates pulled per retrieval leg before fusion (ADR-0109 §3).
const K_CANDIDATES: usize = 40;
/// Semantic noise floor (ADR-0109 §3): calibrated on real
/// `TwinSunsLLC/multilingual-e5-small-gguf` query-vs-passage cosines
/// (anisotropic E5 space sits around 0.75–0.87): English paraphrases
/// score ~0.826–0.869 and Mongolian cross-lingual `"шүдний эмч"` scores
/// 0.7901 vs Clinic visit, while `"dentist"` negatives cap at 0.7883.
/// Anything below this never contributes to the semantic leg.
const MIN_COSINE: f32 = 0.79;
/// Reciprocal Rank Fusion constant (ADR-0109 §3).
const RRF_K: f32 = 60.0;
/// Tolerance above a true cosine of 1.0 for float error in stored
/// unit vectors. A larger score means the stored row is not unit
/// length (corrupt, or written before defensive normalization handled
/// extreme magnitudes) and must not rank: un-normalized, it would
/// clear [`MIN_COSINE`] on magnitude alone and dominate the leg.
const MAX_COSINE_TOLERANCE: f32 = 1.001;

/// A unit-length copy of a query vector, or `None` when it has no
/// usable direction (empty, all-zero, or non-finite). Query vectors
/// are normalized with the same helper as stored vectors, so cosine
/// scores are true cosines whatever magnitude the embedder returned —
/// a scaled-down query used to miss the noise floor and a scaled-up
/// one used to clear it on magnitude alone.
fn normalized_query(query_vec: &[f32]) -> Option<Vec<f32>> {
    if query_vec.len() > MAX_EMBEDDING_DIMS {
        return None;
    }
    let mut normalized = query_vec.to_vec();
    l2_normalize(&mut normalized).then_some(normalized)
}

/// Embedding index freshness for one model, for the Settings > Local
/// Models progress UI.
///
/// - `indexed_count`: active, non-blank captures whose stored `content_hash`
///   matches the current canonical embedding text for `model_id` — i.e.
///   vectors that are fresh and usable right now.
/// - `total_active_count`: active, non-trashed captures with non-blank
///   canonical embedding text — the denominator of what is actually worth
///   embedding (blank captures and Trash are excluded, matching the
///   staleness queue).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct EmbeddingIndexStats {
    pub indexed_count: usize,
    pub total_active_count: usize,
}

/// One capture's slim embedding-source fields plus its tags, as
/// grouped by `Database::for_each_embedding_source`.
struct EmbeddingSourceRow {
    id: EntityId,
    title: String,
    summary: String,
    body: String,
    transcript: Option<String>,
    image_caption: Option<String>,
    tags: Vec<String>,
}

impl EmbeddingSourceRow {
    fn text(&self) -> String {
        embedding_source_text_parts(
            &self.title,
            &self.summary,
            &self.body,
            self.transcript.as_deref(),
            &self.tags,
            self.image_caption.as_deref(),
        )
    }
}

impl Database {
    /// Active, non-trashed captures with non-blank canonical embedding text
    /// that lack a `model_id` row or whose stored `model_id`/`content_hash`
    /// mismatch the current text — oldest first, at most `limit`. The
    /// staleness queue drives lazy background re-embedding (ADR-0109 §4):
    /// callers embed in small batches and re-call.
    ///
    /// Blankness and hash comparison run in Rust (the canonical text is a
    /// Rust-side derivation, not a SQL expression), so the scan walks the
    /// active captures once per call — cheap at personal-vault scale
    /// (<= 10k captures) and correct under concurrent edits.
    pub fn list_captures_needing_embedding(
        &self,
        model_id: &str,
        limit: usize,
    ) -> Result<Vec<Capture>, StoreError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let stored = self.stored_embedding_hashes(model_id)?;
        let mut needed_ids: Vec<EntityId> = Vec::new();
        self.for_each_embedding_source(|id, text| {
            if text.trim().is_empty() {
                return true;
            }
            let fresh = stored
                .get(id.as_str())
                .is_some_and(|hash| *hash == embedding_content_hash(text));
            if !fresh {
                needed_ids.push(id.clone());
            }
            needed_ids.len() < limit
        })?;
        // Hydrate only the returned batch (links/collection_ids
        // included, exactly as the old full scan returned them).
        let mut needed = Vec::with_capacity(needed_ids.len());
        for id in &needed_ids {
            if let Some(capture) = self.capture(id)? {
                needed.push(capture);
            }
        }
        Ok(needed)
    }

    /// Stores (or replaces) one capture's embedding. Defensively
    /// L2-normalizes `vec` before encoding so callers can never persist a
    /// non-unit vector that would distort cosine ranking; the stored blob
    /// is f32 little-endian with `dims = vec.len()`. A foreign-key
    /// violation (unknown `capture_id`) surfaces as a SQLite error — the
    /// row is never written for a capture that does not exist.
    ///
    /// An empty, all-zero, or non-finite `vec` is rejected with
    /// [`StoreError::InvalidInput`] and nothing is written (any
    /// previous row for the capture is preserved). Persisting it
    /// instead would mark the capture indexed under its content hash
    /// while never matching a query — wedged out of the staleness
    /// queue with honest-looking stats. Callers driving the queue
    /// must skip a rejected capture and continue with the rest of the
    /// batch (see `EmbeddingIndexer`), or the same oldest capture
    /// blocks every later one.
    pub fn upsert_capture_embedding(
        &mut self,
        capture_id: &EntityId,
        model_id: &str,
        content_hash: &str,
        vec: &[f32],
    ) -> Result<(), StoreError> {
        validate_embedding_vector(vec)
            .map_err(|reason| StoreError::InvalidInput(format!("embedding vector: {reason}")))?;
        let mut normalized = vec.to_vec();
        if !l2_normalize(&mut normalized) {
            return Err(StoreError::InvalidInput(
                "embedding vector is empty, zero, or non-finite".to_string(),
            ));
        }
        self.conn.execute(
            "INSERT INTO capture_embeddings (capture_id, model_id, content_hash, dims, vec)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(capture_id) DO UPDATE SET
                model_id = excluded.model_id,
                content_hash = excluded.content_hash,
                dims = excluded.dims,
                vec = excluded.vec,
                updated_at = datetime('now')",
            params![
                capture_id.to_string(),
                model_id,
                content_hash,
                normalized.len() as i64,
                encode_f32_le(&normalized),
            ],
        )?;
        Ok(())
    }

    /// Index freshness stats for `model_id` (see [`EmbeddingIndexStats`]).
    /// One pass over the active captures plus the model's embedding rows.
    pub fn embedding_index_stats(&self, model_id: &str) -> Result<EmbeddingIndexStats, StoreError> {
        let stored = self.stored_embedding_hashes(model_id)?;
        let mut indexed_count = 0;
        let mut total_active_count = 0;
        self.for_each_embedding_source(|id, text| {
            if text.trim().is_empty() {
                return true;
            }
            total_active_count += 1;
            if stored
                .get(id.as_str())
                .is_some_and(|hash| *hash == embedding_content_hash(text))
            {
                indexed_count += 1;
            }
            true
        })?;
        Ok(EmbeddingIndexStats {
            indexed_count,
            total_active_count,
        })
    }

    /// Semantic-leg candidates: active, non-trashed captures with a
    /// `model_id` embedding whose cosine against `query_vec` is at least
    /// [`MIN_COSINE`], best cosine first (ties by id ascending), at most
    /// `limit`. Exact brute-force dot product over stored L2-normalized
    /// vectors (ADR-0109 §2: < 3 ms for 5k × 256 dims on arm64, zero C
    /// extensions). `query_vec` is L2-normalized first (the same helper
    /// as the upsert path), so scores are true cosines at any query
    /// magnitude; an empty, all-zero, or non-finite `query_vec` yields
    /// no candidates. Stored rows that score non-finite or beyond
    /// [`MAX_COSINE_TOLERANCE`] (corrupt / pre-hygiene non-unit rows)
    /// are skipped, never ranked.
    pub fn embedding_candidates(
        &self,
        query_vec: &[f32],
        model_id: &str,
        limit: usize,
    ) -> Result<Vec<(EntityId, f32)>, StoreError> {
        let Some(query_vec) = normalized_query(query_vec) else {
            return Ok(Vec::new());
        };
        if limit == 0 {
            return Ok(Vec::new());
        }
        let mut stmt = self.conn.prepare(
            "SELECT e.capture_id, e.dims, e.vec
             FROM capture_embeddings e
             JOIN captures c ON c.capture_id = e.capture_id
             WHERE e.model_id = ?1 AND c.deleted = 0 AND c.deleted_at IS NULL",
        )?;
        let rows = stmt.query_map(params![model_id], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, i64>(1)?,
                row.get::<_, Vec<u8>>(2)?,
            ))
        })?;
        let mut scored: Vec<(EntityId, f32)> = Vec::new();
        for row in rows {
            let (capture_id, raw_dims, blob) = row?;
            let Ok(id) = EntityId::parse(capture_id) else {
                continue;
            };
            // Validate stored metadata too: corrupt dims, non-finite data,
            // zero vectors, or length-mismatched blobs never compare.
            let Ok(dims) = usize::try_from(raw_dims) else {
                continue;
            };
            if dims == 0 || dims > MAX_EMBEDDING_DIMS || blob.len() != dims.saturating_mul(4) {
                continue;
            }
            let Some(cosine) = dot_f32_le(&query_vec, &blob) else {
                continue;
            };
            if !(-MAX_COSINE_TOLERANCE..=MAX_COSINE_TOLERANCE).contains(&cosine) {
                continue;
            }
            let cosine = cosine.clamp(-1.0, 1.0);
            if cosine >= MIN_COSINE {
                scored.push((id, cosine));
            }
        }
        scored.sort_by(|a, b| {
            b.1.partial_cmp(&a.1)
                .unwrap_or(Ordering::Equal)
                .then_with(|| a.0.cmp(&b.0))
        });
        scored.truncate(limit);
        Ok(scored)
    }

    /// Hybrid search (ADR-0109 §3): FTS5 BM25 top [`K_CANDIDATES`] fused
    /// with the exact-cosine semantic leg (top [`K_CANDIDATES`] above
    /// [`MIN_COSINE`]) by RRF (`k = [`RRF_K`]) — `search_captures_hybrid`
    /// on `CoreHandle`. An empty `query_vec` (no embedding model installed
    /// or no query vector yet) delegates directly to expanded FTS5, so
    /// hybrid search degrades cleanly to lexical search; an all-zero or
    /// non-finite `query_vec` (a failed embed) degrades the same way
    /// instead of fusing a meaningless semantic leg.
    pub fn search_hybrid(
        &self,
        query: &str,
        query_vec: &[f32],
        model_id: &str,
        limit: usize,
    ) -> Result<Vec<Capture>, StoreError> {
        let Some(query_vec) = normalized_query(query_vec) else {
            return self.search(query, limit);
        };
        let fts_ids: Vec<EntityId> = self
            .search(query, K_CANDIDATES)?
            .iter()
            .map(|capture| capture.id.clone())
            .collect();
        let vec_scored = self.embedding_candidates(&query_vec, model_id, K_CANDIDATES)?;
        let fused = rrf_fuse(&fts_ids, &vec_scored, RRF_K, MIN_COSINE, limit);
        let mut results = Vec::with_capacity(fused.len());
        for id in fused {
            // Re-read through the store filters so a capture trashed or
            // tombstoned between legs can never leak into results.
            let Some(capture) = self.capture(&id)? else {
                continue;
            };
            if capture.trashed_at.is_none() {
                results.push(capture);
            }
        }
        Ok(results)
    }

    /// Ask Vault hybrid retrieval (T28): the strict hybrid search
    /// first (exactly [`Self::search_hybrid`] — semantic leg included,
    /// so a paraphrased question still grounds semantically); only
    /// when that underfills `limit` does the relaxed lexical leg
    /// (stopword-stripped OR terms, BM25-ranked — see
    /// `Database::search_captures_for_ask`) fill the remaining slots
    /// deduplicated by capture id. The Search tab keeps the strict
    /// [`Self::search_hybrid`]; relaxation is Ask-only. An empty,
    /// all-zero, or non-finite `query_vec` delegates to the FTS-only
    /// Ask pairing.
    pub fn search_hybrid_for_ask(
        &self,
        query: &str,
        query_vec: &[f32],
        model_id: &str,
        limit: usize,
    ) -> Result<Vec<Capture>, StoreError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        if normalized_query(query_vec).is_none() {
            return self.search_captures_for_ask(query, limit);
        }
        let mut results = self.search_hybrid(query, query_vec, model_id, limit)?;
        if results.len() < limit {
            for capture in self.relaxed_ask_captures(query, limit)? {
                if results.len() >= limit {
                    break;
                }
                if !results.iter().any(|hit| hit.id == capture.id) {
                    results.push(capture);
                }
            }
        }
        Ok(results)
    }

    /// `capture_id -> content_hash` for every embedding row of `model_id`.
    fn stored_embedding_hashes(
        &self,
        model_id: &str,
    ) -> Result<HashMap<String, String>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT capture_id, content_hash FROM capture_embeddings WHERE model_id = ?1",
        )?;
        let rows = stmt.query_map(params![model_id], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        Ok(rows.collect::<rusqlite::Result<HashMap<String, String>>>()?)
    }

    /// Slim scan of the canonical embedding text of every active,
    /// non-trashed capture, oldest first: one `LEFT JOIN capture_tags`
    /// query selecting only the fields the text derivation reads.
    /// The previous scan hydrated every capture (tags + links +
    /// collection_ids, three queries each) before the queue's
    /// `limit` break could help, so each indexer batch of 8 paid
    /// ~3 queries per vault capture. `visit` returns `false` to stop
    /// early. Tag order matches `Database::tags` (`capture_tags`
    /// rowid), so the derived text — and its content hash — is
    /// byte-identical to `embedding_source_text` on the full capture.
    fn for_each_embedding_source(
        &self,
        mut visit: impl FnMut(&EntityId, &str) -> bool,
    ) -> Result<(), StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT c.capture_id, c.title, c.summary, c.body, c.transcript,
                    c.image_caption, ct.tag
             FROM captures c
             LEFT JOIN capture_tags ct ON ct.capture_id = c.capture_id
             WHERE c.deleted = 0 AND c.deleted_at IS NULL
             ORDER BY c.rowid ASC, ct.rowid ASC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, Option<String>>(4)?,
                row.get::<_, Option<String>>(5)?,
                row.get::<_, Option<String>>(6)?,
            ))
        })?;
        // Group consecutive rows per capture (one row per tag).
        let mut current: Option<EmbeddingSourceRow> = None;
        for row in rows {
            let (id, title, summary, body, transcript, image_caption, tag) = row?;
            let same = current.as_ref().is_some_and(|cur| cur.id.as_str() == id);
            if !same {
                if let Some(cur) = current.take()
                    && !visit(&cur.id, &cur.text())
                {
                    return Ok(());
                }
                let Ok(parsed) = EntityId::parse(id) else {
                    continue;
                };
                current = Some(EmbeddingSourceRow {
                    id: parsed,
                    title,
                    summary,
                    body,
                    transcript,
                    image_caption,
                    tags: Vec::new(),
                });
            }
            if let (Some(cur), Some(tag)) = (&mut current, tag) {
                cur.tags.push(tag);
            }
        }
        if let Some(cur) = current.take() {
            visit(&cur.id, &cur.text());
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::SyncStamp;
    use crate::search_hybrid::{embedding_content_hash, embedding_source_text};

    fn db() -> Database {
        Database::open_in_memory().unwrap()
    }

    fn note(title: &str, body: &str) -> Capture {
        Capture::note(title, body, SyncStamp::legacy())
    }

    fn hash_of(capture: &Capture) -> String {
        embedding_content_hash(&embedding_source_text(capture))
    }

    #[test]
    fn staleness_queue_lists_missing_model_and_hash_mismatches() {
        let mut db = db();
        let capture = note("Idea", "body text");
        db.upsert_capture(&capture).unwrap();
        // Blank captures are never queued (nothing worth embedding).
        db.upsert_capture(&note("   ", "  ")).unwrap();
        // Trashed captures are never queued.
        let mut trashed = note("Trash", "gone");
        trashed.trashed_at = Some("2026-12-22T10:00:00".to_string());
        db.upsert_capture(&trashed).unwrap();

        let needed = db.list_captures_needing_embedding("model-a", 10).unwrap();
        assert_eq!(needed.len(), 1);
        assert_eq!(needed[0].id, capture.id);

        // A fresh row for model-a satisfies the queue...
        db.upsert_capture_embedding(&capture.id, "model-a", &hash_of(&capture), &[0.6, 0.8])
            .unwrap();
        assert!(
            db.list_captures_needing_embedding("model-a", 10)
                .unwrap()
                .is_empty()
        );
        // ...a different model does not (model-specific vectors).
        assert_eq!(
            db.list_captures_needing_embedding("model-b", 10)
                .unwrap()
                .len(),
            1
        );
        // An edit invalidates the stored hash → stale again.
        let mut edited = capture.clone();
        edited.body = "edited body".to_string();
        db.upsert_capture(&edited).unwrap();
        assert_eq!(
            db.list_captures_needing_embedding("model-a", 10)
                .unwrap()
                .len(),
            1
        );
    }

    #[test]
    fn slim_scan_matches_full_capture_hash_and_hydrates_returned_batch() {
        let mut db = db();
        // Tags-only capture: blank title/body, text comes from tags.
        let mut tagged = note("", "");
        tagged.tags = vec!["zebra".to_string(), "apple".to_string()];
        tagged.links = vec![crate::domain::CaptureLink {
            url: "https://example.com".to_string(),
            title: "Example".to_string(),
            domain: "example.com".to_string(),
        }];
        db.upsert_capture(&tagged).unwrap();
        let plain = note("Second", "body");
        db.upsert_capture(&plain).unwrap();

        // Oldest first, limit honoured, returned captures fully hydrated.
        let needed = db.list_captures_needing_embedding("model-a", 1).unwrap();
        assert_eq!(needed.len(), 1);
        assert_eq!(needed[0].id, tagged.id);
        assert_eq!(needed[0].tags, tagged.tags);
        assert_eq!(needed[0].links, tagged.links);

        // A hash computed from the full capture satisfies the slim
        // scan: tag order and text derivation are byte-identical.
        db.upsert_capture_embedding(&tagged.id, "model-a", &hash_of(&tagged), &[1.0, 0.0])
            .unwrap();
        let needed = db.list_captures_needing_embedding("model-a", 10).unwrap();
        assert_eq!(needed.len(), 1);
        assert_eq!(needed[0].id, plain.id);
        let stats = db.embedding_index_stats("model-a").unwrap();
        assert_eq!(stats.total_active_count, 2);
        assert_eq!(stats.indexed_count, 1);
    }

    #[test]
    fn upsert_normalizes_defensively_and_replaces_rows() {
        let mut db = db();
        let a = note("A", "alpha");
        let b = note("B", "beta");
        db.upsert_capture(&a).unwrap();
        db.upsert_capture(&b).unwrap();
        // Store raw [3, 4] for `a` (defensive L2 normalization → [0.6, 0.8])
        // and already-normalized [1, 0] for `b` with its real hash.
        db.upsert_capture_embedding(&a.id, "m", "h-a", &[3.0, 4.0])
            .unwrap();
        db.upsert_capture_embedding(&b.id, "m", &hash_of(&b), &[1.0, 0.0])
            .unwrap();
        // Query [1, 0]: without defensive normalization `a` would score
        // 3.0 and rank first; once normalized to [0.6, 0.8], `a` scores
        // 0.6 (below MIN_COSINE = 0.79) while `b` scores 1.0 and wins.
        let candidates = db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap();
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].0, b.id);
        assert!((candidates[0].1 - 1.0).abs() < 1e-6);
        // Replace (ON CONFLICT) keeps one row per capture.
        db.upsert_capture_embedding(&a.id, "m2", "h-a2", &[0.0, 1.0])
            .unwrap();
        let stats = db.embedding_index_stats("m").unwrap();
        assert_eq!(stats.total_active_count, 2);
        assert_eq!(stats.indexed_count, 1); // only `b` (hashes here are placeholders)
    }

    #[test]
    fn index_stats_count_embeddable_and_fresh_captures() {
        let mut db = db();
        let a = note("A", "aaa body");
        db.upsert_capture(&a).unwrap();
        db.upsert_capture(&note(" ", " ")).unwrap(); // blank → not embeddable
        let mut trashed = note("T", "trash body");
        trashed.trashed_at = Some("2026-12-22T10:00:00".to_string());
        db.upsert_capture(&trashed).unwrap();

        let stats = db.embedding_index_stats("m").unwrap();
        assert_eq!(
            stats,
            EmbeddingIndexStats {
                indexed_count: 0,
                total_active_count: 1
            }
        );

        db.upsert_capture_embedding(&a.id, "m", &hash_of(&a), &[1.0])
            .unwrap();
        let stats = db.embedding_index_stats("m").unwrap();
        assert_eq!(stats.indexed_count, 1);
        // A stale hash never counts as indexed.
        db.upsert_capture_embedding(&a.id, "m", "wrong-hash", &[1.0])
            .unwrap();
        assert_eq!(db.embedding_index_stats("m").unwrap().indexed_count, 0);
    }

    #[test]
    fn hybrid_search_fuses_legs_and_applies_noise_floor() {
        let mut db = db();
        let lexical = note("Meeting notes", "discuss roadmap");
        let semantic = note("Note", "root canal filling");
        let unrelated = note("Other", "groceries");
        for capture in [&lexical, &semantic, &unrelated] {
            db.upsert_capture(capture).unwrap();
        }
        // Query direction is [1, 0, 0]: `semantic` aligns exactly (cosine
        // 1.0), `lexical` clears MIN_COSINE (0.85), `unrelated` is
        // orthogonal (0.0 — below the floor, so it never enters the
        // semantic leg).
        db.upsert_capture_embedding(&semantic.id, "m", &hash_of(&semantic), &[1.0, 0.0, 0.0])
            .unwrap();
        db.upsert_capture_embedding(&lexical.id, "m", &hash_of(&lexical), &[0.85, 0.5268, 0.0])
            .unwrap();
        db.upsert_capture_embedding(&unrelated.id, "m", &hash_of(&unrelated), &[0.0, 0.0, 1.0])
            .unwrap();

        // Query "roadmap" + vec [1, 0, 0]: FTS leg = [lexical]; semantic leg
        // = semantic (rank 0), lexical (rank 1). RRF: lexical appears in BOTH
        // legs (1/61 + 1/62) → first; semantic is single-leg (1/61) → second;
        // `unrelated` is excluded by the noise floor.
        let results = db
            .search_hybrid("roadmap", &[1.0, 0.0, 0.0], "m", 10)
            .unwrap();
        assert_eq!(results.len(), 2);
        assert_eq!(results[0].id, lexical.id);
        assert_eq!(results[1].id, semantic.id);

        // Noise floor: vec [0, 0, 1] gives `semantic`/`lexical` cosine 0.0 <
        // 0.35, so they drop out; with no FTS match the only result is the
        // one capture above the floor.
        let results = db
            .search_hybrid("zzznomatch", &[0.0, 0.0, 1.0], "m", 10)
            .unwrap();
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].id, unrelated.id);
    }

    #[test]
    fn hybrid_search_empty_query_vec_delegates_to_fts() {
        let mut db = db();
        let a = note("Alpha", "alpha body");
        let b = note("Beta", "beta body");
        db.upsert_capture(&a).unwrap();
        db.upsert_capture(&b).unwrap();
        db.upsert_capture_embedding(&b.id, "m", "h", &[1.0, 0.0])
            .unwrap();
        // No query vector → expanded FTS5 only; embeddings are never read.
        let results = db.search_hybrid("alpha", &[], "m", 10).unwrap();
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].id, a.id);
    }

    #[test]
    fn edit_invalidates_stale_embedding_immediately() {
        // T27: the upsert transaction deletes a hash-mismatched row, so
        // the stale vector is absent from candidates at once — it does
        // not linger until the lazy re-embed queue runs.
        let mut db = db();
        let capture = note("Dentist visit", "Chose Tuesday morning");
        db.upsert_capture(&capture).unwrap();
        db.upsert_capture_embedding(&capture.id, "m", &hash_of(&capture), &[1.0, 0.0])
            .unwrap();
        assert_eq!(
            db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap().len(),
            1
        );

        // An unchanged re-upsert keeps the fresh row (hash still matches).
        db.upsert_capture(&capture).unwrap();
        assert_eq!(
            db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap().len(),
            1
        );

        // A text edit deletes it in the same write...
        let mut edited = capture.clone();
        edited.body = "Moved to Friday afternoon".to_string();
        db.upsert_capture(&edited).unwrap();
        assert!(
            db.embedding_candidates(&[1.0, 0.0], "m", 10)
                .unwrap()
                .is_empty(),
            "stale vector must not serve candidates after an edit"
        );
        // ...and the capture re-enters the staleness queue for re-embedding.
        let needed = db.list_captures_needing_embedding("m", 10).unwrap();
        assert_eq!(needed.len(), 1);
        assert_eq!(needed[0].id, capture.id);
    }

    #[test]
    fn blanking_a_capture_deletes_its_embedding_and_excludes_it_everywhere() {
        // T27 blank leg: blank canonical text is never embeddable, so
        // the row is deleted outright and the capture leaves both the
        // candidate scan and the staleness queue.
        let mut db = db();
        let capture = note("Idea", "body text");
        db.upsert_capture(&capture).unwrap();
        db.upsert_capture_embedding(&capture.id, "m", &hash_of(&capture), &[1.0, 0.0])
            .unwrap();
        assert_eq!(
            db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap().len(),
            1
        );

        let mut blanked = capture.clone();
        blanked.title = "   ".to_string();
        blanked.body = "  ".to_string();
        db.upsert_capture(&blanked).unwrap();

        assert!(
            db.embedding_candidates(&[1.0, 0.0], "m", 10)
                .unwrap()
                .is_empty()
        );
        assert!(
            db.list_captures_needing_embedding("m", 10)
                .unwrap()
                .is_empty(),
            "blank captures are never queued"
        );
        let rows: i64 = db
            .conn
            .query_row("SELECT COUNT(*) FROM capture_embeddings", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(rows, 0, "the embedding row itself is deleted");
        assert_eq!(db.embedding_index_stats("m").unwrap().total_active_count, 0);
    }

    #[test]
    fn embedding_upsert_and_query_reject_invalid_vectors() {
        let mut db = db();
        let capture = note("Idea", "body");
        db.upsert_capture(&capture).unwrap();
        let hash = hash_of(&capture);
        for bad in [
            vec![],
            vec![0.0, 0.0],
            vec![f32::NAN, 1.0],
            vec![f32::INFINITY, 1.0],
            vec![1.0; MAX_EMBEDDING_DIMS + 1],
        ] {
            let error = db
                .upsert_capture_embedding(&capture.id, "m", &hash, &bad)
                .unwrap_err();
            assert!(
                matches!(error, StoreError::InvalidInput(_)),
                "expected InvalidInput, got {error:?}"
            );
        }
        let rows: i64 = db
            .conn
            .query_row("SELECT COUNT(*) FROM capture_embeddings", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(rows, 0, "invalid upserts must not persist rows");

        // Invalid query vectors degrade to no candidates (FTS fallback
        // in hybrid search), never an error.
        for bad in [
            vec![0.0, 0.0],
            vec![f32::NAN, 1.0],
            vec![1.0; MAX_EMBEDDING_DIMS + 1],
        ] {
            assert!(db.embedding_candidates(&bad, "m", 10).unwrap().is_empty());
        }
        assert!(db.embedding_candidates(&[], "m", 10).unwrap().is_empty());
    }

    #[test]
    fn embedding_candidates_skip_corrupt_stored_vectors() {
        let mut db = db();
        let good = note("Good", "body");
        let bad_dims = note("Bad dims", "body");
        let bad_len = note("Bad len", "body");
        let bad_nan = note("Bad nan", "body");
        let zero = note("Zero", "body");
        for capture in [&good, &bad_dims, &bad_len, &bad_nan, &zero] {
            db.upsert_capture(capture).unwrap();
        }
        db.upsert_capture_embedding(&good.id, "m", "h", &[1.0, 0.0])
            .unwrap();
        let insert_raw = |id: &EntityId, dims: i64, blob: Vec<u8>| {
            db.conn
                .execute(
                    "INSERT INTO capture_embeddings (capture_id, model_id, content_hash, dims, vec)
                     VALUES (?1, ?2, ?3, ?4, ?5)",
                    params![id.to_string(), "m", "h", dims, blob],
                )
                .unwrap();
        };
        insert_raw(&bad_dims.id, 1, encode_f32_le(&[1.0, 0.0]));
        insert_raw(&bad_len.id, 2, encode_f32_le(&[1.0]));
        insert_raw(&bad_nan.id, 2, encode_f32_le(&[f32::NAN, 1.0]));
        insert_raw(&zero.id, 2, encode_f32_le(&[0.0, 0.0]));

        let candidates = db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap();
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].0, good.id);
    }

    #[test]
    fn hybrid_ask_search_fills_from_relaxed_leg_when_strict_underfills() {
        // T28 hybrid pairing: strict hybrid (FTS AND + semantic) first;
        // the relaxed OR leg fills only the remaining slots.
        let mut db = db();
        let dentist = note("Dentist visit", "Chose Tuesday morning");
        db.upsert_capture(&dentist).unwrap();
        db.upsert_capture(&note("Groceries", "milk and eggs"))
            .unwrap();

        let question = "What did I decide about the dentist appointment?";
        // No query vector → FTS-only Ask pairing still relaxes.
        let hits = db.search_hybrid_for_ask(question, &[], "m", 5).unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].id, dentist.id);
        // With a query vector that matches nothing semantically, the
        // strict hybrid leg underfills and the relaxed leg fills.
        let hits = db
            .search_hybrid_for_ask(question, &[0.0, 1.0], "m", 5)
            .unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].id, dentist.id);
        // Strict hybrid search itself is unchanged (Search tab).
        assert!(db.search_hybrid(question, &[], "m", 5).unwrap().is_empty());
    }

    #[test]
    fn upsert_rejects_invalid_vectors_without_wedging_the_queue() {
        let mut db = db();
        let capture = note("Idea", "body text");
        db.upsert_capture(&capture).unwrap();
        for bad in [
            vec![],
            vec![0.0, 0.0],
            vec![f32::NAN, 1.0],
            vec![1.0, f32::INFINITY],
            vec![f32::NEG_INFINITY, 0.0],
        ] {
            let err = db
                .upsert_capture_embedding(&capture.id, "m", &hash_of(&capture), &bad)
                .expect_err("invalid vector must be rejected");
            assert!(
                matches!(err, StoreError::InvalidInput(_)),
                "unexpected error for {bad:?}: {err}"
            );
        }
        // Nothing was persisted: stats stay honest and the capture
        // stays in the staleness queue for a later retry instead of
        // counting as indexed under its hash.
        assert_eq!(db.embedding_index_stats("m").unwrap().indexed_count, 0);
        let needed = db.list_captures_needing_embedding("m", 10).unwrap();
        assert_eq!(needed.len(), 1);
        assert_eq!(needed[0].id, capture.id);
        assert!(
            db.embedding_candidates(&[1.0, 0.0], "m", 10)
                .unwrap()
                .is_empty()
        );

        // A rejected replacement preserves the previous good row.
        db.upsert_capture_embedding(&capture.id, "m", &hash_of(&capture), &[1.0, 0.0])
            .unwrap();
        assert!(
            db.upsert_capture_embedding(&capture.id, "m", &hash_of(&capture), &[f32::NAN, 0.0])
                .is_err()
        );
        let candidates = db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap();
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].0, capture.id);
    }

    #[test]
    fn extreme_magnitude_vectors_store_and_query_as_true_cosines() {
        let mut db = db();
        let huge = note("Huge", "huge body");
        let tiny = note("Tiny", "tiny body");
        db.upsert_capture(&huge).unwrap();
        db.upsert_capture(&tiny).unwrap();
        // Both are the [0.6, 0.8] direction at magnitudes whose f32
        // squares overflow/underflow: stored unit-length, not raw.
        db.upsert_capture_embedding(&huge.id, "m", &hash_of(&huge), &[3e20, 4e20])
            .unwrap();
        db.upsert_capture_embedding(&tiny.id, "m", &hash_of(&tiny), &[3e-30, 4e-30])
            .unwrap();
        // Query magnitude is normalized away in both directions: a
        // scaled-down query still clears the floor on direction, a
        // scaled-up one reports cosine 1.0, not 10.0.
        for query in [
            [0.6, 0.8],
            [0.06, 0.08],
            [6.0, 8.0],
            [3e20, 4e20],
            [3e-30, 4e-30],
        ] {
            let candidates = db.embedding_candidates(&query, "m", 10).unwrap();
            assert_eq!(candidates.len(), 2, "query {query:?}");
            for (_, cosine) in &candidates {
                assert!(
                    (cosine - 1.0).abs() < 1e-6,
                    "query {query:?} cosine {cosine}"
                );
            }
        }
        // An orthogonal scaled-up query gains nothing from magnitude:
        // [8, -6] is orthogonal to [0.6, 0.8] at any scale.
        assert!(
            db.embedding_candidates(&[8.0, -6.0], "m", 10)
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn invalid_query_vectors_degrade_to_lexical_search() {
        let mut db = db();
        let capture = note("Dentist visit", "root canal filling");
        db.upsert_capture(&capture).unwrap();
        db.upsert_capture_embedding(&capture.id, "m", &hash_of(&capture), &[1.0, 0.0])
            .unwrap();
        for bad in [
            vec![0.0, 0.0],
            vec![f32::NAN, 0.0],
            vec![f32::INFINITY, 0.0],
        ] {
            // No semantic candidates from a directionless query...
            assert!(
                db.embedding_candidates(&bad, "m", 10).unwrap().is_empty(),
                "query {bad:?}"
            );
            // ...and hybrid search degrades to FTS5 like an empty
            // query vector, instead of fusing a meaningless leg or
            // returning nothing for a plain text match.
            let hits = db.search_hybrid("canal", &bad, "m", 10).unwrap();
            assert_eq!(hits.len(), 1, "query {bad:?}");
            assert_eq!(hits[0].id, capture.id);
            // Ask keeps its relaxed fill on the same degradation.
            let hits = db
                .search_hybrid_for_ask("What about the dentist?", &bad, "m", 5)
                .unwrap();
            assert_eq!(hits.len(), 1, "query {bad:?}");
            assert_eq!(hits[0].id, capture.id);
        }
    }

    #[test]
    fn corrupt_stored_rows_never_rank_as_candidates() {
        let mut db = db();
        let good = note("Good", "good body");
        db.upsert_capture(&good).unwrap();
        db.upsert_capture_embedding(&good.id, "m", &hash_of(&good), &[1.0, 0.0])
            .unwrap();
        // Rows written before upsert validation (or by corruption),
        // inserted directly: inf/NaN components and a non-unit huge
        // vector that would clear the floor on magnitude alone.
        for (title, raw) in [
            ("Inf", vec![f32::INFINITY, 0.0]),
            ("Nan", vec![f32::NAN, 0.0]),
            ("Huge", vec![1e20, 0.0]),
            ("Scaled", vec![2.0, 0.0]),
        ] {
            let capture = note(title, "corrupt body");
            db.upsert_capture(&capture).unwrap();
            db.conn
                .execute(
                    "INSERT INTO capture_embeddings (capture_id, model_id, content_hash, dims, vec)
                     VALUES (?1, 'm', 'h', 2, ?2)",
                    params![capture.id.to_string(), encode_f32_le(&raw)],
                )
                .unwrap();
        }
        let candidates = db.embedding_candidates(&[1.0, 0.0], "m", 10).unwrap();
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].0, good.id);
        assert!((candidates[0].1 - 1.0).abs() < 1e-6);
    }
}
