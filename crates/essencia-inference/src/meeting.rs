//! Meeting Mode Phase 1 (ADR-0111): pure Map-Reduce over a long
//! transcript, timestamp formatting, and the deterministic fallback.
//!
//! A meeting recording is far longer than one prompt's context window, so
//! the transcript is split into chunks, each chunk is condensed by the Map
//! stage ([`MEETING_MAP_PROMPT`]), and the notes are merged by the Reduce
//! stage ([`MEETING_REDUCE_PROMPT`]). Everything here is pure: no backend
//! calls, no disk. The orchestration lives in
//! [`crate::pipeline::process_capture_with_hooks`].
//!
//! Hard invariants (ADR-0111 §3):
//! - the user's `[MM:SS]` body markers are never overwritten by the
//!   transcript — the transcript travels in its own field,
//! - the `meeting` tag always survives tag normalization,
//! - a failed or cancelled run keeps the *full* transcript plus markers
//!   rather than dropping either.

use serde::Deserialize;

use crate::extraction::{ExtractedTaskCandidate, InferenceError};
use crate::postprocess::normalize_extraction_tags;

/// Above this transcript length a capture is processed with Map-Reduce
/// instead of one Stage 2 pass: a single prompt cannot hold a meeting.
pub const MEETING_SINGLE_PASS_CHARS: usize = 2400;
/// Characters of overlap carried between transcript chunks so a sentence
/// cut at a chunk edge is still summarized with its context.
pub const MEETING_CHUNK_OVERLAP_CHARS: usize = 300;
/// Audio longer than this is transcribed chunk-by-chunk through the
/// whisper facade instead of one whole-file decode.
pub const MEETING_LONG_AUDIO_THRESHOLD_MS: u64 = 45_000;
/// Tag that marks a Meeting Mode capture. Always present after Reduce —
/// the only tag normalization exception in the crate.
pub const MEETING_TAG: &str = "meeting";
/// Re-stamp a transcript block at least this often, even when no silence
/// was skipped, so a reader can always locate a moment in the recording.
pub const MEETING_TIMESTAMP_INTERVAL_MS: u64 = 60_000;
/// Longest owner/action overlap considered when stitching two chunks.
const STITCH_MAX_WORDS: usize = 6;
/// Shortest owner/action overlap accepted when stitching two chunks — a
/// single shared word is usually coincidence, not a repeated phrase.
const STITCH_MIN_WORDS: usize = 2;

/// One decoded transcript window with its absolute position in the
/// recording timeline.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TranscriptBlock {
    /// Position of the block's first sample, in milliseconds.
    pub start_ms: u64,
    /// Decoded text (already trimmed; empty blocks are never passed in).
    pub text: String,
    /// True when silent chunks were skipped immediately before this one:
    /// the timeline jumped, so the block is re-stamped even inside
    /// [`MEETING_TIMESTAMP_INTERVAL_MS`].
    pub after_silence: bool,
}

/// `[MM:SS]` for a meeting under an hour, `[H:MM:SS]` past it — the same
/// shape as the recorder's duration label, so body markers and transcript
/// stamps read identically.
pub fn format_timestamp_ms(duration_ms: u64) -> String {
    let total_seconds = duration_ms / 1000;
    let hours = total_seconds / 3600;
    let minutes = (total_seconds / 60) % 60;
    let seconds = total_seconds % 60;
    if hours > 0 {
        format!("[{hours}:{minutes:02}:{seconds:02}]")
    } else {
        format!("[{minutes:02}:{seconds:02}]")
    }
}

/// Case- and punctuation-insensitive word key: lowercased letters and
/// digits only, so "Decisions." and "decisions" stitch as the same word.
fn word_key(word: &str) -> String {
    word.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(|c| c.to_lowercase())
        .collect()
}

