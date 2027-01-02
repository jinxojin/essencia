//! Pure speaker diarization alignment, voiceprint math, and attributed
//! transcript formatting (ADR-0112 / Desktop ADR-0011).
//!
//! Intentionally unconditional (not behind `feature = "store"` or `"ffi"`) so
//! both Mobile (`rusqlite` + UniFFI) and Desktop (`sqlx`,
//! `default-features = false`) compile the exact same logic with zero new
//! dependencies.

use std::collections::HashMap;

/// Dimension of WeSpeaker ResNet34-LM voiceprint embeddings.
pub const EMBEDDING_DIM: usize = 256;
/// Byte length of an encoded little-endian `f32` embedding (`256 * 4`).
pub const EMBEDDING_BYTES: usize = EMBEDDING_DIM * 4;
/// Minimum cosine similarity for greedy 1-to-1 voice profile matching.
pub const DEFAULT_VOICE_MATCH_THRESHOLD: f32 = 0.55;
/// Clusters with less speech than this are never matched to saved profiles.
pub const MIN_PROFILE_SPEECH_MS: u64 = 1_500;
/// Maximum gap (ms) for nearest-turn fallback when a transcript segment has
/// zero overlap with every diarization turn.
pub const NEAREST_TURN_FALLBACK_MS: u64 = 1_500;
/// Maximum gap (ms) across which adjacent segments from the same speaker are
/// merged into one attributed turn.
pub const MERGE_MAX_GAP_MS: u64 = 15_000;
/// Minimum per-turn overlap (ms) for a diarization turn to take part in the
/// multi-turn proportional split of one coarse Whisper segment (ADR-0112
/// Slice 3). Segments touching fewer than two such turns keep the single-turn
/// + [`NEAREST_TURN_FALLBACK_MS`] path.
pub const MULTI_TURN_MIN_OVERLAP_MS: u64 = 250;
/// Default cosine similarity for counting an enrollment candidate as an
/// inlier of the medoid in [`select_enrollment_centroid`].
pub const DEFAULT_ENROLLMENT_INLIER_THRESHOLD: f32 = 0.55;
/// Upper bound (ms) on the minimum speech duration for a cluster to stay
/// major during micro-cluster consolidation on long recordings.
pub const MICRO_CLUSTER_MIN_SPEECH_MS: u64 = 8_000;
/// Fraction of total speech time below which a cluster is treated as a micro
/// splinter candidate (clamped to `[MIN_PROFILE_SPEECH_MS, MICRO_CLUSTER_MIN_SPEECH_MS]`).
pub const MICRO_CLUSTER_MIN_SHARE: f32 = 0.015;
/// Minimum cosine similarity required to absorb an embedded micro-cluster
/// into a major speaker centroid.
pub const MICRO_CLUSTER_ABSORB_MIN_COSINE: f32 = 0.30;
/// Recordings with total speech shorter than this (60 s) skip micro-cluster
/// consolidation so brief second speakers on short Tapes are never collapsed.
pub const MICRO_CLUSTER_LONG_AUDIO_MIN_MS: u64 = 60_000;

/// Sentinel cluster id assigned to segments that match no diarization turn.
pub const UNASSIGNED_CLUSTER_ID: u32 = u32::MAX;
/// Maximum number of attributed segments allowed on one Tape capture.
pub const MAX_TAPE_SEGMENTS: usize = 10_000;
/// Maximum length (in Unicode scalar values) of a trimmed speaker label or display name.
pub const MAX_SPEAKER_LABEL_CHARS: usize = 128;

/// Errors returned by voiceprint encoding/decoding validation.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum DiarizationError {
    /// Vector length did not match [`EMBEDDING_DIM`].
    #[error("invalid embedding length: expected {expected}, got {actual}")]
    InvalidEmbeddingLength { expected: usize, actual: usize },
    /// Byte buffer length did not match [`EMBEDDING_BYTES`].
    #[error("invalid embedding byte length: expected {expected}, got {actual}")]
    InvalidByteLength { expected: usize, actual: usize },
    /// Embedding contained `NaN` or infinite float values.
    #[error("embedding contains non-finite float value")]
    NonFiniteValue,
}

/// One timestamped transcript segment emitted by Whisper.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct TimedTranscriptSegment {
    pub start_ms: u64,
    pub end_ms: u64,
    pub text: String,
}

/// One diarization turn span belonging to an anonymous cluster.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SpeakerTurn {
    pub start_ms: u64,
    pub end_ms: u64,
    pub cluster_id: u32,
}

/// Aggregated embedding for one diarized cluster in a single Tape.
#[derive(Debug, Clone, PartialEq)]
pub struct ClusterEmbedding {
    pub cluster_id: u32,
    pub embedding: Vec<f32>,
    pub speech_ms: u64,
}

/// Reference snapshot of a saved local speaker voiceprint for matching.
#[derive(Debug, Clone, PartialEq)]
pub struct SpeakerProfileRef {
    pub id: String,
    pub display_name: String,
    pub is_self: bool,
    pub embedding: Vec<f32>,
    pub sample_count: u32,
}

/// Result of matching a diarization cluster to a saved speaker profile.
#[derive(Debug, Clone, PartialEq)]
pub struct MatchedSpeaker {
    pub profile_id: Option<String>,
    pub label: String,
    pub similarity: Option<f32>,
}

/// One speaker-attributed, merged transcript segment stored in `tape_segments`.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct AttributedSegment {
    pub seq: u32,
    pub start_ms: u64,
    pub end_ms: u64,
    pub cluster_id: u32,
    pub speaker_profile_id: Option<String>,
    pub speaker_label: String,
    pub text: String,
}

/// Validates attributed segments before persistence or sync ingest.
pub fn validate_tape_segments(segments: &[AttributedSegment]) -> Result<(), &'static str> {
    if segments.len() > MAX_TAPE_SEGMENTS {
        return Err("too many tape segments");
    }
    for seg in segments {
        if seg.start_ms > seg.end_ms {
            return Err("tape segment start_ms exceeds end_ms");
        }
        let label_len = seg.speaker_label.trim().chars().count();
        if label_len == 0 || label_len > MAX_SPEAKER_LABEL_CHARS {
            return Err("invalid tape segment speaker label");
        }
        if let Some(ref pid) = seg.speaker_profile_id
            && crate::ids::EntityId::parse(pid).is_err()
        {
            return Err("invalid tape segment speaker profile id");
        }
    }
    Ok(())
}

/// Encodes a 256-dim finite float vector into little-endian bytes (`1024` B).
pub fn encode_embedding(vec: &[f32]) -> Result<Vec<u8>, DiarizationError> {
    if vec.len() != EMBEDDING_DIM {
        return Err(DiarizationError::InvalidEmbeddingLength {
            expected: EMBEDDING_DIM,
            actual: vec.len(),
        });
    }
    let mut out = Vec::with_capacity(EMBEDDING_BYTES);
    for &value in vec {
        if !value.is_finite() {
            return Err(DiarizationError::NonFiniteValue);
        }
        out.extend_from_slice(&value.to_le_bytes());
    }
    Ok(out)
}

/// Decodes little-endian bytes (`1024` B) into a 256-dim finite float vector.
pub fn decode_embedding(bytes: &[u8]) -> Result<Vec<f32>, DiarizationError> {
    if bytes.len() != EMBEDDING_BYTES {
        return Err(DiarizationError::InvalidByteLength {
            expected: EMBEDDING_BYTES,
            actual: bytes.len(),
        });
    }
    let mut out = Vec::with_capacity(EMBEDDING_DIM);
    for chunk in bytes.as_chunks::<4>().0 {
        let value = f32::from_le_bytes(*chunk);
        if !value.is_finite() {
            return Err(DiarizationError::NonFiniteValue);
        }
        out.push(value);
    }
    Ok(out)
}

