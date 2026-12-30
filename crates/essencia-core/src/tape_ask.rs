//! Tape-aware Ask Vault grounding (ADR-0113): the pure excerpt
//! selector, tape-question prompt builder, and `[MM:SS]` citation
//! parser behind the Search-tab Ask Vault. Always compiled (no feature
//! gate, zero rusqlite/uniffi): desktop can reuse the same contract
//! under `--no-default-features`.
//!
//! Honesty contract (ADR-0112): an excerpt only carries a seek
//! timestamp or speaker when a real `tape_segments` turn scored above
//! zero for the question. An unmatched tape falls back to the summary
//! plus the leading turns and reports `None` for both — never a
//! fabricated anchor.

use crate::diarization::AttributedSegment;

/// One matched tape turn anchor: the seek offset plus the speaker label
/// the excerpt credits. Both come from a real scored turn — never
/// invented.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TapeAskAnchor {
    /// Turn start in milliseconds from the recording head.
    pub start_ms: u64,
    /// Speaker label of the matched turn (`You`, `Speaker 2`, a saved name).
    pub speaker_label: String,
}

/// One targeted tape excerpt for the Ask Vault (ADR-0113): the rendered
/// summary + relevant turn lines, the best real anchor when any turn
/// matched, and the top matched anchors for the seek pills.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TapeAskExcerpt {
    /// Rendered excerpt text, UTF-8 safe within the caller's char budget.
    pub text: String,
    /// Start of the best matched anchor (`None` when no turn matched).
    pub best_timestamp_ms: Option<u64>,
    /// Speaker label of the best matched anchor (`None` when no turn matched).
    pub best_speaker: Option<String>,
    /// Top matched anchors, deduplicated within [`TAPE_ASK_ANCHOR_DEDUPE_MS`].
    pub matched_anchors: Vec<TapeAskAnchor>,
}

/// One prior question/answer pair of the Ask Vault session, handed to
/// the tape prompt builder as conversational memory (ADR-0113).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TapeAskTurn {
    pub question: String,
    pub answer: String,
}

/// The rendered tape-grounded Ask prompt (ADR-0113): the system
/// grounding rules plus the budgeted user turn and its anchors.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TapeAskPrompt {
    pub system_prompt: String,
    pub user_prompt: String,
    /// Anchors of the turns included in the transcript section.
    pub included_anchors: Vec<TapeAskAnchor>,
}

/// Strict grounding system prompt for one tape (ADR-0113): answer only
/// from the provided tape context, cite inline as `[MM:SS]`, name the
/// speaker, and abstain plainly when the tape lacks the answer.
pub const TAPE_ASK_SYSTEM_PROMPT: &str = r#"You are Essencia's vault assistant answering one question about a single tape recording. The tape context below carries inline [MM:SS] timestamps and speaker names.

RULES:
- Answer only from the tape summary, notes, and transcript provided. Never invent facts, timestamps, names, or details that are not in them.
- Cite every claim inline with its timestamp in [MM:SS] form (for example [04:31], or [1:04:31] past one hour). Put each citation right after the sentence it supports.
- Name the speaker when it matters: write Robert said ... [02:15].
- If the tape does not contain the answer, say plainly that you couldn't find it in the tape. Never guess and never pad.
- Answer in the same language as the question.
- Be concise: one to three short sentences plus citations."#;

/// Common English glue words dropped from the question tokenizer (the
/// contract list plus the obvious closed-class companions). Short
/// non-stopwords (`ai`, `db`, `ui`) and non-ASCII words survive.
const TAPE_ASK_STOPWORDS: &[&str] = &[
    "the", "and", "for", "that", "with", "what", "which", "who", "did", "say", "said", "about",
    "was", "were", "this", "from", "have", "has", "are", "not", "but", "you", "your", "is", "it",
    "in", "on", "at", "to", "of", "or", "can", "could", "will", "would", "should", "do", "does",
    "how", "when", "where", "why", "there", "their", "they", "them", "than", "then", "these",
    "those", "been", "being", "am", "so", "as", "no", "nor", "too", "very", "just", "now", "here",
    "all", "any", "some", "such", "only", "same", "because", "while", "before", "after", "into",
    "over", "under", "once", "out", "off", "up", "down", "he", "she", "his", "her", "him", "me",
    "my", "we", "our", "us", "if",
];

/// Conversation memory cap: the last 2 prior turns (parity with
/// `essencia_inference::ask::MAX_PRIOR_TURNS`).
const TAPE_ASK_MAX_PRIOR_TURNS: usize = 2;

/// Per-turn question/answer caps in the prior-conversation block
/// (parity with the vault Ask prompter).
const TAPE_ASK_PRIOR_QUESTION_CHAR_CAP: usize = 300;
const TAPE_ASK_PRIOR_ANSWER_CHAR_CAP: usize = 600;

/// Cap on the summary + body header block so one huge note can never
/// eat the transcript budget.
const TAPE_ASK_HEADER_CHAR_CAP: usize = 1_200;

/// Cap on one turn's text inside a rendered line.
const TAPE_ASK_TURN_CHAR_CAP: usize = 400;

