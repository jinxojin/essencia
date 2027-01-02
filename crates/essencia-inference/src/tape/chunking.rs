//! Transcript chunking, overlap stitching, timestamp formatting, and marker shaping.

use super::*;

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
    /// [`TAPE_TIMESTAMP_INTERVAL_MS`].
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
/// `next`. Tries exact tail match first (skip_tail=0, count descending from
/// [`STITCH_MAX_WORDS`] down to [`STITCH_MIN_WORDS`]), then fuzzy match with
/// skip_tail 1..=2 (count descending from [`STITCH_MAX_WORDS`] down to
/// [`STITCH_MIN_WORDS_FUZZY`]). Returns the remaining tail of `next` (empty
/// when `next` is all seam repeat).
pub fn strip_overlap_prefix(previous: &str, next: &str) -> String {
    let next = next.trim();
    if previous.trim().is_empty() || next.is_empty() {
        return next.to_owned();
    }
    let prev_words: Vec<&str> = previous.split_whitespace().collect();
    let next_words: Vec<&str> = next.split_whitespace().collect();
    let prev_len = prev_words.len();
    let next_len = next_words.len();

    // Pre-compute normalized keys for efficiency
    let prev_keys: Vec<String> = prev_words.iter().map(|w| word_key(w)).collect();
    let next_keys: Vec<String> = next_words.iter().map(|w| word_key(w)).collect();

    // Pass 1: exact match (skip_tail = 0)
    let limit_exact = STITCH_MAX_WORDS.min(prev_len).min(next_len);
    for count in (STITCH_MIN_WORDS..=limit_exact).rev() {
        let start = prev_len - count;
        let mut matched = true;
        for i in 0..count {
            let prev_key = &prev_keys[start + i];
            let next_key = &next_keys[i];
            if prev_key.is_empty() || next_key.is_empty() {
                matched = false;
                break;
            }
            if prev_key != next_key {
                matched = false;
                break;
            }
        }
        if matched {
            return next_words[count..].join(" ");
        }
    }

    // Pass 2: fuzzy match with skip_tail 1..=2
    let limit_fuzzy = STITCH_MAX_WORDS.min(prev_len).min(next_len);
    for skip_tail in 1..=2 {
        for count in (STITCH_MIN_WORDS_FUZZY..=limit_fuzzy).rev() {
            if skip_tail + count > prev_len {
                continue;
            }
            let start = prev_len - skip_tail - count;
            let mut matched = true;
            for i in 0..count {
                let prev_key = &prev_keys[start + i];
                let next_key = &next_keys[i];
                if prev_key.is_empty() || next_key.is_empty() {
                    matched = false;
                    break;
                }
                if prev_key != next_key {
                    matched = false;
                    break;
                }
            }
            if matched {
                return next_words[count..].join(" ");
            }
        }
    }

    // No match found, return next unchanged
    next.to_owned()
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
/// stamped when it is first, when [`TAPE_TIMESTAMP_INTERVAL_MS`] have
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
                block.start_ms.saturating_sub(last) >= TAPE_TIMESTAMP_INTERVAL_MS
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

/// Drops repeated 2 s seam words at the front of a contiguous window's timed
/// segments while keeping timestamps on every surviving segment.
pub fn dedupe_window_segments(
    previous_raw: &str,
    segments: Vec<essencia_core::diarization::TimedTranscriptSegment>,
) -> Vec<essencia_core::diarization::TimedTranscriptSegment> {
    if previous_raw.trim().is_empty() || segments.is_empty() {
        return segments;
    }
    let joined = segments
        .iter()
        .map(|seg| seg.text.trim())
        .filter(|text| !text.is_empty())
        .collect::<Vec<_>>()
        .join(" ");
    let joined_words: Vec<&str> = joined.split_whitespace().collect();
    let stripped = strip_overlap_prefix(previous_raw, &joined);
    let stripped_words: Vec<&str> = stripped.split_whitespace().collect();
    let mut words_to_drop = joined_words.len().saturating_sub(stripped_words.len());
    if words_to_drop == 0 {
        return segments;
    }
    let mut out = Vec::with_capacity(segments.len());
    for seg in segments {
        if words_to_drop == 0 {
            out.push(seg);
            continue;
        }
        let words: Vec<&str> = seg.text.split_whitespace().collect();
        if words.len() <= words_to_drop {
            words_to_drop -= words.len();
            continue;
        }
        let kept = words[words_to_drop..].join(" ");
        words_to_drop = 0;
        if !kept.is_empty() {
            out.push(essencia_core::diarization::TimedTranscriptSegment {
                start_ms: seg.start_ms,
                end_ms: seg.end_ms,
                text: kept,
            });
        }
    }
    out
}

/// Formats already-deduped timed Whisper segments into the standard `[MM:SS]`
/// transcript (fail-open fallback when diarization fails or finds 0 turns).
pub fn format_plain_timed_segments(
    segments: &[essencia_core::diarization::TimedTranscriptSegment],
) -> String {
    format_plain_timed_segments_with_markers(segments, &[])
}

/// Formats timed Whisper segments into `[MM:SS]` lines, forcing an extra inline
/// timestamp anchor near each user marker so small models can tie marked
/// moments directly to the spoken sentence even without diarization.
pub fn format_plain_timed_segments_with_markers(
    segments: &[essencia_core::diarization::TimedTranscriptSegment],
    marker_ms: &[u64],
) -> String {
    use std::collections::BTreeSet;
    let mut marker_anchors: BTreeSet<usize> = BTreeSet::new();
    let window_before = essencia_core::tape_markers::MARKER_WINDOW_BEFORE_MS;
    for &m in marker_ms {
        let hit = segments
            .iter()
            .enumerate()
            .find(|(_, seg)| {
                !seg.text.trim().is_empty()
                    && seg.end_ms >= m.saturating_sub(window_before)
                    && seg.start_ms <= m
            })
            .map(|(idx, _)| idx)
            .or_else(|| {
                segments
                    .iter()
                    .enumerate()
                    .filter(|(_, seg)| !seg.text.trim().is_empty())
                    .min_by_key(|(_, seg)| seg.start_ms.abs_diff(m))
                    .map(|(idx, _)| idx)
            });
        if let Some(idx) = hit {
            marker_anchors.insert(idx);
        }
    }
    let mut out = String::new();
    let mut last_stamped_ms: Option<u64> = None;
    for (idx, seg) in segments.iter().enumerate() {
        let text = seg.text.trim();
        if text.is_empty() {
            continue;
        }
        let stamp = out.is_empty()
            || marker_anchors.contains(&idx)
            || last_stamped_ms
                .is_none_or(|last| seg.start_ms.saturating_sub(last) >= TAPE_TIMESTAMP_INTERVAL_MS);
        if !out.is_empty() {
            out.push('\n');
        }
        if stamp {
            out.push_str(&format_timestamp_ms(seg.start_ms));
            out.push(' ');
            last_stamped_ms = Some(seg.start_ms);
        }
        out.push_str(text);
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
/// [`TAPE_CHUNK_OVERLAP_CHARS`] characters of tail so the Map stage sees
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
    let carry_chars = TAPE_CHUNK_OVERLAP_CHARS.min(budget);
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
        key_points: Vec::new(),
        open_items: Vec::new(),
        tasks: Vec::new(),
    }
}

/// Parses one `[MM:SS]` / `[H:MM:SS]` stamp to milliseconds. Surrounding
/// brackets are optional; every part must be non-empty ASCII digits.
/// `None` for anything else (words, empty parts, overflow).
pub fn parse_timestamp_ms(stamp: &str) -> Option<u64> {
    let trimmed = stamp.trim();
    let inner = trimmed
        .strip_prefix('[')
        .and_then(|rest| rest.strip_suffix(']'))
        .unwrap_or(trimmed);
    let parts: Vec<&str> = inner.split(':').collect();
    let (hours, minutes, seconds) = match parts.len() {
        2 => (
            0u64,
            parts[0].parse::<u64>().ok()?,
            parts[1].parse::<u64>().ok()?,
        ),
        3 => (
            parts[0].parse::<u64>().ok()?,
            parts[1].parse::<u64>().ok()?,
            parts[2].parse::<u64>().ok()?,
        ),
        _ => return None,
    };
    Some(
        hours.saturating_mul(3_600_000)
            + minutes.saturating_mul(60_000)
            + seconds.saturating_mul(1_000),
    )
}

/// The user's body marker timestamps in milliseconds, in marker order
/// (unparseable markers drop out; [`user_body_markers`] already deduped
/// lines, and equal timestamps dedupe here too).
pub fn user_marker_timestamps_ms(body: &str) -> Vec<u64> {
    let mut out: Vec<u64> = Vec::new();
    for marker in user_body_markers(body) {
        // A marker line is "[MM:SS] text": parse the bracketed stamp.
        let Some(stamp) = marker
            .strip_prefix('[')
            .and_then(|rest| rest.split_once(']').map(|(stamp, _)| stamp))
        else {
            continue;
        };
        let Some(ms) = parse_timestamp_ms(stamp) else {
            continue;
        };
        if !out.contains(&ms) {
            out.push(ms);
        }
    }
    out
}

/// Byte index of the `char_count`-th character (or the end of the string).
fn byte_index_of_char(text: &str, char_count: usize) -> usize {
    text.char_indices()
        .nth(char_count)
        .map(|(index, _)| index)
        .unwrap_or(text.len())
}

/// Extends `idx` forward to the end of the word it lands in, so a cut
/// never splits a word (Tape Mode slice 1 classifier excerpt shaping).
fn word_end_at(text: &str, idx: usize) -> usize {
    let mut end = idx.min(text.len());
    while end < text.len() && !text.as_bytes()[end].is_ascii_whitespace() {
        end += 1;
    }
    end
}

/// Retreats `idx` to the start of the word it lands in, so a cut never
/// starts mid-word.
fn word_start_at(text: &str, idx: usize) -> usize {
    let mut start = idx.min(text.len());
    while start > 0 && !text.as_bytes()[start - 1].is_ascii_whitespace() {
        start -= 1;
    }
    start
}

/// Marker-agnostic classifier input (Tape Mode slice 1): inline stamps
/// stripped, whitespace normalized, trimmed. At or below the 1800-char
/// budget the whole text goes; above it, ~1200 head chars + `\n...\n` +
/// ~600 chars from the midpoint, each cut clamped to a word boundary.
pub fn classifier_transcript_excerpt(transcript: &str) -> String {
    let stripped = strip_inline_timestamps(transcript);
    let text = stripped.split_whitespace().collect::<Vec<_>>().join(" ");
    let total = text.chars().count();
    if total <= CLASSIFIER_EXCERPT_CHARS {
        return text;
    }
    let head_end = word_end_at(&text, byte_index_of_char(&text, CLASSIFIER_HEAD_CHARS));
    let head = text[..head_end].trim_end();
    let tail_start = word_start_at(&text, byte_index_of_char(&text, total / 2));
    let tail_end = word_end_at(
        &text,
        byte_index_of_char(&text, total / 2 + CLASSIFIER_TAIL_CHARS),
    );
    let tail = text[tail_start..tail_end.max(tail_start)].trim();
    format!("{head}\n...\n{tail}")
}

/// The first `[MM:SS]` / `[H:MM:SS]` stamp inside one chunk, if any —
/// the chunk's approximate start on the recording timeline.
fn chunk_first_stamp_ms(chunk: &str) -> Option<u64> {
    let mut rest = chunk;
    while let Some(open) = rest.find('[') {
        let after = &rest[open + 1..];
        let run: String = after
            .chars()
            .take_while(|c| c.is_ascii_digit() || *c == ':')
            .collect();
        let tail = &after[run.len()..];
        if !run.is_empty() && run.contains(':') && tail.starts_with(']') {
            return parse_timestamp_ms(&run);
        }
        rest = after;
    }
    None
}

/// Assigns each user marker timestamp bidirectionally to every chunk span
/// overlapping `[moment - 12s, moment + 10s]` via `essencia_core::tape_markers`.
pub fn markers_for_chunks(marker_ms: &[u64], chunks: &[String]) -> Vec<Vec<u64>> {
    let starts: Vec<Option<u64>> = chunks
        .iter()
        .map(|chunk| chunk_first_stamp_ms(chunk))
        .collect();
    essencia_core::tape_markers::assign_markers_to_chunk_spans(marker_ms, &starts)
}

/// Renders one chunk for the Map/Reduce stage with its user markers:
/// `Marked moments: [00:41], [01:15]\n\n<chunk>` when markers exist,
/// else the chunk untouched. The header is emphasis only — the chunk body
/// is never rewritten, and raw markers must never be copied into any
/// output field (prompt rule).
pub fn format_chunk_with_markers(chunk: &str, markers: &[String]) -> String {
    let mut rendered: Vec<&str> = Vec::new();
    for marker in markers {
        let marker = marker.trim();
        if marker.is_empty()
            || rendered
                .iter()
                .any(|existing| existing.eq_ignore_ascii_case(marker))
        {
            continue;
        }
        rendered.push(marker);
    }
    if rendered.is_empty() {
        return chunk.to_owned();
    }
    format!("Marked moments: {}\n\n{}", rendered.join(", "), chunk)
}