/// L2-normalizes a non-empty finite vector in `f64` precision.
/// Returns `None` on empty, non-finite, or zero-norm inputs.
pub fn l2_normalize(vec: &[f32]) -> Option<Vec<f32>> {
    if vec.is_empty() || vec.iter().any(|v| !v.is_finite()) {
        return None;
    }
    let sum_sq: f64 = vec.iter().map(|&v| f64::from(v) * f64::from(v)).sum();
    let norm = sum_sq.sqrt();
    if !norm.is_finite() || norm <= 0.0 {
        return None;
    }
    let mut out = Vec::with_capacity(vec.len());
    for &v in vec {
        let scaled = (f64::from(v) / norm) as f32;
        if !scaled.is_finite() {
            return None;
        }
        out.push(scaled);
    }
    Some(out)
}

/// Computes cosine similarity clamped to `[-1.0, 1.0]`.
/// Returns `0.0` on empty, mismatched-length, non-finite, or zero-norm inputs.
pub fn cosine_similarity(a: &[f32], b: &[f32]) -> f32 {
    if a.is_empty() || a.len() != b.len() {
        return 0.0;
    }
    let mut dot = 0.0_f64;
    let mut norm_a_sq = 0.0_f64;
    let mut norm_b_sq = 0.0_f64;
    for (&x, &y) in a.iter().zip(b.iter()) {
        if !x.is_finite() || !y.is_finite() {
            return 0.0;
        }
        let xf = f64::from(x);
        let yf = f64::from(y);
        dot += xf * yf;
        norm_a_sq += xf * xf;
        norm_b_sq += yf * yf;
    }
    let denom = norm_a_sq.sqrt() * norm_b_sq.sqrt();
    if !denom.is_finite() || denom <= 0.0 {
        return 0.0;
    }
    let sim = (dot / denom).clamp(-1.0, 1.0);
    if sim.is_finite() { sim as f32 } else { 0.0 }
}

/// Updates an existing speaker embedding with a new sample via weighted
/// running average `(existing * n + normalized_new) / (n + 1)` followed by L2
/// normalization, where `n = existing_count.max(1)`.
pub fn merge_embedding_running_avg(
    existing: &[f32],
    existing_count: u32,
    new_sample: &[f32],
) -> Option<Vec<f32>> {
    if existing.is_empty()
        || existing.len() != new_sample.len()
        || existing.iter().any(|v| !v.is_finite())
    {
        return None;
    }
    let new_norm = l2_normalize(new_sample)?;
    let n = f64::from(existing_count.max(1));
    let merged: Vec<f32> = existing
        .iter()
        .zip(new_norm.iter())
        .map(|(&e, &s)| ((f64::from(e) * n + f64::from(s)) / (n + 1.0)) as f32)
        .collect();
    l2_normalize(&merged)
}

/// Greedily matches diarized clusters to saved speaker profiles 1-to-1.
///
/// Clusters shorter than [`MIN_PROFILE_SPEECH_MS`] are skipped. Candidates
/// with `similarity >= threshold` are sorted descending by similarity, breaking
/// ties with `is_self` first, then `cluster_id` ascending, then `profile.id`
/// ascending. Each cluster and each profile matches at most once per Tape.
pub fn match_clusters_to_profiles(
    clusters: &[ClusterEmbedding],
    profiles: &[SpeakerProfileRef],
    threshold: f32,
) -> HashMap<u32, MatchedSpeaker> {
    let mut candidates: Vec<(u32, usize, f32)> = Vec::new();
    for cluster in clusters {
        if cluster.speech_ms < MIN_PROFILE_SPEECH_MS {
            continue;
        }
        for (profile_idx, profile) in profiles.iter().enumerate() {
            let sim = cosine_similarity(&cluster.embedding, &profile.embedding);
            if sim >= threshold {
                candidates.push((cluster.cluster_id, profile_idx, sim));
            }
        }
    }
    candidates.sort_by(|a, b| {
        b.2.total_cmp(&a.2)
            .then_with(|| profiles[b.1].is_self.cmp(&profiles[a.1].is_self))
            .then_with(|| a.0.cmp(&b.0))
            .then_with(|| profiles[a.1].id.cmp(&profiles[b.1].id))
    });

    let mut used_clusters = std::collections::HashSet::new();
    let mut used_profiles = std::collections::HashSet::new();
    let mut out = HashMap::new();
    for (cluster_id, profile_idx, sim) in candidates {
        if used_clusters.contains(&cluster_id) || used_profiles.contains(&profile_idx) {
            continue;
        }
        used_clusters.insert(cluster_id);
        used_profiles.insert(profile_idx);
        let profile = &profiles[profile_idx];
        out.insert(
            cluster_id,
            MatchedSpeaker {
                profile_id: Some(profile.id.clone()),
                label: profile.display_name.clone(),
                similarity: Some(sim),
            },
        );
    }
    out
}

fn turn_gap_ms(seg: &TimedTranscriptSegment, turn: &SpeakerTurn) -> u64 {
    if seg.end_ms <= turn.start_ms {
        turn.start_ms - seg.end_ms
    } else {
        seg.start_ms.saturating_sub(turn.end_ms)
    }
}

fn pick_turn_cluster(seg: &TimedTranscriptSegment, turns: &[SpeakerTurn]) -> u32 {
    let mut best_overlap = 0_u64;
    let mut best_cluster: Option<u32> = None;
    for turn in turns {
        let overlap = seg
            .end_ms
            .min(turn.end_ms)
            .saturating_sub(seg.start_ms.max(turn.start_ms));
        if overlap > best_overlap {
            best_overlap = overlap;
            best_cluster = Some(turn.cluster_id);
        }
    }
    if let Some(cluster_id) = best_cluster {
        return cluster_id;
    }

    let mut nearest_gap = u64::MAX;
    let mut nearest_cluster: Option<u32> = None;
    for turn in turns {
        let gap = turn_gap_ms(seg, turn);
        if gap <= NEAREST_TURN_FALLBACK_MS && gap < nearest_gap {
            nearest_gap = gap;
            nearest_cluster = Some(turn.cluster_id);
        }
    }
    nearest_cluster.unwrap_or(UNASSIGNED_CLUSTER_ID)
}

fn collapse_and_resequence(segments: &mut Vec<AttributedSegment>, merge_matching_profile: bool) {
    let mut collapsed: Vec<AttributedSegment> = Vec::with_capacity(segments.len());
    for seg in segments.drain(..) {
        if let Some(prev) = collapsed.last_mut() {
            let same_cluster_and_label =
                prev.cluster_id == seg.cluster_id && prev.speaker_label == seg.speaker_label;
            let same_profile_and_label = merge_matching_profile
                && prev.speaker_profile_id.is_some()
                && prev.speaker_profile_id == seg.speaker_profile_id
                && prev.speaker_label == seg.speaker_label;
            let gap = seg.start_ms.saturating_sub(prev.end_ms);
            if (same_cluster_and_label || same_profile_and_label) && gap <= MERGE_MAX_GAP_MS {
                prev.end_ms = prev.end_ms.max(seg.end_ms);
                if !prev.text.is_empty() && !seg.text.is_empty() {
                    prev.text.push(' ');
                }
                prev.text.push_str(&seg.text);
                continue;
            }
        }
        collapsed.push(seg);
    }
    for (idx, seg) in collapsed.iter_mut().enumerate() {
        seg.seq = u32::try_from(idx).unwrap_or(u32::MAX);
    }
    *segments = collapsed;
}