/// Excerpt windows: the top 3 matched turns (ADR-0113 §3).
const TAPE_ASK_EXCERPT_MAX_WINDOWS: usize = 3;

/// Prompt windows: up to 6 matched turns when the verbatim transcript
/// does not fit the budget (ADR-0113 §4).
const TAPE_ASK_MAX_WINDOWS: usize = 6;

/// Leading turns kept in the zero-match honesty fallback.
const TAPE_ASK_FALLBACK_LEADING_TURNS: usize = 3;

/// Anchor dedup window: two anchors this close are the same match.
const TAPE_ASK_ANCHOR_DEDUPE_MS: u64 = 2_000;

/// Content tokens of `text`: maximal runs of Unicode alphanumeric
/// characters, lowercased, at least 2 characters long, minus the common
/// English glue words. A 2-char non-stopword (`ai`, `db`, `ui`) and any
/// non-ASCII word survive; single characters and glue never do.
fn content_tokens(text: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    for ch in text.chars() {
        if ch.is_alphanumeric() {
            current.extend(ch.to_lowercase());
        } else if !current.is_empty() {
            push_content_token(&mut tokens, &current);
            current.clear();
        }
    }
    if !current.is_empty() {
        push_content_token(&mut tokens, &current);
    }
    tokens
}

fn push_content_token(tokens: &mut Vec<String>, candidate: &str) {
    if candidate.chars().count() < 2 {
        return;
    }
    if TAPE_ASK_STOPWORDS.contains(&candidate) {
        return;
    }
    tokens.push(candidate.to_owned());
}