/// Strips the seam words whisper repeats between two adjacent texts: the
/// 2 s audio overlap makes the tail of `previous` reappear at the front of
/// `next`. Compares the last [`STITCH_MAX_WORDS`] words of `previous`
/// against the first [`STITCH_MAX_WORDS`] words of `next` (case- and
/// punctuation-insensitive) and drops the longest run of at least
/// [`STITCH_MIN_WORDS`] matching words from the front of `next`. Returns
/// the remaining tail of `next` (empty when `next` is all seam repeat).
pub fn strip_overlap_prefix(previous: &str, next: &str) -> String {
    let next = next.trim();
    if previous.trim().is_empty() || next.is_empty() {
        return next.to_owned();
    }
    let prev_words: Vec<&str> = previous.split_whitespace().collect();
    let next_words: Vec<&str> = next.split_whitespace().collect();
    let limit = STITCH_MAX_WORDS.min(prev_words.len()).min(next_words.len());
    let mut matched = 0usize;
    for count in (STITCH_MIN_WORDS..=limit).rev() {
        let head: Vec<String> = prev_words[prev_words.len() - count..]
            .iter()
            .map(|word| word_key(word))
            .collect();
        let tail: Vec<String> = next_words[..count]
            .iter()
            .map(|word| word_key(word))
            .collect();
        if head == tail {
            matched = count;
            break;
        }
    }
    next_words[matched..].join(" ")
}

/// Joins two chunks whose 2 s audio overlap made whisper repeat a phrase
/// at the seam, via [`strip_overlap_prefix`].
pub fn stitch_chunk_overlap(previous: &str, next: &str) -> String {
    let stripped = strip_overlap_prefix(previous, next);
    let previous = previous.trim();
    if previous.is_empty() {
        return stripped;
    }
    if stripped.is_empty() {
        return previous.to_owned();
    }
    let mut joined = String::from(previous);
    joined.push(' ');
    joined.push_str(&stripped);
    joined.trim().to_owned()
}

/// Renders decoded windows as one timestamped transcript. A block is
/// stamped when it is first, when [`MEETING_TIMESTAMP_INTERVAL_MS`] have
/// passed since the last stamp, or when skipped silence moved the
/// timeline. Unstamped blocks continue on their own line. Adjacent windows
/// share 2 s of audio, so [`strip_overlap_prefix`] removes the repeated
/// seam words between consecutive blocks a silence skip did not separate;
/// a block that is pure seam repeat is skipped entirely.
pub fn format_chunked_transcript(blocks: &[TranscriptBlock]) -> String {
    let mut out = String::new();
    let mut last_stamped_ms: Option<u64> = None;
    let mut previous_raw = String::new();
    for block in blocks {
        let raw = block.text.trim();
        if raw.is_empty() {
            continue;
        }
        // A silence skip breaks contiguity, so its block keeps every word.
        let text = if previous_raw.is_empty() || block.after_silence {
            raw.to_owned()
        } else {
            strip_overlap_prefix(&previous_raw, raw)
        };
        previous_raw = raw.to_owned();
        if text.is_empty() {
            continue;
        }
        let stamp = out.is_empty()
            || block.after_silence
            || last_stamped_ms.is_none_or(|last| {
                block.start_ms.saturating_sub(last) >= MEETING_TIMESTAMP_INTERVAL_MS
            });
        if !out.is_empty() {
            out.push('\n');
        }
        if stamp {
            out.push_str(&format_timestamp_ms(block.start_ms));
            out.push(' ');
            last_stamped_ms = Some(block.start_ms);
        }
        out.push_str(&text);
    }
    out
}

/// Character budget for one Map chunk given the engine's context window.
/// 4500 characters at 4096 tokens, scaling linearly above that and capped
/// at 12000 so a huge context never turns one Map call into a stall.
pub fn map_chunk_char_budget(n_ctx: u32) -> usize {
    const BASE_TOKENS: u32 = 4096;
    const BASE_CHARS: usize = 4500;
    const MAX_CHARS: usize = 12_000;
    if n_ctx <= BASE_TOKENS {
        return BASE_CHARS;
    }
    let scaled = BASE_CHARS.saturating_mul(usize::try_from(n_ctx).unwrap_or(usize::MAX))
        / usize::try_from(BASE_TOKENS).unwrap_or(usize::MAX);
    scaled.min(MAX_CHARS)
}