/// Aligns Whisper transcript segments with diarization turns and resolved
/// voice matches.
///
/// Blank segments are skipped. Real clusters receive 1-based ordinal indices in
/// order of first appearance so that if cluster #1 matches `"You"`, the second
/// unmatched speaker is labeled `"Speaker 2"`. Consecutive turns sharing
/// `(cluster_id, speaker_label)` within [`MERGE_MAX_GAP_MS`] are merged.
///
/// Slice 3 (ADR-0112): a coarse Whisper segment spanning at least two distinct
/// speaking turns (each with >= [`MULTI_TURN_MIN_OVERLAP_MS`] of overlap)
/// splits into one attributed segment per turn, proportional to overlap.
/// Segments touching fewer than two qualifying turns keep the single-turn +
/// [`NEAREST_TURN_FALLBACK_MS`] path unchanged.
pub fn align_transcript_with_turns(
    segments: &[TimedTranscriptSegment],
    turns: &[SpeakerTurn],
    matches: &HashMap<u32, MatchedSpeaker>,
) -> Vec<AttributedSegment> {
    let mut ordinals: HashMap<u32, usize> = HashMap::new();
    let mut next_ordinal = 1_usize;
    let mut out: Vec<AttributedSegment> = Vec::new();

    for seg in segments {
        let trimmed = seg.text.trim();
        if trimmed.is_empty() {
            continue;
        }
        for (cluster_id, piece_start, piece_end, text) in
            split_segment_across_turns(seg, trimmed, turns)
        {
            let (speaker_profile_id, speaker_label) = if cluster_id == UNASSIGNED_CLUSTER_ID {
                (None, "Speaker".to_owned())
            } else {
                let ordinal = *ordinals.entry(cluster_id).or_insert_with(|| {
                    let assigned = next_ordinal;
                    next_ordinal += 1;
                    assigned
                });
                if let Some(matched) = matches.get(&cluster_id) {
                    (matched.profile_id.clone(), matched.label.clone())
                } else {
                    (None, format!("Speaker {ordinal}"))
                }
            };
            out.push(AttributedSegment {
                seq: 0,
                start_ms: piece_start,
                end_ms: piece_end,
                cluster_id,
                speaker_profile_id,
                speaker_label,
                text,
            });
        }
    }

    collapse_and_resequence(&mut out, false);
    out
}

/// Real-cluster turns overlapping `seg` with at least
/// [`MULTI_TURN_MIN_OVERLAP_MS`] of speech, sorted by start time.
fn qualifying_turns<'a>(
    seg: &TimedTranscriptSegment,
    turns: &'a [SpeakerTurn],
) -> Vec<&'a SpeakerTurn> {
    let mut hits: Vec<&SpeakerTurn> = turns
        .iter()
        .filter(|turn| {
            let overlap = seg
                .end_ms
                .min(turn.end_ms)
                .saturating_sub(seg.start_ms.max(turn.start_ms));
            overlap >= MULTI_TURN_MIN_OVERLAP_MS && turn.cluster_id != UNASSIGNED_CLUSTER_ID
        })
        .collect();
    hits.sort_by_key(|turn| (turn.start_ms, turn.end_ms, turn.cluster_id));
    hits
}

/// One `(cluster, start_ms, end_ms, text)` piece per overlapping turn when the
/// multi-turn floor is met; otherwise the original single-turn +
/// nearest-fallback path. Split timestamps are clipped to the parent segment
/// span so replies never repeat the parent start time or leak another
/// speaker's audio into `"Remember this voice"` slices.
fn split_segment_across_turns(
    seg: &TimedTranscriptSegment,
    text: &str,
    turns: &[SpeakerTurn],
) -> Vec<(u32, u64, u64, String)> {
    let single = || {
        vec![(
            pick_turn_cluster(seg, turns),
            seg.start_ms,
            seg.end_ms,
            text.to_owned(),
        )]
    };
    let qualifying = qualifying_turns(seg, turns);
    if qualifying.len() < 2 {
        return single();
    }
    let span = seg.end_ms.saturating_sub(seg.start_ms);
    // Weight per turn = overlap clipped to the segment span.
    let weights: Vec<u64> = qualifying
        .iter()
        .map(|turn| {
            seg.end_ms
                .min(turn.end_ms)
                .saturating_sub(seg.start_ms.max(turn.start_ms))
                .min(span)
        })
        .collect();
    let total: u64 = weights.iter().sum();
    if total == 0 {
        return single();
    }
    // Sentence units first (punctuation stays with the sentence); word units
    // when there are fewer sentences than turns.
    let mut units: Vec<String> = split_sentences(text);
    if units.len() < qualifying.len() {
        units = text.split_whitespace().map(str::to_owned).collect();
    }
    if units.is_empty() {
        return single();
    }
    let counts = proportional_counts(&weights, units.len());
    let mut pieces: Vec<(u32, u64, u64, String)> = Vec::new();
    let mut idx = 0_usize;
    for (i, &count) in counts.iter().enumerate() {
        if count == 0 {
            continue;
        }
        let end = (idx + count).min(units.len());
        let piece = units[idx..end].join(" ");
        idx = end;
        if piece.trim().is_empty() {
            continue;
        }
        let turn = qualifying[i];
        let piece_start = turn.start_ms.max(seg.start_ms);
        let piece_end = turn.end_ms.min(seg.end_ms).max(piece_start);
        pieces.push((turn.cluster_id, piece_start, piece_end, piece));
    }
    if pieces.is_empty() {
        return single();
    }
    pieces
}

/// Words/sentences per turn: at least 1 each when `units >= turns`, then the
/// remainder split proportionally to overlap (largest-remainder method, index
/// tiebreak for determinism). When turns outnumber units, the top-weight
/// turns take one unit each and the rest take none.
fn proportional_counts(weights: &[u64], units: usize) -> Vec<usize> {
    let n = weights.len();
    let total: u64 = weights.iter().sum();
    if total == 0 || units == 0 {
        return vec![0; n];
    }
    if units < n {
        let mut order: Vec<usize> = (0..n).collect();
        order.sort_by(|&a, &b| weights[b].cmp(&weights[a]).then(a.cmp(&b)));
        let mut counts = vec![0_usize; n];
        for &i in order.iter().take(units) {
            counts[i] = 1;
        }
        return counts;
    }
    let mut counts = vec![1_usize; n];
    let remaining = units - n;
    let mut remainders: Vec<(usize, u64)> = Vec::with_capacity(n);
    let mut assigned = 0_usize;
    for (i, w) in weights.iter().enumerate() {
        let prod = remaining as u64 * *w;
        let share = (prod / total) as usize;
        counts[i] += share;
        assigned += share;
        remainders.push((i, prod % total));
    }
    let leftover = remaining - assigned;
    remainders.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
    for (i, _) in remainders.iter().take(leftover) {
        counts[*i] += 1;
    }
    counts
}

/// Splits `text` into sentence units; `.`, `?`, `!` (and consecutive quotes)
/// close a sentence and stay attached to it.
fn split_sentences(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut start = 0_usize;
    let bytes = text.as_bytes();
    let mut i = 0_usize;
    while i < bytes.len() {
        if matches!(bytes[i], b'.' | b'?' | b'!') {
            let mut j = i + 1;
            while j < bytes.len() && matches!(bytes[j], b'.' | b'?' | b'!' | b'"') {
                j += 1;
            }
            let sentence: String = text[start..j].trim().to_owned();
            if !sentence.is_empty() {
                out.push(sentence);
            }
            start = j;
            i = j;
        } else {
            i += 1;
        }
    }
    let rest: String = text[start..].trim().to_owned();
    if !rest.is_empty() {
        out.push(rest);
    }
    out
}

