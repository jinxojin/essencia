//! Meeting/Tape Mode (ADR-0111, Tape Mode slice 1): pure Map-Reduce over
//! a long transcript, timestamp formatting, the tape-kind classifier
//! input shaping, marker emphasis, and the deterministic fallback.
//!
//! A meeting recording is far longer than one prompt's context window, so
//! the transcript is split into chunks, each chunk is condensed by the Map
//! stage ([`crate::prompt::tape_map_prompt`]), and the notes are merged by
//! the Reduce stage ([`crate::prompt::tape_reduce_prompt`]). Everything
//! here is pure: no backend calls, no disk. The orchestration lives in
//! [`crate::pipeline::process_capture_with_hooks`].
//!
//! Hard invariants (ADR-0111 §3, Tape Mode slice 1):
//! - the user's `[MM:SS]` body markers are never overwritten by the
//!   transcript — the transcript travels in its own field,
//! - the canonical `tape` tag always survives tag normalization (the
//!   legacy `meeting` spelling stays read-compatible via [`is_tape_tag`]),
//! - a failed or cancelled run keeps the *full* transcript plus markers
//!   rather than dropping either.

mod chunking;
mod parsing;

pub use chunking::*;
pub use parsing::*;

use serde::Deserialize;

#[cfg(test)]
mod tests;

/// Above this transcript length a capture is processed with Map-Reduce
/// instead of one Stage 2 pass: a single prompt cannot hold a meeting.
pub const TAPE_SINGLE_PASS_CHARS: usize = 2400;
/// Characters of overlap carried between transcript chunks so a sentence
/// cut at a chunk edge is still summarized with its context.
pub const TAPE_CHUNK_OVERLAP_CHARS: usize = 300;
/// Audio longer than this is transcribed chunk-by-chunk through the
/// whisper facade instead of one whole-file decode.
pub const TAPE_LONG_AUDIO_THRESHOLD_MS: u64 = 45_000;
/// Canonical tag that marks a Tape/Meeting Mode capture (Tape Mode slice
/// 1). Always present after Reduce — the only tag normalization exception
/// in the crate, written at index 0 by [`tape_tags`].
pub const TAPE_TAG: &str = "tape";
/// Legacy spelling of the Tape Mode invariant tag (Phase 1 shipped
/// `meeting`). Kept exported for read-compat helpers and tests: new
/// captures always carry [`TAPE_TAG`]; [`is_tape_tag`] matches both.
pub const LEGACY_MEETING_TAG: &str = "meeting";
/// Re-stamp a transcript block at least this often, even when no silence
/// was skipped, so a reader can always locate a moment in the recording.
pub const TAPE_TIMESTAMP_INTERVAL_MS: u64 = 50_000;
/// Longest owner/action overlap considered when stitching two chunks.
const STITCH_MAX_WORDS: usize = 14;
/// Shortest owner/action overlap accepted when stitching two chunks — a
/// single shared word is usually coincidence, not a repeated phrase.
const STITCH_MIN_WORDS: usize = 2;
/// Shortest owner/action overlap accepted in fuzzy (skip-tail) mode.
const STITCH_MIN_WORDS_FUZZY: usize = 4;
/// Total character budget for the classifier excerpt (trimmed, marker-
/// agnostic); above it the excerpt is head + ellipsis + midpoint tail.
const CLASSIFIER_EXCERPT_CHARS: usize = 1800;
/// Head size of an over-budget classifier excerpt.
const CLASSIFIER_HEAD_CHARS: usize = 1200;
/// Midpoint tail size of an over-budget classifier excerpt.
const CLASSIFIER_TAIL_CHARS: usize = 600;
/// A user marker matches a chunk when the chunk's first stamp starts at
/// most this far after the marker moment (±15 s covers stamp rounding and
/// marker placement just inside a chunk edge).
pub const MARKER_CHUNK_TOLERANCE_MS: u64 = 15_000;

/// True when `tag` identifies a Tape/Meeting Mode capture: a
/// case-insensitive match on the canonical `tape` or the legacy `meeting`
/// spelling (Tape Mode slice 1 read-compat).
pub fn is_tape_tag(tag: &str) -> bool {
    tag.eq_ignore_ascii_case(TAPE_TAG) || tag.eq_ignore_ascii_case(LEGACY_MEETING_TAG)
}

/// What the tape classifier judged the recording to be (Tape Mode slice
/// 1). Drives the Map/Reduce prompt variant and the summary heading; the
/// classifier is fail-open, so [`TapeKind::General`] doubles as the
/// honest "unknown" default.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum TapeKind {
    /// People coordinating, deciding, or assigning work.
    Meeting,
    /// One speaker teaching, explaining, or presenting material.
    Lecture,
    /// Question-and-answer between an asker and a responder.
    Interview,
    /// Anything else — the fail-open default.
    #[default]
    General,
}

impl TapeKind {
    /// The lowercase wire label used by the classifier JSON contract.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Meeting => "meeting",
            Self::Lecture => "lecture",
            Self::Interview => "interview",
            Self::General => "general",
        }
    }
}