/// Splits a transcript into chunks of at most `budget` characters, breaking
/// at the finest boundary that fits: paragraph, then line, then sentence,
/// then word, then character. Consecutive chunks carry
/// [`MEETING_CHUNK_OVERLAP_CHARS`] characters of tail so the Map stage sees
/// the sentence it continues.
pub fn split_transcript_chunks(text: &str, budget: usize) -> Vec<String> {
    let text = text.trim();
    if text.is_empty() {
        return Vec::new();
    }
    if budget == 0 {
        return vec![text.to_owned()];
    }
    // The carried tail is capped to the budget so a chunk — carry included
    // — never exceeds it.
    let carry_chars = MEETING_CHUNK_OVERLAP_CHARS.min(budget);
    let mut chunks: Vec<String> = Vec::new();
    let mut current = String::new();
    let mut current_chars = 0usize;
    for line in split_paragraphs(text) {
        for piece in split_pieces(line) {
            // A piece longer than the budget is cut on word, then character,
            // boundaries so no chunk ever exceeds it.
            for part in split_oversized(&piece, budget) {
                let part_chars = part.chars().count();
                // Flush until the part fits, seeding each new chunk with the
                // previous tail so the Map stage keeps the seam in context.
                // A part that still cannot fit after the carry starts a chunk
                // alone — the budget is never exceeded.
                loop {
                    if current_chars == 0 || current_chars + part_chars <= budget {
                        break;
                    }
                    let carry: String = current
                        .chars()
                        .rev()
                        .take(carry_chars)
                        .collect::<String>()
                        .chars()
                        .rev()
                        .collect();
                    chunks.push(std::mem::take(&mut current));
                    current = carry;
                    current_chars = current.chars().count();
                    if current_chars + part_chars > budget {
                        current.clear();
                        current_chars = 0;
                    }
                }
                if current_chars > 0 && !current.ends_with(' ') {
                    current.push(' ');
                    current_chars += 1;
                }
                current.push_str(&part);
                current_chars += part_chars;
            }
        }
    }
    if !current.trim().is_empty() {
        chunks.push(current.trim().to_owned());
    }
    chunks
}

/// Line split: a transcript line is one paragraph unit here (whitespace is
/// normalized away downstream), so blank lines simply drop out.
fn split_paragraphs(text: &str) -> Vec<&str> {
    text.split('\n')
        .map(str::trim)
        .filter(|line| !line.is_empty())
        .collect()
}

/// Splits one line into sentence-sized pieces (`.`, `!`, `?` plus any
/// trailing closing punctuation). A line with no sentence punctuation is
/// returned whole and split further downstream.
fn split_pieces(line: &str) -> Vec<String> {
    let mut pieces: Vec<String> = Vec::new();
    let mut current = String::new();
    let mut chars = line.chars().peekable();
    while let Some(ch) = chars.next() {
        current.push(ch);
        if matches!(ch, '.' | '!' | '?') {
            // Consume a trailing run of closing punctuation.
            while let Some(&next) = chars.peek() {
                if matches!(next, '.' | '!' | '?' | '"' | ')' | '\'') {
                    current.push(next);
                    chars.next();
                } else {
                    break;
                }
            }
            pieces.push(current.trim().to_owned());
            current.clear();
        }
    }
    if !current.trim().is_empty() {
        pieces.push(current.trim().to_owned());
    }
    if pieces.is_empty() {
        pieces.push(line.to_owned());
    }
    pieces
}