/// One enrollment sample: a 256-dim voiceprint from one voice capture.
#[derive(Debug, Clone, PartialEq)]
pub struct EnrollmentCandidate {
    pub embedding: Vec<f32>,
    pub capture_id: String,
}

/// Outcome of the enrollment consensus (ADR-0112 Slice 3): the
/// L2-normalized centroid plus honest counts so the UI can report
/// "Enrolled from X of Y" truthfully.
#[derive(Debug, Clone, PartialEq)]
pub struct EnrollmentConsensus {
    pub centroid: Vec<f32>,
    pub inlier_count: usize,
    pub skipped_count: usize,
}

/// Medoid consensus over enrollment candidates.
///
/// Zero candidates -> `None`. One valid candidate -> its normalized vector.
/// Two or more -> L2-normalize every candidate, pick the medoid (highest sum
/// of pairwise cosine), keep candidates with cosine >= `threshold` to the
/// medoid as inliers, require at least 2 inliers, and return the
/// L2-normalized mean of the inliers. Unreadable embeddings and outliers are
/// counted as skipped, never silently enrolled.
pub fn select_enrollment_centroid(
    candidates: &[EnrollmentCandidate],
    threshold: Option<f32>,
) -> Option<EnrollmentConsensus> {
    let threshold = threshold.unwrap_or(DEFAULT_ENROLLMENT_INLIER_THRESHOLD);
    let normalized: Vec<Vec<f32>> = candidates
        .iter()
        .filter_map(|c| l2_normalize(&c.embedding))
        .collect();
    if normalized.is_empty() {
        return None;
    }
    let invalid = candidates.len() - normalized.len();
    if normalized.len() == 1 {
        return Some(EnrollmentConsensus {
            centroid: normalized[0].clone(),
            inlier_count: 1,
            skipped_count: invalid,
        });
    }
    // Pairwise cosine scores; medoid = highest total similarity.
    let n = normalized.len();
    let mut scores = vec![0_f32; n];
    let mut matrix = vec![vec![0_f32; n]; n];
    for i in 0..n {
        for j in (i + 1)..n {
            let sim = cosine_similarity(&normalized[i], &normalized[j]);
            matrix[i][j] = sim;
            matrix[j][i] = sim;
            scores[i] += sim;
            scores[j] += sim;
        }
    }
    let medoid = scores
        .iter()
        .enumerate()
        .max_by(|(i, a), (j, b)| a.total_cmp(b).then(j.cmp(i)))
        .map(|(i, _)| i)?;
    let inlier_indices: Vec<usize> = (0..n)
        .filter(|i| *i == medoid || matrix[medoid][*i] >= threshold)
        .collect();
    if inlier_indices.len() < 2 {
        return None;
    }
    let mut mean = vec![0_f32; EMBEDDING_DIM];
    for &i in &inlier_indices {
        for (slot, value) in mean.iter_mut().zip(normalized[i].iter()) {
            *slot += value / inlier_indices.len() as f32;
        }
    }
    let centroid = l2_normalize(&mean)?;
    Some(EnrollmentConsensus {
        centroid,
        inlier_count: inlier_indices.len(),
        skipped_count: candidates.len() - inlier_indices.len(),
    })
}

fn format_turn_timestamp(start_ms: u64) -> String {
    let total_seconds = start_ms / 1_000;
    let hours = total_seconds / 3_600;
    let minutes = (total_seconds / 60) % 60;
    let seconds = total_seconds % 60;
    if start_ms >= 3_600_000 {
        format!("[{hours}:{minutes:02}:{seconds:02}]")
    } else {
        format!("[{minutes:02}:{seconds:02}]")
    }
}

/// Formats attributed segments into a searchable, human-readable transcript:
/// `[MM:SS] Label: text` (or `[H:MM:SS]` past 1 hour), joined by `\n`.
pub fn format_attributed_transcript(segments: &[AttributedSegment]) -> String {
    segments
        .iter()
        .map(|seg| {
            format!(
                "{} {}: {}",
                format_turn_timestamp(seg.start_ms),
                seg.speaker_label,
                seg.text.trim()
            )
        })
        .collect::<Vec<_>>()
        .join("\n")
}

/// Renames every segment belonging to `cluster_id`, collapses newly adjacent
/// identical-speaker turns within [`MERGE_MAX_GAP_MS`], and re-sequences `seq`.
/// A blank `new_label` is a safe no-op.
pub fn rename_speaker_in_segments(
    segments: &mut Vec<AttributedSegment>,
    cluster_id: u32,
    new_label: &str,
    new_profile_id: Option<String>,
) {
    let trimmed = new_label.trim();
    if trimmed.is_empty() {
        return;
    }
    for seg in segments.iter_mut() {
        if seg.cluster_id == cluster_id {
            seg.speaker_label = trimmed.to_owned();
            seg.speaker_profile_id = new_profile_id.clone();
        }
    }
    collapse_and_resequence(segments, true);
}

/// Merges `source_cluster_id` into `target_cluster_id`, copying the target's
/// label and profile id when present, collapsing adjacent identical-speaker
/// turns within [`MERGE_MAX_GAP_MS`], and re-sequencing `seq`.
pub fn merge_speaker_clusters(
    segments: &mut Vec<AttributedSegment>,
    source_cluster_id: u32,
    target_cluster_id: u32,
) {
    if source_cluster_id == target_cluster_id {
        return;
    }
    let target_meta = segments
        .iter()
        .find(|seg| seg.cluster_id == target_cluster_id)
        .map(|seg| (seg.speaker_label.clone(), seg.speaker_profile_id.clone()));
    for seg in segments.iter_mut() {
        if seg.cluster_id == source_cluster_id {
            seg.cluster_id = target_cluster_id;
            if let Some((label, profile_id)) = &target_meta {
                seg.speaker_label = label.clone();
                seg.speaker_profile_id = profile_id.clone();
            }
        }
    }
    collapse_and_resequence(segments, false);
}

fn span_gap_ms(a_start: u64, a_end: u64, b_start: u64, b_end: u64) -> u64 {
    if a_end >= b_start && b_end >= a_start {
        0
    } else if a_end < b_start {
        b_start - a_end
    } else {
        a_start - b_end
    }
}