/// Lowercased Unicode alphanumeric words of `text`, keeping single-char
/// words and digits (e.g. `"i"`, `"2"`) and skipping stopword removal.
fn raw_words(text: &str) -> Vec<String> {
    let mut words = Vec::new();
    let mut current = String::new();
    for ch in text.chars() {
        if ch.is_alphanumeric() {
            current.extend(ch.to_lowercase());
        } else if !current.is_empty() {
            words.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        words.push(current);
    }
    words
}

/// Speaker-label boost matcher (inspects raw words before stopword and
/// 1-char stripping):
/// - `"You"` matches first/second-person pronouns (`"i"`, `"me"`, `"my"`,
///   `"myself"`, `"you"`, `"your"`).
/// - Multi-word labels (e.g. `"Speaker 2"`, `"Mr Frederick"`) match
///   only as a contiguous slice so `"Speaker 2"` never boosts
///   `"Speaker 1"`.
/// - Single-word labels (len >= 2) match as an exact word.
fn speaker_label_matches_question(question: &str, speaker_label: &str) -> bool {
    let q = raw_words(question);
    let l = raw_words(speaker_label);
    if l.is_empty() {
        return false;
    }
    if l.len() == 1 && l[0] == "you" {
        return q
            .iter()
            .any(|w| matches!(w.as_str(), "i" | "me" | "my" | "myself" | "you" | "your"));
    }
    if l.len() >= 2 {
        return q.windows(l.len()).any(|w| w == l.as_slice());
    }
    if l[0].chars().count() < 2 {
        return false;
    }
    q.iter().any(|w| w == &l[0])
}

/// Score one turn against the question tokens (ADR-0113 §3): an exact
/// token match adds 3, a substring/prefix hit of a 4+ character token
/// adds 1, and a question word matching the speaker label adds 4 — or
/// 6 when at least one content token also hit. Only when `score > 0`,
/// overlapping a user marker window adds +1 as a salience tie-breaker.
fn score_turn(
    question: &str,
    tokens: &[String],
    marker_ms: &[u64],
    turn: &AttributedSegment,
) -> u32 {
    let turn_tokens = content_tokens(&turn.text);
    let lowered_text = turn.text.to_lowercase();
    let mut content_hits = 0_u32;
    let mut score = 0_u32;
    for token in tokens {
        if turn_tokens.iter().any(|candidate| candidate == token) {
            score += 3;
            content_hits += 1;
        } else if token.chars().count() >= 4 && lowered_text.contains(token) {
            score += 1;
            content_hits += 1;
        }
    }
    if speaker_label_matches_question(question, &turn.speaker_label) {
        score += if content_hits > 0 { 6 } else { 4 };
    }
    if score > 0
        && crate::tape_markers::turn_overlaps_marker_window(turn.start_ms, turn.end_ms, marker_ms)
    {
        score += 1;
    }
    score
}

/// Scored turns with a score above zero, best first (ties: earlier turn).
fn scored_turns(
    question: &str,
    tokens: &[String],
    marker_ms: &[u64],
    segments: &[AttributedSegment],
) -> Vec<(usize, u32)> {
    let mut scored: Vec<(usize, u32)> = segments
        .iter()
        .enumerate()
        .map(|(index, turn)| (index, score_turn(question, tokens, marker_ms, turn)))
        .filter(|(_, score)| *score > 0)
        .collect();
    scored.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
    scored
}

/// Top matched anchors, deduplicated within [`TAPE_ASK_ANCHOR_DEDUPE_MS`]:
/// scored turns in best-first order contribute their start/label unless
/// an already-kept anchor sits within the dedup window; at most 3.
fn top_matched_anchors(
    segments: &[AttributedSegment],
    scored: &[(usize, u32)],
) -> Vec<TapeAskAnchor> {
    let mut anchors = Vec::new();
    for &(index, _) in scored {
        if anchors.len() == TAPE_ASK_EXCERPT_MAX_WINDOWS {
            break;
        }
        let turn = &segments[index];
        let duplicated = anchors.iter().any(|kept: &TapeAskAnchor| {
            kept.start_ms.abs_diff(turn.start_ms) <= TAPE_ASK_ANCHOR_DEDUPE_MS
        });
        if duplicated {
            continue;
        }
        anchors.push(TapeAskAnchor {
            start_ms: turn.start_ms,
            speaker_label: turn.speaker_label.clone(),
        });
    }
    anchors
}

/// Merge ±1 windows around `picked` into sorted, disjoint chronological
/// turn indices.
fn merge_turn_windows(picked: &[usize], segment_count: usize) -> Vec<usize> {
    let mut ranges: Vec<(usize, usize)> = picked
        .iter()
        .map(|index| (index.saturating_sub(1), (*index + 1).min(segment_count - 1)))
        .collect();
    ranges.sort_unstable();
    let mut merged: Vec<(usize, usize)> = Vec::new();
    for (start, end) in ranges {
        let overlaps_previous = merged
            .last()
            .is_some_and(|(_, previous_end)| start <= *previous_end);
        if overlaps_previous {
            let last = merged.len() - 1;
            merged[last].1 = merged[last].1.max(end);
        } else {
            merged.push((start, end));
        }
    }
    merged
        .into_iter()
        .flat_map(|(start, end)| start..=end)
        .collect()
}

/// Rendered char count of chronological `indices` (with `...\n` between
/// gaps > 1), used by priority-first window packing.
fn rendered_turn_indices_chars(segments: &[AttributedSegment], indices: &[usize]) -> usize {
    let mut total = 0_usize;
    let mut previous: Option<usize> = None;
    for index in indices {
        if previous.is_some_and(|last| *index > last + 1) {
            total += "...\n".len();
        }
        total += render_turn_line(&segments[*index]).chars().count() + 1;
        previous = Some(*index);
    }
    total
}

/// Priority-first budget-aware turn selection: walk `scored` best-first
/// up to `max_windows`, skipping candidates within `abs_diff <= 1` of
/// an already-picked center (so `abs_diff == 2` merges cleanly into a
/// single span). Accept a candidate when its merged ±1 rendering fits
/// `char_budget`, or when nothing has been picked yet (guaranteeing the
/// #1 highest-scoring turn always survives).
fn select_budgeted_turn_indices(
    segments: &[AttributedSegment],
    scored: &[(usize, u32)],
    max_windows: usize,
    char_budget: usize,
) -> Vec<usize> {
    let mut picked: Vec<usize> = Vec::new();
    for &(index, _) in scored {
        if picked.len() == max_windows {
            break;
        }
        if picked.iter().any(|other| index.abs_diff(*other) <= 1) {
            continue;
        }
        let mut candidate = picked.clone();
        candidate.push(index);
        let candidate_indices = merge_turn_windows(&candidate, segments.len());
        let rendered_chars = rendered_turn_indices_chars(segments, &candidate_indices);
        if rendered_chars <= char_budget || picked.is_empty() {
            picked.push(index);
        }
    }
    let merged = merge_turn_windows(&picked, segments.len());
    // Single-window neighbor overflow guard: if ±1 neighbors push the #1
    // matched turn past char_budget, drop neighbors so the hit survives intact.
    if picked.len() == 1 && rendered_turn_indices_chars(segments, &merged) > char_budget {
        return vec![picked[0]];
    }
    merged
}

/// `[MM:SS]` below one hour, `[H:MM:SS]` at one hour and above — parity
/// with the diarization transcript stamps and the mobile marker labels.
fn format_tape_stamp(ms: u64) -> String {
    let total_seconds = ms / 1_000;
    let hours = total_seconds / 3_600;
    let minutes = (total_seconds % 3_600) / 60;
    let seconds = total_seconds % 60;
    if hours > 0 {
        format!("{hours}:{minutes:02}:{seconds:02}")
    } else {
        format!("{minutes:02}:{seconds:02}")
    }
}

/// One rendered turn line: `[MM:SS] Speaker: text` (text capped).
fn render_turn_line(turn: &AttributedSegment) -> String {
    format!(
        "[{}] {}: {}",
        format_tape_stamp(turn.start_ms),
        turn.speaker_label,
        truncate_chars(turn.text.trim(), TAPE_ASK_TURN_CHAR_CAP)
    )
}

/// UTF-8-safe truncation: never splits a multi-byte character.
fn truncate_chars(text: &str, max_chars: usize) -> &str {
    match text.char_indices().nth(max_chars) {
        Some((byte_index, _)) => &text[..byte_index],
        None => text,
    }
}

/// Push the summary header (at most `max_chars / 3` when non-blank).
fn push_summary_header(text: &mut String, summary: &str, max_chars: usize) {
    let budget = max_chars / 3;
    if summary.is_empty() || budget == 0 {
        return;
    }
    text.push_str(truncate_chars(summary, budget));
    text.push('\n');
}

/// Targeted tape excerpt for one Ask question (ADR-0113 §3): score the
/// speaker-attributed turns, render the top 3 non-overlapping ±1 windows
/// under the summary header, and report the best real anchor. With no
/// scored turn, fall back to the summary plus the leading turns and
/// report `None` for the anchor fields (honesty rule). With no segments
/// at all, return the truncated summary + body.
pub fn select_tape_excerpt_for_ask(
    question: &str,
    summary: &str,
    body: &str,
    transcript: Option<&str>,
    segments: &[AttributedSegment],
    max_chars: usize,
) -> TapeAskExcerpt {
    let summary = summary.trim();
    let body = body.trim();
    let transcript = transcript.map(str::trim).unwrap_or("");
    if segments.is_empty() {
        let mut parts: Vec<&str> = Vec::new();
        for piece in [summary, body, transcript] {
            if !piece.is_empty() && !parts.contains(&piece) {
                parts.push(piece);
            }
        }
        let text = parts.join("\n\n");
        return TapeAskExcerpt {
            text: truncate_chars(&text, max_chars).to_owned(),
            best_timestamp_ms: None,
            best_speaker: None,
            matched_anchors: Vec::new(),
        };
    }
    let tokens = content_tokens(question);
    let marker_ms = crate::tape_markers::parse_body_marker_timestamps_ms(body);
    let scored = scored_turns(question, &tokens, &marker_ms, segments);
    if scored.is_empty() {
        // Honesty fallback: nothing matched — summary plus the leading
        // turns, no claimed anchor.
        let mut text = String::new();
        push_summary_header(&mut text, summary, max_chars);
        for turn in segments.iter().take(TAPE_ASK_FALLBACK_LEADING_TURNS) {
            text.push_str(&render_turn_line(turn));
            text.push('\n');
        }
        return TapeAskExcerpt {
            text: truncate_chars(&text, max_chars).to_owned(),
            best_timestamp_ms: None,
            best_speaker: None,
            matched_anchors: Vec::new(),
        };
    }
    let anchors = top_matched_anchors(segments, &scored);
    let mut text = String::new();
    push_summary_header(&mut text, summary, max_chars);
    text.push_str("Relevant turns:\n");
    let header_chars = text.chars().count();
    let turn_budget = max_chars.saturating_sub(header_chars);
    let indices =
        select_budgeted_turn_indices(segments, &scored, TAPE_ASK_EXCERPT_MAX_WINDOWS, turn_budget);
    let mut previous: Option<usize> = None;
    for index in &indices {
        if previous.is_some_and(|last| *index > last + 1) {
            text.push_str("...\n");
        }
        text.push_str(&render_turn_line(&segments[*index]));
        text.push('\n');
        previous = Some(*index);
    }
    TapeAskExcerpt {
        text: truncate_chars(&text, max_chars).to_owned(),
        best_timestamp_ms: anchors.first().map(|anchor| anchor.start_ms),
        best_speaker: anchors.first().map(|anchor| anchor.speaker_label.clone()),
        matched_anchors: anchors,
    }
}

/// The transcript section of the tape prompt: the full verbatim
/// transcript when it fits `max_context_chars`, else up to
/// [`TAPE_ASK_MAX_WINDOWS`] ±1 windows packed priority-first with `...`
/// between disjoint windows (zero-match: the leading turns, honestly
/// unanchored). When `segments` is empty, emit the raw `transcript` if
/// non-blank.
fn render_transcript_section(
    transcript: Option<&str>,
    segments: &[AttributedSegment],
    scored: &[(usize, u32)],
    max_context_chars: usize,
) -> String {
    if segments.is_empty() {
        let raw = transcript.map(str::trim).unwrap_or("");
        if raw.is_empty() {
            return String::new();
        }
        let mut rendered = truncate_chars(raw, max_context_chars).to_owned();
        rendered.push('\n');
        return rendered;
    }
    let full: String = segments
        .iter()
        .map(|turn| {
            let mut line = render_turn_line(turn);
            line.push('\n');
            line
        })
        .collect();
    if full.chars().count() <= max_context_chars {
        return full;
    }
    let indices = if scored.is_empty() {
        (0..segments.len().min(TAPE_ASK_MAX_WINDOWS)).collect()
    } else {
        select_budgeted_turn_indices(segments, scored, TAPE_ASK_MAX_WINDOWS, max_context_chars)
    };
    let mut rendered = String::new();
    let mut previous: Option<usize> = None;
    for index in &indices {
        if previous.is_some_and(|last| *index > last + 1) {
            rendered.push_str("...\n");
        }
        rendered.push_str(&render_turn_line(&segments[*index]));
        rendered.push('\n');
        previous = Some(*index);
    }
    truncate_chars(&rendered, max_context_chars).to_owned()
}

/// Tape-grounded Ask prompt for one capture (ADR-0113 §4): title/date +
/// capped summary/body header, the budgeted transcript, the last 2 prior
/// session turns, and the question. `included_anchors` carries the top
/// matched anchors (empty when nothing scored — honesty rule).
#[allow(clippy::too_many_arguments)]
pub fn build_tape_ask_prompt(
    question: &str,
    title: &str,
    date: Option<&str>,
    summary: &str,
    body: &str,
    transcript: Option<&str>,
    segments: &[AttributedSegment],
    turns: &[TapeAskTurn],
    max_context_chars: usize,
) -> TapeAskPrompt {
    let title = title.trim();
    let summary = summary.trim();
    let body = body.trim();
    let date = date.map(str::trim).filter(|value| !value.is_empty());
    let turns = &turns[turns.len().saturating_sub(TAPE_ASK_MAX_PRIOR_TURNS)..];
    let tokens = content_tokens(question);
    let marker_ms = crate::tape_markers::parse_body_marker_timestamps_ms(body);
    let scored = scored_turns(question, &tokens, &marker_ms, segments);
    let anchors = top_matched_anchors(segments, &scored);

    let mut user_prompt = String::new();
    if title.is_empty() {
        user_prompt.push_str("Tape: Tape recording\n");
    } else {
        user_prompt.push_str(&format!("Tape: {title}\n"));
    }
    if let Some(date) = date {
        user_prompt.push_str(&format!("Date: {date}\n"));
    }
    let mut header = String::new();
    if !summary.is_empty() {
        header.push_str(summary);
        header.push('\n');
    }
    if !body.is_empty() {
        header.push_str(body);
        header.push('\n');
    }
    user_prompt.push_str(truncate_chars(&header, TAPE_ASK_HEADER_CHAR_CAP));
    let transcript = render_transcript_section(transcript, segments, &scored, max_context_chars);
    if !transcript.is_empty() {
        user_prompt.push_str("Transcript:\n");
        user_prompt.push_str(&transcript);
    }
    if !turns.is_empty() {
        user_prompt.push_str("\nPrevious turns (oldest first):\n");
        for turn in turns {
            let question_text =
                truncate_chars(turn.question.trim(), TAPE_ASK_PRIOR_QUESTION_CHAR_CAP);
            let answer_text = truncate_chars(turn.answer.trim(), TAPE_ASK_PRIOR_ANSWER_CHAR_CAP);
            user_prompt.push_str(&format!("Q: {question_text}\nA: {answer_text}\n"));
        }
    }
    user_prompt.push_str(&format!("\nQuestion: {}\nAnswer:", question.trim()));
    TapeAskPrompt {
        system_prompt: TAPE_ASK_SYSTEM_PROMPT.to_owned(),
        user_prompt,
        included_anchors: anchors,
    }
}

/// Inline `[MM:SS]` / `[H:MM:SS]` tape citations of one Ask reply
/// (ADR-0113 §5): unique, in first-appearance order, with `SS < 60` and
/// `MM < 60`. `[1]`, `[T2]`, and out-of-range stamps like `[99:99]` are
/// ignored.
pub fn extract_cited_timestamps_ms(reply: &str) -> Vec<u64> {
    let bytes = reply.as_bytes();
    let mut timestamps: Vec<u64> = Vec::new();
    let mut cursor = 0;
    while cursor < bytes.len() {
        if bytes[cursor] != b'[' {
            cursor += 1;
            continue;
        }
        let mut end = cursor + 1;
        while end < bytes.len() && bytes[end] != b']' {
            end += 1;
        }
        if end < bytes.len() {
            let content = &reply[cursor + 1..end];
            if let Some(ms) = parse_cited_timestamp(content).filter(|ms| !timestamps.contains(ms)) {
                timestamps.push(ms);
            }
            cursor = end + 1;
        } else {
            cursor += 1;
        }
    }
    timestamps
}

/// Parse one bracket content as `[MM:SS]` or `[H:MM:SS]` (ASCII digits
/// and colons only); reject out-of-range minutes/seconds.
fn parse_cited_timestamp(content: &str) -> Option<u64> {
    if content.is_empty()
        || !content
            .bytes()
            .all(|byte| byte.is_ascii_digit() || byte == b':')
    {
        return None;
    }
    let parts: Vec<&str> = content.split(':').collect();
    match parts.as_slice() {
        [minutes, seconds] => {
            if !matches!(minutes.len(), 1..=2) || seconds.len() != 2 {
                return None;
            }
            let minutes = parse_stamp_unit(minutes, 2)?;
            let seconds = parse_stamp_unit(seconds, 2)?;
            if minutes >= 60 || seconds >= 60 {
                return None;
            }
            Some((minutes * 60 + seconds) * 1_000)
        }
        [hours, minutes, seconds] => {
            if !matches!(hours.len(), 1..=3) || minutes.len() != 2 || seconds.len() != 2 {
                return None;
            }
            let hours = parse_stamp_unit(hours, 3)?;
            let minutes = parse_stamp_unit(minutes, 2)?;
            let seconds = parse_stamp_unit(seconds, 2)?;
            if minutes >= 60 || seconds >= 60 {
                return None;
            }
            Some(((hours * 60 + minutes) * 60 + seconds) * 1_000)
        }
        _ => None,
    }
}

fn parse_stamp_unit(raw: &str, max_digits: usize) -> Option<u64> {
    if raw.is_empty() || raw.len() > max_digits || !raw.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    raw.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn turn(seq: u32, start_ms: u64, speaker: &str, text: &str) -> AttributedSegment {
        AttributedSegment {
            seq,
            start_ms,
            end_ms: start_ms + 5_000,
            cluster_id: seq,
            speaker_profile_id: None,
            speaker_label: speaker.to_owned(),
            text: text.to_owned(),
        }
    }

    /// ADR-0113 test 1: a 20-turn tape whose answer lands late — the
    /// excerpt anchors the late turn, keeps its ±1 window, and never
    /// claims the opening turns.
    #[test]
    fn twenty_turn_excerpt_finds_the_late_answer() {
        let mut segments: Vec<AttributedSegment> = Vec::new();
        for index in 0..20_u32 {
            let speaker = if index % 2 == 0 {
                "Speaker 1"
            } else {
                "Speaker 2"
            };
            let text = if index == 18 {
                "Launch budget is final.".to_owned()
            } else {
                format!("Filler talk {index}.")
            };
            segments.push(turn(index, u64::from(index) * 30_000, speaker, &text));
        }
        let excerpt = select_tape_excerpt_for_ask(
            "What did we agree about the launch budget?",
            "Team sync.",
            "",
            None,
            &segments,
            1_200,
        );
        // Turn 18 (18 % 2 == 0) starts at 540 s = [09:00], Speaker 1.
        assert_eq!(excerpt.best_timestamp_ms, Some(540_000));
        assert_eq!(excerpt.best_speaker.as_deref(), Some("Speaker 1"));
        assert_eq!(excerpt.matched_anchors.len(), 1);
        assert_eq!(excerpt.matched_anchors[0].start_ms, 540_000);
        assert!(
            excerpt
                .text
                .contains("[09:00] Speaker 1: Launch budget is final.")
        );
        // ±1 window keeps turns 17 and 19; the opening turn is excluded.
        assert!(excerpt.text.contains("[08:30]"));
        assert!(excerpt.text.contains("[09:30]"));
        assert!(!excerpt.text.contains("[00:00]"));
        assert!(excerpt.text.contains("Team sync."));
        assert!(excerpt.text.contains("Relevant turns:"));
    }

    /// ADR-0113 test 2: the named-speaker turn outranks a plain topic
    /// match (+6 speaker+content beats +3+3 content), and the near
    /// duplicate anchor is deduplicated within 2,000 ms.
    #[test]
    fn speaker_and_topic_boost_ranks_the_named_turn() {
        let segments = vec![
            turn(0, 0, "Anna", "Garden plan approved."),
            turn(1, 1_000, "Bob", "The garden plan needs work."),
        ];
        let excerpt = select_tape_excerpt_for_ask(
            "What did Anna say about the garden plan?",
            "",
            "",
            None,
            &segments,
            1_200,
        );
        // Anna's turn: garden+plan (+6) + speaker match with content (+6).
        assert_eq!(excerpt.best_timestamp_ms, Some(0));
        assert_eq!(excerpt.best_speaker.as_deref(), Some("Anna"));
        // Bob's turn scores lower and sits within 2,000 ms of Anna's:
        // one anchor only (dedup), but both turns render in the ±1 window.
        assert_eq!(excerpt.matched_anchors.len(), 1);
        assert_eq!(excerpt.matched_anchors[0].speaker_label, "Anna");
        assert!(excerpt.text.contains("[00:00] Anna: Garden plan approved."));
        assert!(
            excerpt
                .text
                .contains("[00:01] Bob: The garden plan needs work.")
        );
    }

    /// ADR-0113 test 3: the honesty rule — an unmatched question and an
    /// empty tape never fabricate a seek anchor; truncation stays
    /// UTF-8 safe.
    #[test]
    fn zero_match_and_empty_segments_stay_honest() {
        let segments = vec![
            turn(0, 0, "Speaker 1", "Alpha beta gamma."),
            turn(1, 30_000, "Speaker 1", "Alpha beta gamma."),
            turn(2, 60_000, "Speaker 1", "Alpha beta gamma."),
            turn(3, 90_000, "Speaker 1", "Alpha beta gamma."),
        ];
        let excerpt = select_tape_excerpt_for_ask(
            "quantum flux capacitor",
            "Team sync.",
            "",
            None,
            &segments,
            1_200,
        );
        assert_eq!(excerpt.best_timestamp_ms, None);
        assert_eq!(excerpt.best_speaker, None);
        assert!(excerpt.matched_anchors.is_empty());
        // Summary plus the leading turns only (3 of 4), no "Relevant".
        assert!(excerpt.text.contains("Team sync."));
        assert!(
            excerpt
                .text
                .contains("[00:00] Speaker 1: Alpha beta gamma.")
        );
        assert!(!excerpt.text.contains("[01:30]"));
        assert!(!excerpt.text.contains("Relevant turns"));

        // Empty segments: truncated summary + body, no anchors.
        let empty = select_tape_excerpt_for_ask("q", "Summary", "Body", None, &[], 1_200);
        assert_eq!(empty.text, "Summary\n\nBody");
        assert_eq!(empty.best_timestamp_ms, None);
        assert_eq!(empty.best_speaker, None);
        assert!(empty.matched_anchors.is_empty());

        // UTF-8 safety: a 5-char budget never splits a multi-byte char.
        let unicode = select_tape_excerpt_for_ask("q", "日本語のメモ", "", None, &[], 5);
        assert_eq!(unicode.text, "日本語のメ");
        assert_eq!(unicode.text.chars().count(), 5);
    }

    /// ADR-0113 test 4: the prompt keeps the full verbatim transcript
    /// when it fits, drops to ≤6 windows with `...` between disjoint
    /// windows when it does not, and always appends only the last 2
    /// prior turns plus the question.
    #[test]
    fn prompt_fits_verbatim_or_windows_with_two_prior_turns() {
        // Short tape: everything fits the budget.
        let short = vec![
            turn(0, 0, "Robert", "Launch budget approved."),
            turn(1, 30_000, "Speaker 2", "Next steps follow."),
        ];
        let prompt = build_tape_ask_prompt(
            "What did Robert say about the launch budget?",
            "Team tape",
            Some("2026-12-30"),
            "Budget sync.",
            "",
            None,
            &short,
            &[
                TapeAskTurn {
                    question: "q1".into(),
                    answer: "a1".into(),
                },
                TapeAskTurn {
                    question: "q2".into(),
                    answer: "a2".into(),
                },
                TapeAskTurn {
                    question: "q3".into(),
                    answer: "a3".into(),
                },
            ],
            4_000,
        );
        assert_eq!(prompt.system_prompt, TAPE_ASK_SYSTEM_PROMPT);
        assert!(prompt.user_prompt.contains("Tape: Team tape"));
        assert!(prompt.user_prompt.contains("Date: 2026-12-30"));
        assert!(
            prompt
                .user_prompt
                .contains("[00:00] Robert: Launch budget approved.")
        );
        assert!(
            prompt
                .user_prompt
                .contains("[00:30] Speaker 2: Next steps follow.")
        );
        assert!(!prompt.user_prompt.contains("..."));
        assert_eq!(prompt.included_anchors.len(), 1);
        assert_eq!(prompt.included_anchors[0].speaker_label, "Robert");
        // Only the last 2 prior turns survive.
        assert!(!prompt.user_prompt.contains("Q: q1"));
        assert!(prompt.user_prompt.contains("Q: q2"));
        assert!(prompt.user_prompt.contains("Q: q3"));
        assert!(prompt.user_prompt.contains("Question: What did Robert say"));
        assert!(prompt.user_prompt.ends_with("Answer:"));

        // Long tape over budget: windows only, `...` between them.
        let mut long: Vec<AttributedSegment> = Vec::new();
        for index in 0..30_u32 {
            let speaker = if index == 20 { "Robert" } else { "Speaker 1" };
            let text = match index {
                5 => "Launch plan draft.".to_owned(),
                20 => "Launch budget approved.".to_owned(),
                _ => format!("Long filler turn {index} with extra words."),
            };
            long.push(turn(index, u64::from(index) * 30_000, speaker, &text));
        }
        let long_prompt = build_tape_ask_prompt(
            "What did Robert say about the launch budget?",
            "Team tape",
            None,
            "",
            "",
            None,
            &long,
            &[],
            600,
        );
        assert!(
            long_prompt
                .user_prompt
                .contains("[02:30] Speaker 1: Launch plan draft.")
        );
        assert!(
            long_prompt
                .user_prompt
                .contains("[10:00] Robert: Launch budget approved.")
        );
        assert!(long_prompt.user_prompt.contains("..."));
        // The middle of the tape is outside the selected windows.
        assert!(!long_prompt.user_prompt.contains("[07:30]"));
        // Both matched turns anchor (launch-only turn 5 + Robert's turn
        // 20, far apart beyond the 2,000 ms dedup window).
        assert_eq!(long_prompt.included_anchors.len(), 2);
        assert_eq!(long_prompt.included_anchors[0].speaker_label, "Robert");
        assert_eq!(long_prompt.included_anchors[1].speaker_label, "Speaker 1");
    }

    /// ADR-0113 test 5: the citation parser — unique, first-appearance
    /// order, invalid stamps (`[99:99]`, `[1]`, `[T2]`, `[00:60]`) never
    /// enter the list.
    #[test]
    fn timestamp_parser_edges() {
        assert_eq!(
            extract_cited_timestamps_ms(
                "[12:34] [1:02:03] [99:99] [1] [T2] [12:34] [00:60] [05:09]"
            ),
            vec![754_000, 3_723_000, 309_000]
        );
        // Reject aspect ratios and malformed digit widths.
        assert_eq!(
            extract_cited_timestamps_ms("[16:9] [4:3] [1:2:3] [00:29] [5:09] [1:02:03]"),
            vec![29_000, 309_000, 3_723_000]
        );
        assert!(extract_cited_timestamps_ms("no citations here").is_empty());
        assert!(extract_cited_timestamps_ms("[unclosed").is_empty());
        // First-appearance order wins over numeric order.
        assert_eq!(
            extract_cited_timestamps_ms("[05:00] then [01:00]"),
            vec![300_000, 60_000]
        );
    }

    #[test]
    fn non_diarized_tape_preserves_transcript() {
        let excerpt = select_tape_excerpt_for_ask(
            "What about the invoice?",
            "Sync summary.",
            "Sync summary.",
            Some("Invoice #42 is due Friday."),
            &[],
            500,
        );
        assert_eq!(excerpt.text, "Sync summary.\n\nInvoice #42 is due Friday.");
        assert_eq!(excerpt.best_timestamp_ms, None);
        assert_eq!(excerpt.best_speaker, None);
        assert!(excerpt.matched_anchors.is_empty());

        let prompt = build_tape_ask_prompt(
            "What about the invoice?",
            "Billing call",
            Some("2026-12-30"),
            "Sync summary.",
            "",
            Some("Invoice #42 is due Friday."),
            &[],
            &[],
            500,
        );
        assert!(
            prompt
                .user_prompt
                .contains("Transcript:\nInvoice #42 is due Friday.\n")
        );
        assert!(prompt.included_anchors.is_empty());
    }

    #[test]
    fn priority_first_packing_keeps_highest_scoring_late_turn() {
        let mut segments = Vec::new();
        for index in 0..30_u32 {
            let text = match index {
                1 => "alpha filler".to_owned(),
                6 => "alpha notes".to_owned(),
                28 => "alpha beta gamma final launch".to_owned(),
                _ => format!("plain filler sentence {index}"),
            };
            segments.push(turn(index, u64::from(index) * 30_000, "Speaker 1", &text));
        }
        // 28 * 30s = 840s = [14:00]
        let excerpt = select_tape_excerpt_for_ask(
            "alpha beta gamma final launch",
            "Long tape.",
            "",
            None,
            &segments,
            180,
        );
        assert!(
            excerpt
                .text
                .contains("[14:00] Speaker 1: alpha beta gamma final launch"),
            "expected late high-scoring turn to survive tight budget, got:\n{}",
            excerpt.text
        );
        assert_eq!(excerpt.best_timestamp_ms, Some(840_000));
    }

    #[test]
    fn adjacent_gap_two_turns_both_survive_and_merge() {
        let mut segments = Vec::new();
        for index in 0..12_u32 {
            let text = match index {
                5 => "roadmap deadline alpha".to_owned(),
                7 => "roadmap deadline beta".to_owned(),
                _ => format!("filler {index}"),
            };
            segments.push(turn(index, u64::from(index) * 10_000, "Speaker 1", &text));
        }
        let tokens = content_tokens("roadmap deadline");
        let scored = scored_turns("roadmap deadline", &tokens, &[], &segments);
        let indices = select_budgeted_turn_indices(&segments, &scored, 3, 2_000);
        assert_eq!(indices, vec![4, 5, 6, 7, 8]);
    }

    #[test]
    fn single_window_drops_long_neighbor_so_match_survives() {
        let filler = "word ".repeat(70); // ~350 chars
        let segments = vec![
            turn(0, 0, "Speaker 1", &filler),
            turn(1, 30_000, "Speaker 2", "Exact launch date is June 5."),
            turn(2, 60_000, "Speaker 1", "Closing remark."),
        ];
        let excerpt =
            select_tape_excerpt_for_ask("Exact launch date", "", "", None, &segments, 200);
        assert!(
            excerpt
                .text
                .contains("[00:30] Speaker 2: Exact launch date is June 5."),
            "matched turn should survive without neighbor overflow, got:\n{}",
            excerpt.text
        );
    }

    #[test]
    fn marker_salience_breaks_ties_without_fabricating_matches() {
        let segments = vec![
            turn(0, 10_000, "Speaker 1", "Budget needs review."),
            turn(1, 120_000, "Speaker 2", "Budget needs review."),
        ];
        let excerpt =
            select_tape_excerpt_for_ask("budget review", "", "[02:05]", None, &segments, 1_200);
        assert_eq!(excerpt.best_timestamp_ms, Some(120_000));
        assert_eq!(excerpt.best_speaker.as_deref(), Some("Speaker 2"));

        // Unrelated query stays unanchored even inside a marked window.
        let miss = select_tape_excerpt_for_ask(
            "quantum flux capacitor",
            "",
            "[02:05]",
            None,
            &segments,
            1_200,
        );
        assert_eq!(miss.best_timestamp_ms, None);
        assert_eq!(miss.best_speaker, None);
    }

    #[test]
    fn speaker_boost_handles_you_and_numbered_speakers() {
        let segments = vec![
            turn(0, 0, "Speaker 1", "I will check the ticket."),
            turn(1, 10_000, "Speaker 2", "I will check the ticket."),
            turn(2, 20_000, "You", "Send the invoice tomorrow."),
        ];
        let you_excerpt =
            select_tape_excerpt_for_ask("What did I promise?", "", "", None, &segments, 1_200);
        assert_eq!(you_excerpt.best_speaker.as_deref(), Some("You"));
        assert_eq!(you_excerpt.best_timestamp_ms, Some(20_000));

        let sp2_excerpt =
            select_tape_excerpt_for_ask("What did Speaker 2 say?", "", "", None, &segments, 1_200);
        assert_eq!(sp2_excerpt.best_speaker.as_deref(), Some("Speaker 2"));
        assert_eq!(sp2_excerpt.best_timestamp_ms, Some(10_000));
    }
}