/// Cuts one oversized piece down to `budget`: first on word boundaries,
/// then — for a word longer than the budget — on character boundaries.
fn split_oversized(piece: &str, budget: usize) -> Vec<String> {
    if piece.len() <= budget {
        return vec![piece.to_owned()];
    }
    let mut parts: Vec<String> = Vec::new();
    let mut current = String::new();
    for word in piece.split_whitespace() {
        if word.len() > budget {
            if !current.is_empty() {
                parts.push(std::mem::take(&mut current));
            }
            let mut start = 0usize;
            while start < word.len() {
                let mut end = (start + budget).min(word.len());
                while end > start && !word.is_char_boundary(end) {
                    end -= 1;
                }
                parts.push(word[start..end].to_owned());
                start = end;
            }
            continue;
        }
        if !current.is_empty() && current.len() + 1 + word.len() > budget {
            parts.push(std::mem::take(&mut current));
        }
        if !current.is_empty() {
            current.push(' ');
        }
        current.push_str(word);
    }
    if !current.is_empty() {
        parts.push(current);
    }
    if parts.is_empty() {
        parts.push(piece.to_owned());
    }
    parts
}

/// One Map stage result: the condensed notes for a single chunk.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct MeetingMapNotes {
    /// What this chunk covered.
    pub summary: String,
    /// Concrete choices made in this chunk.
    pub decisions: Vec<String>,
    /// Unresolved questions, blockers, and follow-ups.
    pub open_items: Vec<String>,
    /// Explicit personal actions named in this chunk.
    pub tasks: Vec<ExtractedTaskCandidate>,
}

/// Parses one Map reply. A reply with no JSON object is an error so the
/// caller can fall back to a raw excerpt of the chunk instead of silently
/// contributing nothing.
pub fn parse_meeting_map_notes(raw: &str) -> Result<MeetingMapNotes, InferenceError> {
    let candidate = crate::extraction::extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the meeting map output".to_owned())
    })?;
    serde_json::from_str(candidate).map_err(|err| {
        InferenceError::Parse(format!("meeting map JSON did not match the schema: {err}"))
    })
}

/// Reduce stage result: the merged meeting record.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct MeetingReduceNotes {
    /// Short name for the meeting.
    pub title: String,
    /// Whole-meeting overview prose.
    pub overview: String,
    /// Deduplicated concrete choices.
    pub key_decisions: Vec<String>,
    /// Notable quotes, numbers, and outcomes.
    pub highlights: Vec<String>,
    /// Unresolved questions, blockers, and follow-ups.
    pub open_items: Vec<String>,
    /// Model topical tags (the `meeting` tag is added by assembly).
    pub tags: Vec<String>,
    /// Deduplicated personal actions.
    pub tasks: Vec<ExtractedTaskCandidate>,
}

/// Parses the Reduce reply with the same tolerant JSON extraction as the
/// Map stage.
pub fn parse_meeting_reduce_notes(raw: &str) -> Result<MeetingReduceNotes, InferenceError> {
    let candidate = crate::extraction::extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the meeting reduce output".to_owned())
    })?;
    serde_json::from_str(candidate).map_err(|err| {
        InferenceError::Parse(format!(
            "meeting reduce JSON did not match the schema: {err}"
        ))
    })
}

/// Normalized tags with `meeting` guaranteed present: the model's tags are
/// normalized first, then the invariant tag is inserted and the list is
/// trimmed back to the normalization cap by dropping the *last* topical
/// tag (never the invariant one).
pub fn meeting_tags(model_tags: &[String]) -> Vec<String> {
    let mut tags = normalize_extraction_tags(model_tags);
    if tags.iter().any(|tag| tag == MEETING_TAG) {
        return tags;
    }
    tags.insert(0, MEETING_TAG.to_owned());
    // `normalize_extraction_tags` caps at 4; keep that cap by trimming the
    // tail so the invariant tag always survives.
    tags.truncate(4);
    tags
}