/// Parses one classifier `kind` value: case-insensitive match on the four
/// known labels, [`TapeKind::General`] for anything else (fail-open).
pub fn parse_tape_kind(raw: &str) -> TapeKind {
    match raw.trim().to_lowercase().as_str() {
        "meeting" => TapeKind::Meeting,
        "lecture" => TapeKind::Lecture,
        "interview" => TapeKind::Interview,
        _ => TapeKind::General,
    }
}

/// Parses the user's `Default tape type` setting (`"auto"` / `"meeting"` /
/// `"lecture"` / `"interview"` / `"general"`). Returns `None` for `"auto"` or
/// any unknown/blank value so the classifier runs automatically.
pub fn parse_tape_kind_preference(raw: &str) -> Option<TapeKind> {
    match raw.trim().to_lowercase().as_str() {
        "meeting" => Some(TapeKind::Meeting),
        "lecture" => Some(TapeKind::Lecture),
        "interview" => Some(TapeKind::Interview),
        "general" => Some(TapeKind::General),
        _ => None,
    }
}

/// The classifier JSON reply shape: one `kind` word.
#[derive(Deserialize)]
struct TapeClassifyReply {
    kind: String,
}

fn strip_markdown_fence(raw: &str) -> &str {
    let trimmed = raw.trim();
    if let Some(after_open) = trimmed.strip_prefix("```") {
        let body = after_open
            .find('\n')
            .map(|idx| &after_open[idx + 1..])
            .unwrap_or(after_open);
        body.trim_end().strip_suffix("```").unwrap_or(body).trim()
    } else {
        trimmed
    }
}

fn parse_bare_tape_kind(raw: &str) -> Option<TapeKind> {
    const PUNCT: &[char] = &['"', '\'', '`', '.', ',', ':', ';'];
    let stripped = strip_markdown_fence(raw).trim().trim_matches(PUNCT).trim();
    let lower = stripped.to_lowercase();
    let candidate = if let Some(rest) = lower.strip_prefix("kind") {
        let after_ws = rest.trim_start();
        if let Some(val) = after_ws
            .strip_prefix(':')
            .or_else(|| after_ws.strip_prefix('='))
        {
            val.trim().trim_matches(PUNCT).trim()
        } else {
            lower.as_str()
        }
    } else {
        lower.as_str()
    };
    match candidate {
        "meeting" => Some(TapeKind::Meeting),
        "lecture" => Some(TapeKind::Lecture),
        "interview" => Some(TapeKind::Interview),
        "general" => Some(TapeKind::General),
        _ => None,
    }
}

/// Parses one raw classifier reply into a [`TapeKind`]: accepts strict
/// `{"kind": "..."}` JSON first, then falls back to bare-word replies
/// (e.g., `"interview"`, ``"`lecture`"``, `"kind: general"`) emitted by
/// grammar-less engines like Gemma 4 E2B. Returns `None` for anything else.
pub fn parse_tape_kind_reply(raw: &str) -> Option<TapeKind> {
    if let Some(parsed) = crate::extraction::extract_json_object(raw)
        .and_then(|json| serde_json::from_str::<TapeClassifyReply>(json).ok())
    {
        return Some(parse_tape_kind(&parsed.kind));
    }
    parse_bare_tape_kind(raw)
}

const CONTENT_TOKEN_STOPWORDS: &[&str] = &[
    "the", "a", "an", "to", "of", "in", "on", "for", "is", "are", "was", "were", "be", "and", "or",
    "that", "this", "with", "from", "by", "as", "at", "it", "its", "will", "should", "can",
    "could", "would", "has", "have", "had",
];

/// Normalized exact-dedup key: lowercased alphanumeric words joined by single space.
pub(super) fn normalize_for_dedup(s: &str) -> String {
    s.trim()
        .to_lowercase()
        .chars()
        .filter(|c| c.is_alphanumeric() || c.is_whitespace())
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

/// Lowercased alphanumeric content tokens (`len >= 2`, stopwords removed)
/// for soft near-duplicate suppression across summary sections (Guard B).
pub(super) fn content_tokens(text: &str) -> std::collections::HashSet<String> {
    text.to_lowercase()
        .split(|c: char| !c.is_alphanumeric())
        .filter(|tok| tok.chars().count() >= 2 && !CONTENT_TOKEN_STOPWORDS.contains(tok))
        .map(str::to_owned)
        .collect()
}

/// Drops every inline `[MM:SS]` / `[H:MM:SS]` timestamp stamp (digits and
/// colons inside brackets) so classifier shaping sees prose, not stamps.
/// Non-timestamp brackets ("[BLANK_AUDIO]") are kept.
pub(super) fn strip_inline_timestamps(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(open) = rest.find('[') {
        out.push_str(&rest[..open]);
        let after = &rest[open + 1..];
        let run: String = after
            .chars()
            .take_while(|c| c.is_ascii_digit() || *c == ':')
            .collect();
        let tail = &after[run.len()..];
        if !run.is_empty() && run.contains(':') && tail.starts_with(']') {
            // A timestamp stamp: drop it, keep one separating space.
            out.push(' ');
            rest = &tail[1..];
        } else {
            out.push('[');
            rest = after;
        }
    }
    out.push_str(rest);
    out
}