/// Consolidates tiny splinter clusters produced by over-fragmentation on long
/// recordings (`>=` [`MICRO_CLUSTER_LONG_AUDIO_MIN_MS`] total speech).
///
/// Short clips and single-speaker inputs are returned unchanged so brief
/// second speakers on 10s–59s Tapes are never collapsed.
pub fn consolidate_micro_clusters(
    turns: &[SpeakerTurn],
    clusters: &[ClusterEmbedding],
) -> (Vec<SpeakerTurn>, Vec<ClusterEmbedding>) {
    let mut speech_by_cluster: HashMap<u32, u64> = HashMap::new();
    let mut total_speech_ms: u64 = 0;
    for turn in turns {
        let dur = turn.end_ms.saturating_sub(turn.start_ms);
        *speech_by_cluster.entry(turn.cluster_id).or_default() += dur;
        total_speech_ms = total_speech_ms.saturating_add(dur);
    }

    if total_speech_ms < MICRO_CLUSTER_LONG_AUDIO_MIN_MS || speech_by_cluster.len() <= 1 {
        return (turns.to_vec(), clusters.to_vec());
    }

    let min_ms = ((total_speech_ms as f32 * MICRO_CLUSTER_MIN_SHARE).round() as u64)
        .clamp(MIN_PROFILE_SPEECH_MS, MICRO_CLUSTER_MIN_SPEECH_MS);

    let cluster_map: HashMap<u32, &ClusterEmbedding> = clusters
        .iter()
        .filter(|c| c.embedding.len() == EMBEDDING_DIM && c.embedding.iter().all(|v| v.is_finite()))
        .map(|c| (c.cluster_id, c))
        .collect();

    let mut major_ids: Vec<u32> = speech_by_cluster
        .iter()
        .filter(|&(cid, speech_ms)| *speech_ms >= min_ms && cluster_map.contains_key(cid))
        .map(|(cid, _)| *cid)
        .collect();

    if major_ids.is_empty() {
        let fallback = speech_by_cluster
            .iter()
            .max_by(|(cid_a, speech_a), (cid_b, speech_b)| {
                let valid_a = cluster_map.contains_key(cid_a);
                let valid_b = cluster_map.contains_key(cid_b);
                valid_a
                    .cmp(&valid_b)
                    .then_with(|| speech_a.cmp(speech_b))
                    .then_with(|| cid_b.cmp(cid_a))
            })
            .map(|(cid, _)| *cid);
        if let Some(cid) = fallback {
            major_ids.push(cid);
        }
    }
    major_ids.sort_unstable();

    let major_set: std::collections::HashSet<u32> = major_ids.iter().copied().collect();
    let major_turns: Vec<&SpeakerTurn> = turns
        .iter()
        .filter(|t| major_set.contains(&t.cluster_id))
        .collect();

    // Cluster-level mapping for major and embedded micro clusters.
    let mut cluster_remap: HashMap<u32, u32> = HashMap::new();
    let mut temporal_micro: std::collections::HashSet<u32> = std::collections::HashSet::new();

    for (&cid, &speech_ms) in &speech_by_cluster {
        if major_set.contains(&cid) {
            cluster_remap.insert(cid, cid);
            continue;
        }
        if let Some(micro_emb) = cluster_map.get(&cid) {
            let mut best: Option<(f32, u32)> = None;
            for &major_id in &major_ids {
                if let Some(major_emb) = cluster_map.get(&major_id) {
                    let sim = cosine_similarity(&micro_emb.embedding, &major_emb.embedding);
                    let replace = match best {
                        None => true,
                        Some((best_sim, best_id)) => {
                            sim > best_sim
                                || ((sim - best_sim).abs() <= f32::EPSILON && major_id < best_id)
                        }
                    };
                    if replace {
                        best = Some((sim, major_id));
                    }
                }
            }
            if let Some((best_sim, best_major)) = best
                && best_sim >= MICRO_CLUSTER_ABSORB_MIN_COSINE
            {
                cluster_remap.insert(cid, best_major);
            } else if speech_ms >= MIN_PROFILE_SPEECH_MS {
                cluster_remap.insert(cid, cid);
            } else {
                temporal_micro.insert(cid);
            }
        } else {
            temporal_micro.insert(cid);
        }
    }

    // Track original clusters folded into each pre-renumber target id.
    let mut folded_sources: HashMap<u32, Vec<u32>> = HashMap::new();
    for (&src, &dst) in &cluster_remap {
        folded_sources.entry(dst).or_default().push(src);
    }

    // Remap turns (Case A uses cluster_remap, Case B snaps each turn to nearest major turn).
    let mut remapped_turns: Vec<SpeakerTurn> = Vec::with_capacity(turns.len());
    for turn in turns {
        if let Some(&target) = cluster_remap.get(&turn.cluster_id) {
            remapped_turns.push(SpeakerTurn {
                start_ms: turn.start_ms,
                end_ms: turn.end_ms,
                cluster_id: target,
            });
        } else if temporal_micro.contains(&turn.cluster_id) {
            let mut nearest: Option<(u64, u32)> = None;
            for mt in &major_turns {
                let gap = span_gap_ms(turn.start_ms, turn.end_ms, mt.start_ms, mt.end_ms);
                if gap <= MERGE_MAX_GAP_MS {
                    let replace = match nearest {
                        None => true,
                        Some((best_gap, best_id)) => {
                            gap < best_gap || (gap == best_gap && mt.cluster_id < best_id)
                        }
                    };
                    if replace {
                        nearest = Some((gap, mt.cluster_id));
                    }
                }
            }
            if let Some((_, target)) = nearest {
                remapped_turns.push(SpeakerTurn {
                    start_ms: turn.start_ms,
                    end_ms: turn.end_ms,
                    cluster_id: target,
                });
            }
        }
    }

    remapped_turns.sort_by_key(|t| (t.start_ms, t.end_ms, t.cluster_id));

    // Merge adjacent same-speaker turns within MERGE_MAX_GAP_MS.
    let mut merged_turns: Vec<SpeakerTurn> = Vec::with_capacity(remapped_turns.len());
    for turn in remapped_turns {
        if let Some(last) = merged_turns.last_mut()
            && last.cluster_id == turn.cluster_id
            && turn.start_ms <= last.end_ms.saturating_add(MERGE_MAX_GAP_MS)
        {
            last.end_ms = last.end_ms.max(turn.end_ms);
        } else {
            merged_turns.push(turn);
        }
    }

    // Renumber surviving cluster IDs contiguously 0..N in order of first appearance.
    let mut old_to_new: HashMap<u32, u32> = HashMap::new();
    let mut new_to_old: Vec<u32> = Vec::new();
    for turn in &mut merged_turns {
        let next_id = *old_to_new.entry(turn.cluster_id).or_insert_with(|| {
            let id = new_to_old.len() as u32;
            new_to_old.push(turn.cluster_id);
            id
        });
        turn.cluster_id = next_id;
    }

    // Recompute total speech_ms per surviving new cluster id.
    let mut new_speech_ms: HashMap<u32, u64> = HashMap::new();
    for turn in &merged_turns {
        *new_speech_ms.entry(turn.cluster_id).or_default() +=
            turn.end_ms.saturating_sub(turn.start_ms);
    }

    // Rebuild ClusterEmbedding centroids weighted by speech_ms and L2-normalized.
    let mut out_clusters: Vec<ClusterEmbedding> = Vec::new();
    for (new_id_usize, &old_id) in new_to_old.iter().enumerate() {
        let new_id = new_id_usize as u32;
        let sources = folded_sources
            .get(&old_id)
            .map(Vec::as_slice)
            .unwrap_or(&[]);
        let mut weighted = vec![0.0_f64; EMBEDDING_DIM];
        let mut total_weight: f64 = 0.0;
        for &src_id in sources {
            if let Some(emb) = cluster_map.get(&src_id) {
                let w = speech_by_cluster.get(&src_id).copied().unwrap_or(0).max(1) as f64;
                for (dst, &val) in weighted.iter_mut().zip(emb.embedding.iter()) {
                    *dst += f64::from(val) * w;
                }
                total_weight += w;
            }
        }
        if total_weight > 0.0 {
            let raw: Vec<f32> = weighted
                .into_iter()
                .map(|v| (v / total_weight) as f32)
                .collect();
            if let Some(embedding) = l2_normalize(&raw) {
                out_clusters.push(ClusterEmbedding {
                    cluster_id: new_id,
                    embedding,
                    speech_ms: new_speech_ms.get(&new_id).copied().unwrap_or(0),
                });
            }
        }
    }

    (merged_turns, out_clusters)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn basis(index: usize) -> Vec<f32> {
        let mut v = vec![0.0_f32; EMBEDDING_DIM];
        v[index] = 1.0;
        v
    }

    #[test]
    fn encode_decode_round_trips_and_rejects_bad_inputs() {
        let mut vec = vec![0.0_f32; EMBEDDING_DIM];
        for (i, item) in vec.iter_mut().enumerate() {
            *item = (i as f32) * 0.01 - 1.0;
        }
        let bytes = encode_embedding(&vec).expect("encode");
        assert_eq!(bytes.len(), EMBEDDING_BYTES);
        let decoded = decode_embedding(&bytes).expect("decode");
        assert_eq!(decoded, vec);

        assert!(matches!(
            encode_embedding(&[1.0; 10]),
            Err(DiarizationError::InvalidEmbeddingLength {
                expected: EMBEDDING_DIM,
                actual: 10
            })
        ));
        assert!(matches!(
            decode_embedding(&[0_u8; 12]),
            Err(DiarizationError::InvalidByteLength {
                expected: EMBEDDING_BYTES,
                actual: 12
            })
        ));

        let mut nan_vec = vec.clone();
        nan_vec[7] = f32::NAN;
        assert_eq!(
            encode_embedding(&nan_vec),
            Err(DiarizationError::NonFiniteValue)
        );
        let mut inf_vec = vec;
        inf_vec[3] = f32::INFINITY;
        assert_eq!(
            encode_embedding(&inf_vec),
            Err(DiarizationError::NonFiniteValue)
        );

        let mut nan_bytes = vec![0_u8; EMBEDDING_BYTES];
        nan_bytes[0..4].copy_from_slice(&f32::NAN.to_le_bytes());
        assert_eq!(
            decode_embedding(&nan_bytes),
            Err(DiarizationError::NonFiniteValue)
        );
    }

    #[test]
    fn l2_normalize_and_cosine_similarity_cover_core_identities() {
        let n = l2_normalize(&[3.0, 4.0]).expect("normalize");
        assert!((n[0] - 0.6).abs() < 1e-6);
        assert!((n[1] - 0.8).abs() < 1e-6);
        assert!(l2_normalize(&[]).is_none());
        assert!(l2_normalize(&[0.0, 0.0]).is_none());
        assert!(l2_normalize(&[1.0, f32::NAN]).is_none());

        let a = basis(0);
        let b = basis(1);
        let neg_a: Vec<f32> = a.iter().map(|v| -v).collect();
        assert!((cosine_similarity(&a, &a) - 1.0).abs() < 1e-6);
        assert!(cosine_similarity(&a, &b).abs() < 1e-6);
        assert!((cosine_similarity(&a, &neg_a) + 1.0).abs() < 1e-6);
        assert_eq!(cosine_similarity(&a, &[1.0, 0.0]), 0.0);
        assert_eq!(cosine_similarity(&[0.0, 0.0], &[1.0, 0.0]), 0.0);
    }

    #[test]
    fn running_average_weights_existing_count_and_renormalizes() {
        let existing = basis(0);
        let new_sample = vec![0.0_f32, 10.0]; // wrong len check below
        assert!(merge_embedding_running_avg(&existing, 1, &new_sample).is_none());

        let mut orthogonal_scaled = vec![0.0_f32; EMBEDDING_DIM];
        orthogonal_scaled[1] = 10.0;
        let merged = merge_embedding_running_avg(&existing, 3, &orthogonal_scaled).expect("merge");
        // Weighted ratio before normalize is 3:1 along dims 0 and 1.
        let expected_norm = (3.0_f32 * 3.0 + 1.0).sqrt();
        assert!((merged[0] - 3.0 / expected_norm).abs() < 1e-5);
        assert!((merged[1] - 1.0 / expected_norm).abs() < 1e-5);
        let unit_len: f32 = merged.iter().map(|v| v * v).sum::<f32>().sqrt();
        assert!((unit_len - 1.0).abs() < 1e-5);
    }

    #[test]
    fn greedy_matching_is_one_to_one_and_skips_short_clusters() {
        let you_vec = basis(0);
        let mut near_you = basis(0);
        near_you[1] = 0.25;
        let near_you = l2_normalize(&near_you).expect("norm");

        let clusters = vec![
            ClusterEmbedding {
                cluster_id: 1,
                embedding: you_vec.clone(),
                speech_ms: 4_000,
            },
            ClusterEmbedding {
                cluster_id: 2,
                embedding: near_you,
                speech_ms: 3_000,
            },
            ClusterEmbedding {
                cluster_id: 3,
                embedding: basis(2),
                speech_ms: MIN_PROFILE_SPEECH_MS - 1,
            },
        ];
        let profiles = vec![
            SpeakerProfileRef {
                id: "p-you".to_owned(),
                display_name: "You".to_owned(),
                is_self: true,
                embedding: you_vec,
                sample_count: 2,
            },
            SpeakerProfileRef {
                id: "p-short".to_owned(),
                display_name: "Alice".to_owned(),
                is_self: false,
                embedding: basis(2),
                sample_count: 1,
            },
        ];

        let matches =
            match_clusters_to_profiles(&clusters, &profiles, DEFAULT_VOICE_MATCH_THRESHOLD);
        assert_eq!(
            matches.len(),
            1,
            "two similar clusters cannot both map to You"
        );
        assert_eq!(matches[&1].profile_id.as_deref(), Some("p-you"));
        assert_eq!(matches[&1].label, "You");
        assert!(!matches.contains_key(&2));
        assert!(!matches.contains_key(&3), "short cluster ignored");

        // Tie-break prefers is_self when similarities match exactly.
        let tied_profiles = vec![
            SpeakerProfileRef {
                id: "a-other".to_owned(),
                display_name: "Other".to_owned(),
                is_self: false,
                embedding: basis(5),
                sample_count: 1,
            },
            SpeakerProfileRef {
                id: "z-self".to_owned(),
                display_name: "Self".to_owned(),
                is_self: true,
                embedding: basis(5),
                sample_count: 1,
            },
        ];
        let tie_matches = match_clusters_to_profiles(
            &[ClusterEmbedding {
                cluster_id: 9,
                embedding: basis(5),
                speech_ms: 2_000,
            }],
            &tied_profiles,
            DEFAULT_VOICE_MATCH_THRESHOLD,
        );
        assert_eq!(tie_matches[&9].label, "Self");
    }

    #[test]
    fn alignment_handles_overlap_nearest_fallback_ordinals_and_merge_gap() {
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 5_000,
                cluster_id: 10,
            },
            SpeakerTurn {
                start_ms: 6_000,
                end_ms: 9_000,
                cluster_id: 20,
            },
            SpeakerTurn {
                start_ms: 26_000,
                end_ms: 30_000,
                cluster_id: 20,
            },
        ];
        let segments = vec![
            TimedTranscriptSegment {
                start_ms: 100,
                end_ms: 2_000,
                text: "First part.".to_owned(),
            },
            TimedTranscriptSegment {
                start_ms: 2_500,
                end_ms: 4_000,
                text: "Second part.".to_owned(),
            },
            TimedTranscriptSegment {
                start_ms: 4_100,
                end_ms: 4_500,
                text: "   ".to_owned(),
            },
            // Zero overlap, 1000ms before turn 20 -> nearest fallback.
            TimedTranscriptSegment {
                start_ms: 4_900,
                end_ms: 5_000,
                text: "Overlap winner.".to_owned(),
            },
            TimedTranscriptSegment {
                start_ms: 5_500,
                end_ms: 5_800,
                text: "Nearest fallback.".to_owned(),
            },
            // More than 15s after previous cluster 20 segment -> splits.
            TimedTranscriptSegment {
                start_ms: 26_500,
                end_ms: 28_000,
                text: "After pause.".to_owned(),
            },
            // Far from every turn -> unassigned "Speaker".
            TimedTranscriptSegment {
                start_ms: 60_000,
                end_ms: 62_000,
                text: "No turn nearby.".to_owned(),
            },
        ];
        let mut matches = HashMap::new();
        matches.insert(
            10,
            MatchedSpeaker {
                profile_id: Some("p-self".to_owned()),
                label: "You".to_owned(),
                similarity: Some(0.91),
            },
        );

        let aligned = align_transcript_with_turns(&segments, &turns, &matches);
        assert_eq!(aligned.len(), 4);
        assert_eq!(aligned[0].seq, 0);
        assert_eq!(aligned[0].speaker_label, "You");
        assert_eq!(aligned[0].text, "First part. Second part. Overlap winner.");
        assert_eq!(aligned[1].seq, 1);
        assert_eq!(aligned[1].cluster_id, 20);
        assert_eq!(
            aligned[1].speaker_label, "Speaker 2",
            "cluster #1 matched You so second cluster is Speaker 2"
        );
        assert_eq!(aligned[1].text, "Nearest fallback.");
        assert_eq!(aligned[2].seq, 2);
        assert_eq!(aligned[2].speaker_label, "Speaker 2");
        assert_eq!(aligned[2].text, "After pause.");
        assert_eq!(aligned[3].seq, 3);
        assert_eq!(aligned[3].cluster_id, UNASSIGNED_CLUSTER_ID);
        assert_eq!(aligned[3].speaker_label, "Speaker");
        assert_eq!(aligned[3].text, "No turn nearby.");
    }

    #[test]
    fn align_splits_multi_turn_segment_proportionally() {
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 3_000,
                cluster_id: 1,
            },
            SpeakerTurn {
                start_ms: 3_000,
                end_ms: 6_000,
                cluster_id: 2,
            },
        ];
        // Word-level split: 7 words over two equal turns -> 4 + 3.
        let segments = vec![TimedTranscriptSegment {
            start_ms: 0,
            end_ms: 6_000,
            text: "Hello there how are you today friend.".to_owned(),
        }];
        let aligned = align_transcript_with_turns(&segments, &turns, &HashMap::new());
        assert_eq!(aligned.len(), 2);
        assert_eq!(aligned[0].cluster_id, 1);
        assert_eq!(aligned[0].start_ms, 0);
        assert_eq!(aligned[0].end_ms, 3_000);
        assert_eq!(aligned[0].text, "Hello there how are");
        assert_eq!(aligned[1].cluster_id, 2);
        assert_eq!(aligned[1].start_ms, 3_000);
        assert_eq!(aligned[1].end_ms, 6_000);
        assert_eq!(aligned[1].text, "you today friend.");
        assert_eq!(aligned[0].seq, 0);
        assert_eq!(aligned[1].seq, 1);

        // Sentence-level split when sentences outnumber turns; punctuation
        // stays attached to its sentence.
        let segments = vec![TimedTranscriptSegment {
            start_ms: 0,
            end_ms: 6_000,
            text: "One. Two. Three. Four.".to_owned(),
        }];
        let aligned = align_transcript_with_turns(&segments, &turns, &HashMap::new());
        assert_eq!(aligned.len(), 2);
        assert_eq!(aligned[0].start_ms, 0);
        assert_eq!(aligned[0].end_ms, 3_000);
        assert_eq!(aligned[0].text, "One. Two.");
        assert_eq!(aligned[1].start_ms, 3_000);
        assert_eq!(aligned[1].end_ms, 6_000);
        assert_eq!(aligned[1].text, "Three. Four.");
    }

    #[test]
    fn align_clips_split_turn_timestamps_to_segment_span() {
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 4_000,
                cluster_id: 1,
            },
            SpeakerTurn {
                start_ms: 4_000,
                end_ms: 8_000,
                cluster_id: 2,
            },
        ];
        let segments = vec![TimedTranscriptSegment {
            start_ms: 1_000,
            end_ms: 7_000,
            text: "First speaker line. Second speaker line.".to_owned(),
        }];
        let aligned = align_transcript_with_turns(&segments, &turns, &HashMap::new());
        assert_eq!(aligned.len(), 2);
        assert_eq!(aligned[0].cluster_id, 1);
        assert_eq!(aligned[0].start_ms, 1_000);
        assert_eq!(aligned[0].end_ms, 4_000);
        assert_eq!(aligned[1].cluster_id, 2);
        assert_eq!(aligned[1].start_ms, 4_000);
        assert_eq!(aligned[1].end_ms, 7_000);
    }

    #[test]
    fn align_split_requires_two_qualifying_turns() {
        // Only one turn clears the 250ms overlap floor -> single-turn path.
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 5_000,
                cluster_id: 1,
            },
            SpeakerTurn {
                start_ms: 5_200,
                end_ms: 9_000,
                cluster_id: 2,
            },
        ];
        let segments = vec![TimedTranscriptSegment {
            start_ms: 4_900,
            end_ms: 5_100,
            text: "Bridge word.".to_owned(),
        }];
        let aligned = align_transcript_with_turns(&segments, &turns, &HashMap::new());
        assert_eq!(aligned.len(), 1);
        assert_eq!(aligned[0].cluster_id, 1);
        assert_eq!(aligned[0].text, "Bridge word.");
    }

    #[test]
    fn enrollment_centroid_covers_zero_one_many_and_outliers() {
        // Zero candidates -> None.
        assert_eq!(select_enrollment_centroid(&[], None), None);

        // One candidate -> its normalized vector, one inlier.
        let one_valid = vec![EnrollmentCandidate {
            embedding: basis(0),
            capture_id: "c1".to_owned(),
        }];
        let single = select_enrollment_centroid(&one_valid, None).expect("single candidate");
        assert_eq!(single.inlier_count, 1);
        assert_eq!(single.skipped_count, 0);
        assert!((single.centroid[0] - 1.0).abs() < 1e-6);

        // Four identical inliers + one orthogonal outlier -> centroid is the
        // inlier mean; the outlier is skipped, never enrolled.
        let base = basis(1);
        let mut candidates: Vec<EnrollmentCandidate> = Vec::new();
        for i in 0..4 {
            candidates.push(EnrollmentCandidate {
                embedding: base.clone(),
                capture_id: format!("in-{i}"),
            });
        }
        candidates.push(EnrollmentCandidate {
            embedding: basis(2),
            capture_id: "outlier".to_owned(),
        });
        let consensus = select_enrollment_centroid(&candidates, None).expect("consensus");
        assert_eq!(consensus.inlier_count, 4);
        assert_eq!(consensus.skipped_count, 1);
        for (slot, value) in consensus.centroid.iter().enumerate() {
            let expected = if slot == 1 { 1.0 } else { 0.0 };
            assert!((value - expected).abs() < 1e-6, "slot {slot}");
        }

        // Two disagreeing voices -> only one inlier -> None (honest refusal).
        let disagreeing = vec![
            EnrollmentCandidate {
                embedding: basis(0),
                capture_id: "a".to_owned(),
            },
            EnrollmentCandidate {
                embedding: basis(1),
                capture_id: "b".to_owned(),
            },
        ];
        assert_eq!(select_enrollment_centroid(&disagreeing, None), None);

        // Invalid embeddings are skipped, not enrolled.
        let mixed = vec![
            EnrollmentCandidate {
                embedding: vec![0.0; 3],
                capture_id: "bad".to_owned(),
            },
            EnrollmentCandidate {
                embedding: basis(3),
                capture_id: "good".to_owned(),
            },
        ];
        let consensus = select_enrollment_centroid(&mixed, None).expect("one valid");
        assert_eq!(consensus.inlier_count, 1);
        assert_eq!(consensus.skipped_count, 1);
    }

    #[test]
    fn format_rename_and_merge_update_transcript_and_resequence() {
        let mut segments = vec![
            AttributedSegment {
                seq: 0,
                start_ms: 12_000,
                end_ms: 15_000,
                cluster_id: 1,
                speaker_profile_id: None,
                speaker_label: "Speaker 1".to_owned(),
                text: "Hello".to_owned(),
            },
            AttributedSegment {
                seq: 1,
                start_ms: 16_000,
                end_ms: 18_000,
                cluster_id: 2,
                speaker_profile_id: None,
                speaker_label: "Speaker 2".to_owned(),
                text: "world".to_owned(),
            },
            AttributedSegment {
                seq: 2,
                start_ms: 3_661_000,
                end_ms: 3_665_000,
                cluster_id: 1,
                speaker_profile_id: None,
                speaker_label: "Speaker 1".to_owned(),
                text: "late point".to_owned(),
            },
        ];

        assert_eq!(
            format_attributed_transcript(&segments),
            "[00:12] Speaker 1: Hello\n[00:16] Speaker 2: world\n[1:01:01] Speaker 1: late point"
        );

        // Blank rename is a no-op.
        rename_speaker_in_segments(&mut segments, 1, "   ", None);
        assert_eq!(segments[0].speaker_label, "Speaker 1");

        // Rename cluster 1 -> Alice, then merge cluster 2 into cluster 1.
        rename_speaker_in_segments(&mut segments, 1, " Alice ", Some("p-alice".to_owned()));
        assert_eq!(segments[0].speaker_label, "Alice");
        assert_eq!(segments[0].speaker_profile_id.as_deref(), Some("p-alice"));
        assert_eq!(segments[2].speaker_label, "Alice");

        merge_speaker_clusters(&mut segments, 2, 1);
        assert_eq!(segments.len(), 2);
        assert_eq!(segments[0].seq, 0);
        assert_eq!(segments[0].cluster_id, 1);
        assert_eq!(segments[0].speaker_label, "Alice");
        assert_eq!(segments[0].text, "Hello world");
        assert_eq!(segments[1].seq, 1);
        assert_eq!(segments[1].start_ms, 3_661_000);
        assert_eq!(segments[1].text, "late point");
    }

    fn blend_basis(a: usize, wa: f32, b: usize, wb: f32) -> Vec<f32> {
        let mut v = vec![0.0_f32; EMBEDDING_DIM];
        v[a] = wa;
        v[b] = wb;
        l2_normalize(&v).expect("non-zero blend")
    }

    #[test]
    fn consolidate_single_speaker_20min_collapses_splinters() {
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 600_000,
                cluster_id: 0,
            },
            SpeakerTurn {
                start_ms: 600_500,
                end_ms: 603_500,
                cluster_id: 1,
            },
            SpeakerTurn {
                start_ms: 604_000,
                end_ms: 605_000,
                cluster_id: 2,
            },
            SpeakerTurn {
                start_ms: 605_500,
                end_ms: 1_200_000,
                cluster_id: 0,
            },
        ];
        let clusters = vec![
            ClusterEmbedding {
                cluster_id: 0,
                embedding: basis(0),
                speech_ms: 1_194_500,
            },
            ClusterEmbedding {
                cluster_id: 1,
                embedding: blend_basis(0, 0.7, 1, 0.3),
                speech_ms: 3_000,
            },
        ];
        let (out_turns, out_clusters) = consolidate_micro_clusters(&turns, &clusters);
        let distinct: std::collections::BTreeSet<u32> =
            out_turns.iter().map(|t| t.cluster_id).collect();
        assert_eq!(distinct.len(), 1);
        assert_eq!(out_clusters.len(), 1);
        assert_eq!(out_clusters[0].cluster_id, 0);
        assert_eq!(out_turns.len(), 1);
    }

    #[test]
    fn consolidate_two_speaker_20min_absorbs_ten_splinters() {
        let mut turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 500_000,
                cluster_id: 0,
            },
            SpeakerTurn {
                start_ms: 501_000,
                end_ms: 1_000_000,
                cluster_id: 1,
            },
        ];
        let mut clusters = vec![
            ClusterEmbedding {
                cluster_id: 0,
                embedding: basis(0),
                speech_ms: 500_000,
            },
            ClusterEmbedding {
                cluster_id: 1,
                embedding: basis(1),
                speech_ms: 500_000,
            },
        ];
        for i in 0..10_u32 {
            let cid = 2 + i;
            let start = 100_000 + u64::from(i) * 80_000;
            turns.push(SpeakerTurn {
                start_ms: start,
                end_ms: start + 2_500,
                cluster_id: cid,
            });
            let emb = if i % 2 == 0 {
                blend_basis(0, 0.8, 2, 0.2)
            } else {
                blend_basis(1, 0.8, 3, 0.2)
            };
            clusters.push(ClusterEmbedding {
                cluster_id: cid,
                embedding: emb,
                speech_ms: 2_500,
            });
        }
        let (out_turns, out_clusters) = consolidate_micro_clusters(&turns, &clusters);
        let distinct: std::collections::BTreeSet<u32> =
            out_turns.iter().map(|t| t.cluster_id).collect();
        assert_eq!(distinct.len(), 2);
        assert_eq!(out_clusters.len(), 2);
    }

    #[test]
    fn consolidate_short_clip_preserves_brief_second_speaker() {
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 17_000,
                cluster_id: 0,
            },
            SpeakerTurn {
                start_ms: 17_000,
                end_ms: 20_000,
                cluster_id: 1,
            },
        ];
        let clusters = vec![
            ClusterEmbedding {
                cluster_id: 0,
                embedding: basis(0),
                speech_ms: 17_000,
            },
            ClusterEmbedding {
                cluster_id: 1,
                embedding: blend_basis(0, 0.8, 1, 0.2),
                speech_ms: 3_000,
            },
        ];
        let (out_turns, out_clusters) = consolidate_micro_clusters(&turns, &clusters);
        assert_eq!(out_turns, turns);
        assert_eq!(out_clusters, clusters);
    }

    #[test]
    fn consolidate_preserves_distinct_orthogonal_third_speaker() {
        let turns = vec![
            SpeakerTurn {
                start_ms: 0,
                end_ms: 400_000,
                cluster_id: 0,
            },
            SpeakerTurn {
                start_ms: 401_000,
                end_ms: 800_000,
                cluster_id: 1,
            },
            SpeakerTurn {
                start_ms: 801_000,
                end_ms: 804_000,
                cluster_id: 2,
            },
        ];
        let clusters = vec![
            ClusterEmbedding {
                cluster_id: 0,
                embedding: basis(0),
                speech_ms: 400_000,
            },
            ClusterEmbedding {
                cluster_id: 1,
                embedding: basis(1),
                speech_ms: 399_000,
            },
            ClusterEmbedding {
                cluster_id: 2,
                embedding: basis(2),
                speech_ms: 3_000,
            },
        ];
        let (out_turns, out_clusters) = consolidate_micro_clusters(&turns, &clusters);
        let distinct: std::collections::BTreeSet<u32> =
            out_turns.iter().map(|t| t.cluster_id).collect();
        assert_eq!(distinct.len(), 3);
        assert_eq!(out_clusters.len(), 3);
    }
}