/// Deterministic summary body: Overview, then Key decisions, then Open
/// items, then Highlights (user markers first). Empty sections are omitted
/// so a short meeting never renders empty headers.
pub fn assemble_meeting_summary(
    overview: &str,
    key_decisions: &[String],
    open_items: &[String],
    highlights: &[String],
) -> String {
    let mut out = String::new();
    let overview = overview.trim();
    if !overview.is_empty() {
        out.push_str(overview);
    }
    for (heading, items) in [
        ("Key decisions", key_decisions),
        ("Open items", open_items),
        ("Highlights", highlights),
    ] {
        if items.is_empty() {
            continue;
        }
        if !out.is_empty() {
            out.push('\n');
        }
        out.push_str(heading);
        out.push(':');
        for item in items {
            let item = item.trim();
            if item.is_empty() {
                continue;
            }
            out.push_str("\n- ");
            out.push_str(item);
        }
    }
    out
}

/// Highlights with the user's own `[MM:SS]` markers first: the moments the
/// user chose to mark outrank anything the model picked up.
pub fn assemble_meeting_highlights(
    user_markers: &[String],
    model_highlights: &[String],
) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for marker in user_markers {
        let marker = marker.trim();
        if marker.is_empty() || out.iter().any(|existing: &String| existing == marker) {
            continue;
        }
        out.push(marker.to_owned());
    }
    for highlight in model_highlights {
        let highlight = highlight.trim();
        if highlight.is_empty() || out.iter().any(|existing: &String| existing == highlight) {
            continue;
        }
        out.push(highlight.to_owned());
    }
    out
}

/// The `[MM:SS]` / `[H:MM:SS]` marker lines the user typed into the body,
/// in order. These are preserved verbatim and never replaced by the
/// transcript (ADR-0111 §3).
pub fn user_body_markers(body: &str) -> Vec<String> {
    let mut markers: Vec<String> = Vec::new();
    for line in body.lines() {
        let line = line.trim();
        if !line.starts_with('[') {
            continue;
        }
        let Some(close) = line.find(']') else {
            continue;
        };
        let stamp = &line[1..close];
        // A marker is digits, colons, and optional separators only.
        if stamp.is_empty() || !stamp.chars().all(|c| c.is_ascii_digit() || c == ':') {
            continue;
        }
        if !markers.iter().any(|existing: &String| *existing == line) {
            markers.push(line.to_owned());
        }
    }
    markers
}

/// Trims a Map reply that failed to parse down to a usable excerpt so one
/// bad chunk degrades instead of losing the whole meeting.
pub fn chunk_excerpt_fallback(chunk: &str) -> MeetingMapNotes {
    let trimmed = chunk.trim();
    let excerpt: String = trimmed.chars().take(400).collect();
    MeetingMapNotes {
        summary: excerpt,
        decisions: Vec::new(),
        open_items: Vec::new(),
        tasks: Vec::new(),
    }
}

/// Deduplicates Reduce task candidates across chunks: case-insensitive on
/// the title, first spelling wins, owner prefixes ("Kaiya: ship Phase 1")
/// preserved verbatim, and pure capture-bookkeeping titles ("Save this …")
/// dropped so a meeting never spawns bookkeeping tasks.
pub fn dedupe_task_candidates(
    candidates: &[ExtractedTaskCandidate],
) -> Vec<ExtractedTaskCandidate> {
    let mut out: Vec<ExtractedTaskCandidate> = Vec::new();
    let mut seen: Vec<String> = Vec::new();
    for candidate in candidates {
        let title = candidate.title.trim();
        if title.is_empty() || crate::pipeline::is_capture_meta_task(title) {
            continue;
        }
        let key = title.to_lowercase();
        if seen.contains(&key) {
            continue;
        }
        seen.push(key);
        out.push(ExtractedTaskCandidate {
            title: title.to_owned(),
            due_text: candidate
                .due_text
                .as_deref()
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .map(ToOwned::to_owned),
        });
    }
    out
}

/// Merges the per-chunk Map notes into one Reduce input: every chunk's
/// summary, decisions, open items, and tasks in chunk order, deduplicated
/// on the normalized line so repeated seams do not triple-list.
pub fn merge_map_notes(notes: &[MeetingMapNotes]) -> MeetingReduceNotes {
    let mut decisions: Vec<String> = Vec::new();
    let mut open_items: Vec<String> = Vec::new();
    let highlights: Vec<String> = Vec::new();
    let mut tasks: Vec<ExtractedTaskCandidate> = Vec::new();
    let mut overview_parts: Vec<String> = Vec::new();
    for note in notes {
        let summary = note.summary.trim();
        if !summary.is_empty()
            && !overview_parts
                .iter()
                .any(|existing| existing.eq_ignore_ascii_case(summary))
        {
            overview_parts.push(summary.to_owned());
        }
        for decision in &note.decisions {
            push_unique(&mut decisions, decision);
        }
        for item in &note.open_items {
            push_unique(&mut open_items, item);
        }
        tasks.extend_from_slice(&note.tasks);
    }
    MeetingReduceNotes {
        title: String::new(),
        overview: overview_parts.join(" "),
        key_decisions: decisions,
        highlights,
        open_items,
        tags: Vec::new(),
        tasks: dedupe_task_candidates(&tasks),
    }
}

/// Appends `value` to `out` unless an equal (trimmed, case-insensitive)
/// line is already there.
fn push_unique(out: &mut Vec<String>, value: &str) {
    let value = value.trim();
    if value.is_empty()
        || out
            .iter()
            .any(|existing| existing.eq_ignore_ascii_case(value))
    {
        return;
    }
    out.push(value.to_owned());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timestamp_formats_minutes_and_hours() {
        assert_eq!(format_timestamp_ms(0), "[00:00]");
        assert_eq!(format_timestamp_ms(65_000), "[01:05]");
        assert_eq!(format_timestamp_ms(599_000), "[09:59]");
        assert_eq!(format_timestamp_ms(3_600_000), "[1:00:00]");
        assert_eq!(format_timestamp_ms(3_725_000), "[1:02:05]");
    }

    #[test]
    fn stitch_dedupes_repeated_seam_words() {
        // The 2 s audio overlap makes whisper repeat "release notes today"
        // at the seam; the repeat is dropped, case/punctuation ignored.
        assert_eq!(
            stitch_chunk_overlap(
                "we will ship the release notes today",
                "Release notes, today! Kaiya owns it."
            ),
            "we will ship the release notes today Kaiya owns it."
        );
        // No overlap: both sides are kept.
        assert_eq!(
            stitch_chunk_overlap("buy tape and nails", "then email Sam"),
            "buy tape and nails then email Sam"
        );
        // A single shared word is coincidence, not a repeated phrase.
        assert_eq!(
            stitch_chunk_overlap("call mom tonight", "tomorrow we meet"),
            "call mom tonight tomorrow we meet"
        );
        // Empty sides degrade honestly.
        assert_eq!(stitch_chunk_overlap("", "next chunk"), "next chunk");
        assert_eq!(stitch_chunk_overlap("prev chunk", "   "), "prev chunk");
    }

    #[test]
    fn transcript_blocks_stamp_every_sixty_seconds_and_after_silence() {
        let blocks = vec![
            TranscriptBlock {
                start_ms: 0,
                text: "opening".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 28_000,
                text: "still talking".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 62_000,
                text: "past a minute".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 5_000_000,
                text: "after a long silent gap".to_owned(),
                after_silence: true,
            },
        ];
        // 28 s is inside the 60 s window (no stamp); 62 s and the silent
        // gap jump both stamp.
        assert_eq!(
            format_chunked_transcript(&blocks),
            "[00:00] opening\nstill talking\n[01:02] past a minute\n[1:23:20] after a long silent gap"
        );
        // Empty blocks never contribute a line.
        assert_eq!(
            format_chunked_transcript(&[TranscriptBlock {
                start_ms: 0,
                text: "  ".to_owned(),
                after_silence: false,
            }]),
            ""
        );
    }

    #[test]
    fn transcript_blocks_strip_repeated_seam_words() {
        // The 2 s audio overlap makes whisper repeat "release notes today"
        // at the seam: consecutive blocks (no silence between) drop the
        // repeat; a silence skip keeps both sides; a pure-repeat block is
        // skipped entirely.
        let blocks = vec![
            TranscriptBlock {
                start_ms: 0,
                text: "we will ship the release notes today".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 28_000,
                text: "Release notes, today! Kaiya owns it.".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 5_000_000,
                text: "release notes today again".to_owned(),
                after_silence: true,
            },
        ];
        assert_eq!(
            format_chunked_transcript(&blocks),
            "[00:00] we will ship the release notes today\nKaiya owns it.\n[1:23:20] release notes today again"
        );
        // The middle block is entirely seam repeat of the first, so it
        // contributes no line; the third block still continues cleanly.
        let blocks = vec![
            TranscriptBlock {
                start_ms: 0,
                text: "ship the release notes today".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 28_000,
                text: "release notes today".to_owned(),
                after_silence: false,
            },
            TranscriptBlock {
                start_ms: 56_000,
                text: "and Kaiya reviews it".to_owned(),
                after_silence: false,
            },
        ];
        assert_eq!(
            format_chunked_transcript(&blocks),
            "[00:00] ship the release notes today\nand Kaiya reviews it"
        );
    }

    #[test]
    fn chunk_budget_scales_and_caps() {
        assert_eq!(map_chunk_char_budget(0), 4500);
        assert_eq!(map_chunk_char_budget(4096), 4500);
        assert_eq!(map_chunk_char_budget(2048), 4500);
        assert_eq!(map_chunk_char_budget(8192), 9000);
        assert_eq!(map_chunk_char_budget(16_384), 12_000);
        assert_eq!(map_chunk_char_budget(u32::MAX), 12_000);
    }

    #[test]
    fn chunk_split_respects_budget_and_carry() {
        let text = "First sentence here. Second sentence here. Third sentence follows.";
        let chunks = split_transcript_chunks(text, 40);
        assert!(!chunks.is_empty());
        for chunk in &chunks {
            assert!(chunk.len() <= 40, "chunk over budget: {chunk:?}");
        }
        // Every source sentence survives somewhere across the chunks.
        let joined = chunks.join(" ");
        for word in ["First", "sentence", "Third", "follows."] {
            assert!(joined.contains(word), "lost {word}");
        }
        // A long single word is cut on a char boundary, never dropped.
        let long = "x".repeat(95);
        let cut = split_transcript_chunks(&long, 40);
        assert_eq!(cut.iter().map(|c| c.len()).sum::<usize>(), 95);
        assert!(cut.iter().all(|chunk| chunk.len() <= 40));
        // Empty input yields no chunks.
        assert!(split_transcript_chunks("   ", 100).is_empty());
    }

    #[test]
    fn map_notes_parse_and_bad_reply_is_an_error() {
        let notes = parse_meeting_map_notes(
            r#"{"summary":"Shipped phase 1.","decisions":["Ship Friday"],"open_items":[],"tasks":[{"title":"Email Sam","due_text":"Friday"}]}"#,
        )
        .expect("parse");
        assert_eq!(notes.summary, "Shipped phase 1.");
        assert_eq!(notes.decisions, vec!["Ship Friday".to_owned()]);
        assert_eq!(notes.tasks.len(), 1);
        assert!(matches!(
            parse_meeting_map_notes("no json here"),
            Err(InferenceError::Parse(_))
        ));
    }

    #[test]
    fn excerpt_fallback_keeps_chunk_text() {
        let notes = chunk_excerpt_fallback("  a long rambling chunk  ");
        assert_eq!(notes.summary, "a long rambling chunk");
        assert!(notes.tasks.is_empty());
    }

    #[test]
    fn meeting_tag_survives_normalization() {
        let tags = meeting_tags(&["Meeting".to_owned(), "roadmap".to_owned()]);
        assert_eq!(tags.first().map(String::as_str), Some("meeting"));
        assert!(tags.contains(&"roadmap".to_owned()));
        // The model already asked for it: no duplicate.
        let again = meeting_tags(&["meeting".to_owned()]);
        assert_eq!(again, vec!["meeting".to_owned()]);
        // A full topical list is trimmed at the tail, never at the tag.
        let crowded = meeting_tags(&[
            "alpha".to_owned(),
            "beta".to_owned(),
            "gamma".to_owned(),
            "delta".to_owned(),
        ]);
        assert_eq!(crowded.len(), 4);
        assert_eq!(crowded.first().map(String::as_str), Some("meeting"));
        assert!(!crowded.contains(&"delta".to_owned()));
    }

    #[test]
    fn markers_are_read_from_the_body_and_precede_highlights() {
        let body = "[00:12] start\nnotes\n[1:02:03] decision\nnot a marker";
        assert_eq!(
            user_body_markers(body),
            vec!["[00:12] start".to_owned(), "[1:02:03] decision".to_owned()]
        );
        let highlights = assemble_meeting_highlights(
            &["[00:12] start".to_owned()],
            &["[00:12] start".to_owned(), "budget approved".to_owned()],
        );
        assert_eq!(
            highlights,
            vec!["[00:12] start".to_owned(), "budget approved".to_owned()]
        );
    }

    #[test]
    fn summary_omits_empty_sections() {
        assert_eq!(
            assemble_meeting_summary("Overview.", &["Ship Friday".to_owned()], &[], &[]),
            "Overview.\nKey decisions:\n- Ship Friday"
        );
        assert_eq!(assemble_meeting_summary("", &[], &[], &[]), "");
        assert_eq!(
            assemble_meeting_summary("", &[], &["Ask legal".to_owned()], &[]),
            "Open items:\n- Ask legal"
        );
        assert_eq!(
            assemble_meeting_summary("", &[], &[], &["[00:12] start".to_owned()]),
            "Highlights:\n- [00:12] start"
        );
    }

    #[test]
    fn merged_notes_dedupe_and_drop_meta_tasks() {
        let notes = vec![
            MeetingMapNotes {
                summary: "Phase 1 scoped.".to_owned(),
                decisions: vec!["Ship Friday".to_owned()],
                open_items: vec!["Ask legal".to_owned()],
                tasks: vec![
                    ExtractedTaskCandidate {
                        title: "Kaiya: ship Phase 1".to_owned(),
                        due_text: Some("Friday".to_owned()),
                    },
                    ExtractedTaskCandidate {
                        title: "save this note".to_owned(),
                        due_text: None,
                    },
                ],
            },
            MeetingMapNotes {
                summary: "Phase 1 scoped.".to_owned(),
                decisions: vec!["ship friday".to_owned()],
                open_items: Vec::new(),
                tasks: vec![ExtractedTaskCandidate {
                    title: "kaiya: ship phase 1".to_owned(),
                    due_text: None,
                }],
            },
        ];
        let merged = merge_map_notes(&notes);
        assert_eq!(merged.overview, "Phase 1 scoped.");
        assert_eq!(merged.key_decisions, vec!["Ship Friday".to_owned()]);
        assert_eq!(merged.open_items, vec!["Ask legal".to_owned()]);
        // Owner prefix kept verbatim, case-duplicate dropped, meta-task gone.
        assert_eq!(merged.tasks.len(), 1);
        assert_eq!(merged.tasks[0].title, "Kaiya: ship Phase 1");
        assert_eq!(merged.tasks[0].due_text.as_deref(), Some("Friday"));
    }
}
