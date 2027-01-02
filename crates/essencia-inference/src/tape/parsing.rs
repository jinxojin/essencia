//! Map-Reduce JSON parsing, summary assembly, deduplication, and task sanitization.

use serde::Deserialize;

use crate::extraction::{ExtractedTaskCandidate, InferenceError};
use crate::postprocess::normalize_extraction_tags;

use super::*;

/// Deserializes a JSON string, array of strings, or `null` into a `String`.
/// Accepts: null → "", string as-is, or array of strings joined with " ".
fn deserialize_null_string<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: serde::Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum StringOrVec {
        Null(()),
        String(String),
        Vec(Vec<String>),
    }
    match StringOrVec::deserialize(deserializer)? {
        StringOrVec::Null(_) => Ok(String::new()),
        StringOrVec::String(s) => Ok(s),
        StringOrVec::Vec(v) => Ok(v.join(" ")),
    }
}

/// Deserializes a JSON array of strings or bare string into `Vec<String>`.
/// Accepts: null → [], bare string → vec with that string (if non-empty),
/// array items that may be string, null (dropped), or object carrying
/// "text"/"point"/"item"/"summary"/"title".
fn deserialize_null_string_vec<'de, D>(deserializer: D) -> Result<Vec<String>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum StringVecOrItem {
        Null(()),
        String(String),
        Vec(Vec<serde_json::Value>),
    }

    match StringVecOrItem::deserialize(deserializer)? {
        StringVecOrItem::Null(_) => Ok(Vec::new()),
        StringVecOrItem::String(s) => {
            let trimmed = s.trim();
            if trimmed.is_empty()
                || trimmed.eq_ignore_ascii_case("none")
                || trimmed.eq_ignore_ascii_case("n/a")
            {
                Ok(Vec::new())
            } else {
                Ok(vec![trimmed.to_owned()])
            }
        }
        StringVecOrItem::Vec(items) => {
            let mut out = Vec::new();
            for item in items {
                match item {
                    serde_json::Value::String(s) => {
                        let trimmed = s.trim();
                        if !trimmed.is_empty()
                            && !trimmed.eq_ignore_ascii_case("none")
                            && !trimmed.eq_ignore_ascii_case("n/a")
                        {
                            out.push(trimmed.to_owned());
                        }
                    }
                    serde_json::Value::Null => {} // Drop nulls
                    serde_json::Value::Object(map) => {
                        // Try keys in order: text, point, item, summary, title
                        if let Some(s) = ["text", "point", "item", "summary", "title"]
                            .iter()
                            .find_map(|key| map.get(*key).and_then(|v| v.as_str()))
                        {
                            let trimmed = s.trim();
                            if !trimmed.is_empty()
                                && !trimmed.eq_ignore_ascii_case("none")
                                && !trimmed.eq_ignore_ascii_case("n/a")
                            {
                                out.push(trimmed.to_owned());
                            }
                        }
                    }
                    _ => {} // Drop other types
                }
            }
            Ok(out)
        }
    }
}

/// Deserializes Tape Map/Reduce tasks tolerantly for grammar-less engines
/// (LiteRT-LM / Gemma / Custom Endpoints): accepts `null` → empty, bare
/// strings, or objects with extra unknown keys (`owner`, `assignee`,
/// `priority`, …). When an `owner` string is present and not already
/// prefixed onto `title`, formats `"{owner}: {title}"`.
fn deserialize_tape_tasks<'de, D>(deserializer: D) -> Result<Vec<ExtractedTaskCandidate>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let raw: Option<Vec<serde_json::Value>> = Option::deserialize(deserializer)?;
    let Some(items) = raw else {
        return Ok(Vec::new());
    };
    let mut out = Vec::new();
    for item in items {
        match item {
            serde_json::Value::String(s) => {
                let title = s.trim();
                if !title.is_empty() {
                    out.push(ExtractedTaskCandidate {
                        title: title.to_owned(),
                        due_text: None,
                    });
                }
            }
            serde_json::Value::Object(map) => {
                let raw_title = ["title", "task", "action"]
                    .iter()
                    .find_map(|key| map.get(*key).and_then(|v| v.as_str()))
                    .map(str::trim)
                    .unwrap_or("");
                if raw_title.is_empty() {
                    continue;
                }
                let owner = map
                    .get("owner")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                let title = match owner {
                    Some(owner) => {
                        let prefix = format!("{owner}:");
                        if raw_title
                            .get(..prefix.len())
                            .is_some_and(|head| head.eq_ignore_ascii_case(&prefix))
                        {
                            raw_title.to_owned()
                        } else {
                            format!("{owner}: {raw_title}")
                        }
                    }
                    None => raw_title.to_owned(),
                };
                let due_text = ["due_text", "due"]
                    .iter()
                    .find_map(|key| map.get(*key).and_then(|v| v.as_str()))
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                out.push(ExtractedTaskCandidate { title, due_text });
            }
            _ => {}
        }
    }
    Ok(out)
}

/// One Map stage result: the condensed notes for a single chunk.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct MeetingMapNotes {
    /// What this chunk covered.
    #[serde(deserialize_with = "deserialize_null_string")]
    pub summary: String,
    /// Unified key points for this chunk (concrete choices in a meeting,
    /// key concepts in a lecture, …). `decisions` is accepted as a legacy
    /// alias so pre-slice replies still parse.
    #[serde(alias = "decisions", deserialize_with = "deserialize_null_string_vec")]
    pub key_points: Vec<String>,
    /// Unresolved questions, blockers, and follow-ups.
    #[serde(deserialize_with = "deserialize_null_string_vec")]
    pub open_items: Vec<String>,
    /// Explicit personal actions named in this chunk.
    #[serde(deserialize_with = "deserialize_tape_tasks")]
    pub tasks: Vec<ExtractedTaskCandidate>,
}

/// Strips trailing commas from JSON outside quoted strings. Removes commas
/// that immediately precede } or ] while tracking quote state to avoid
/// removing commas inside strings.
fn strip_trailing_commas(json: &str) -> String {
    let mut result = String::with_capacity(json.len());
    let mut in_string = false;
    let mut escape_next = false;
    let mut chars = json.chars().peekable();

    while let Some(ch) = chars.next() {
        if escape_next {
            result.push(ch);
            escape_next = false;
            continue;
        }

        match ch {
            '\\' if in_string => {
                escape_next = true;
                result.push(ch);
            }
            '"' => {
                in_string = !in_string;
                result.push(ch);
            }
            ',' if !in_string => {
                // Check if next non-whitespace char is } or ]
                let mut peek = chars.clone();
                let mut found_comma = false;
                while let Some(&next) = peek.peek() {
                    if next.is_whitespace() {
                        peek.next();
                    } else {
                        found_comma = matches!(next, '}' | ']');
                        break;
                    }
                }
                if !found_comma {
                    result.push(ch);
                }
            }
            _ => result.push(ch),
        }
    }

    result
}

/// Fallback repair for grammar-less engines (Gemma 4 E2B / LiteRT-LM)
/// that emit unquoted bare identifiers inside JSON arrays such as
/// `"tags": [attendance, health, student support]`. Only called when
/// standard JSON parsing (after `strip_trailing_commas`) fails.
fn repair_unquoted_array_items(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut in_string = false;
    let mut escaped = false;
    let bytes = input.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let ch = input[i..].chars().next().unwrap();
        let ch_len = ch.len_utf8();
        if in_string {
            out.push(ch);
            if escaped {
                escaped = false;
            } else if ch == '\\' {
                escaped = true;
            } else if ch == '"' {
                in_string = false;
            }
            i += ch_len;
            continue;
        }
        if ch == '"' {
            in_string = true;
            out.push(ch);
            i += ch_len;
            continue;
        }
        if ch != '[' {
            out.push(ch);
            i += ch_len;
            continue;
        }
        // Scan forward for the matching closing `]`.
        let inner_start = i + 1;
        let mut j = inner_start;
        let mut bracket_depth = 1usize;
        let mut brace_depth = 0usize;
        let mut arr_in_str = false;
        let mut arr_esc = false;
        let mut commas = Vec::new();
        let mut close_pos = None;
        while j < bytes.len() {
            let c = input[j..].chars().next().unwrap();
            let c_len = c.len_utf8();
            if arr_in_str {
                if arr_esc {
                    arr_esc = false;
                } else if c == '\\' {
                    arr_esc = true;
                } else if c == '"' {
                    arr_in_str = false;
                }
            } else {
                match c {
                    '"' => arr_in_str = true,
                    '{' => brace_depth += 1,
                    '}' => brace_depth = brace_depth.saturating_sub(1),
                    '[' => bracket_depth += 1,
                    ']' => {
                        bracket_depth -= 1;
                        if bracket_depth == 0 {
                            close_pos = Some(j);
                            break;
                        }
                    }
                    ',' if bracket_depth == 1 && brace_depth == 0 => commas.push(j),
                    _ => {}
                }
            }
            j += c_len;
        }
        let Some(end) = close_pos else {
            out.push('[');
            i += 1;
            continue;
        };
        out.push('[');
        let mut seg_start = inner_start;
        let mut first = true;
        for comma_idx in commas.into_iter().chain(std::iter::once(end)) {
            let trimmed = input[seg_start..comma_idx].trim();
            seg_start = comma_idx + 1;
            if trimmed.is_empty() {
                continue;
            }
            if !first {
                out.push_str(", ");
            }
            first = false;
            if trimmed.starts_with('"')
                || matches!(trimmed, "true" | "false" | "null")
                || serde_json::from_str::<serde_json::Number>(trimmed).is_ok()
            {
                out.push_str(trimmed);
            } else if trimmed.starts_with('{') || trimmed.starts_with('[') {
                out.push_str(&repair_unquoted_array_items(trimmed));
            } else {
                out.push_str(
                    &serde_json::to_string(trimmed).unwrap_or_else(|_| format!("\"{trimmed}\"")),
                );
            }
        }
        out.push(']');
        i = end + 1;
    }
    out
}

/// Parses one Map reply. A reply with no JSON object is an error so the
/// caller can fall back to a raw excerpt of the chunk instead of silently
/// contributing nothing.
pub fn parse_meeting_map_notes(raw: &str) -> Result<MeetingMapNotes, InferenceError> {
    let candidate = crate::extraction::extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the meeting map output".to_owned())
    })?;
    let cleaned = strip_trailing_commas(candidate);
    serde_json::from_str(&cleaned)
        .or_else(|_| serde_json::from_str(&repair_unquoted_array_items(&cleaned)))
        .map_err(|err| {
            InferenceError::Parse(format!("meeting map JSON did not match the schema: {err}"))
        })
}

/// Reduce stage result: the merged meeting record.
#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
pub struct MeetingReduceNotes {
    /// Short name for the meeting.
    #[serde(deserialize_with = "deserialize_null_string")]
    pub title: String,
    /// Whole-meeting overview prose.
    #[serde(deserialize_with = "deserialize_null_string")]
    pub overview: String,
    /// Deduplicated unified key points. `key_decisions` is accepted as a
    /// legacy alias so pre-slice replies still parse.
    #[serde(
        alias = "key_decisions",
        deserialize_with = "deserialize_null_string_vec"
    )]
    pub key_points: Vec<String>,
    /// Notable quotes, numbers, and outcomes.
    #[serde(deserialize_with = "deserialize_null_string_vec")]
    pub highlights: Vec<String>,
    /// Unresolved questions, blockers, and follow-ups.
    #[serde(deserialize_with = "deserialize_null_string_vec")]
    pub open_items: Vec<String>,
    /// Model topical tags (the `tape` tag is added by assembly).
    #[serde(deserialize_with = "deserialize_null_string_vec")]
    pub tags: Vec<String>,
    /// Deduplicated personal actions.
    #[serde(deserialize_with = "deserialize_tape_tasks")]
    pub tasks: Vec<ExtractedTaskCandidate>,
}

/// Parses the Reduce reply with the same tolerant JSON extraction as the
/// Map stage.
pub fn parse_meeting_reduce_notes(raw: &str) -> Result<MeetingReduceNotes, InferenceError> {
    let candidate = crate::extraction::extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the meeting reduce output".to_owned())
    })?;
    let cleaned = strip_trailing_commas(candidate);
    serde_json::from_str(&cleaned)
        .or_else(|_| serde_json::from_str(&repair_unquoted_array_items(&cleaned)))
        .map_err(|err| {
            InferenceError::Parse(format!(
                "meeting reduce JSON did not match the schema: {err}"
            ))
        })
}

/// Normalized tags with the canonical `tape` tag guaranteed present at
/// index 0 (Tape Mode slice 1): the model's tags are normalized first,
/// the legacy `meeting` spelling is dropped as a duplicate of the
/// invariant, and [`TAPE_TAG`] leads. The list keeps the normalization cap
/// (4) by trimming the *last* topical tag, never the invariant one. The
/// legacy spelling is never forced onto lectures or interviews — only the
/// canonical tag is inserted.
pub fn tape_tags(model_tags: &[String]) -> Vec<String> {
    let mut tags = normalize_extraction_tags(model_tags);
    tags.retain(|tag| {
        !tag.eq_ignore_ascii_case(LEGACY_MEETING_TAG) && !tag.eq_ignore_ascii_case("meetings")
    });
    match tags
        .iter()
        .position(|tag| tag.eq_ignore_ascii_case(TAPE_TAG))
    {
        Some(0) => {}
        Some(index) => {
            let canonical = tags.remove(index);
            tags.insert(0, canonical);
        }
        None => tags.insert(0, TAPE_TAG.to_owned()),
    }
    // `normalize_extraction_tags` caps at 4; keep that cap by trimming the
    // tail so the invariant tag always survives.
    tags.truncate(4);
    tags
}

/// Backward-compat alias for [`tape_tags`] (Phase 1 name): the canonical
/// `tape` tag leads the list either way.
pub fn meeting_tags(model_tags: &[String]) -> Vec<String> {
    tape_tags(model_tags)
}

/// Hard cap on Tape Mode extracted tasks after sanitization and dedup.
pub const MAX_TAPE_TASKS: usize = 8;
/// Per-section bullet caps inside [`assemble_meeting_summary`].
const MAX_SUMMARY_KEY_POINTS: usize = 8;
const MAX_SUMMARY_OPEN_ITEMS: usize = 5;
const MAX_SUMMARY_HIGHLIGHTS: usize = 5;
/// Common English stopwords ignored during near-duplicate bullet overlap.
/// Field labels that small models sometimes leak into `overview`.
const LEAKED_OVERVIEW_LABELS: &[&str] = &[
    "key points:",
    "highlights:",
    "open items:",
    "tags:",
    "tasks:",
    "key_points:",
    "open_items:",
];

/// Cuts `overview` at the earliest leaked field label preceded by
/// whitespace or sentence punctuation (Guard B).
fn strip_leaked_overview_labels(text: &str) -> &str {
    let mut prev: Option<char> = None;
    for (idx, ch) in text.char_indices() {
        if idx > 0
            && let Some(p) = prev
            && (p.is_whitespace() || matches!(p, '.' | '!' | '?' | ';'))
        {
            let rest = &text[idx..];
            if LEAKED_OVERVIEW_LABELS.iter().any(|label| {
                rest.len() >= label.len()
                    && rest.is_char_boundary(label.len())
                    && rest[..label.len()].eq_ignore_ascii_case(label)
            }) {
                return text[..idx].trim();
            }
        }
        prev = Some(ch);
    }
    text.trim()
}

/// Removes any case-insensitive `"marked moments:"` phrase safely without
/// byte-offset slicing on lowercased UTF-8 strings (Guard A).
fn strip_marked_moments_phrase(text: &str) -> String {
    const NEEDLE: &str = "marked moments:";
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < text.len() {
        let rest = &text[i..];
        if rest.len() >= NEEDLE.len()
            && rest.is_char_boundary(NEEDLE.len())
            && rest[..NEEDLE.len()].eq_ignore_ascii_case(NEEDLE)
        {
            out.push(' ');
            i += NEEDLE.len();
        } else if let Some(ch) = rest.chars().next() {
            out.push(ch);
            i += ch.len_utf8();
        } else {
            break;
        }
    }
    out
}

/// Scrubs inline `[MM:SS]` / `[H:MM:SS]` stamps, collapses whitespace, and
/// trims empty wrappers or dangling punctuation left behind (Guard A).
fn clean_summary_text(text: &str) -> String {
    let mut s = strip_inline_timestamps(text)
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    loop {
        let next = s
            .replace("( )", "")
            .replace("()", "")
            .replace("[ ]", "")
            .replace("[]", "")
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ");
        if next == s {
            break;
        }
        s = next;
    }
    loop {
        let next = s
            .replace(" .", ".")
            .replace(" ,", ",")
            .replace(" ;", ";")
            .replace(" :", ":")
            .replace(" !", "!")
            .replace(" ?", "?")
            .replace(" )", ")")
            .replace("( ", "(");
        if next == s {
            break;
        }
        s = next;
    }
    let trimmed = s
        .trim_start_matches(|c: char| {
            c.is_whitespace() || matches!(c, ',' | ';' | ':' | '-' | '–' | '—' | '/' | '|')
        })
        .trim_end_matches(|c: char| {
            c.is_whitespace() || matches!(c, ',' | ';' | ':' | '-' | '–' | '—' | '/' | '|')
        });
    let trimmed = trimmed.strip_prefix(". ").unwrap_or(trimmed).trim();
    if !trimmed.chars().any(|c| c.is_alphanumeric()) {
        return String::new();
    }
    trimmed.to_owned()
}

/// Deterministic summary body: Overview, then the kind-specific key
/// points section, then Open items, then Highlights. Empty sections are
/// omitted so a short recording never renders empty headers. Applies
/// Guards A (marker/`Marked moments:` scrub) and B (exact + >=80%
/// content-token near-duplicate suppression, section caps 8/5/5, leaked
/// overview label trim). The heading follows the classifier verdict (Tape
/// Mode slice 1); raw `[MM:SS]` markers never appear here.
/// True when a bullet is empty-state filler emitted by a model instead of
/// returning `[]` (e.g. `"No open items identified."`).
fn is_placeholder_bullet(text: &str) -> bool {
    let norm = text
        .trim()
        .to_lowercase()
        .trim_end_matches(['.', '!', ';', ':'])
        .trim()
        .to_owned();
    if norm.is_empty() {
        return true;
    }
    const EXACT: &[&str] = &[
        "none",
        "n/a",
        "na",
        "nil",
        "nothing",
        "none stated",
        "none identified",
        "none mentioned",
        "none explicitly stated",
        "none raised",
        "no open items",
        "no unresolved questions",
        "no highlights",
        "no key points",
        "no decisions",
    ];
    if EXACT.contains(&norm.as_str()) {
        return true;
    }
    const PREFIXES: &[&str] = &[
        "no open items",
        "no specific open items",
        "no other unresolved",
        "no unresolved ",
        "no explicit open items",
        "no further open items",
        "no additional open items",
        "none explicitly stated",
        "none identified",
        "none mentioned",
        "nothing unresolved",
    ];
    PREFIXES.iter().any(|prefix| norm.starts_with(prefix))
}

/// Capitalize the leading character when a title is entirely lowercase,
/// preserving mixed-case technical names like `iOS` or `gRPC`.
pub fn normalize_tape_title(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if trimmed.chars().any(char::is_uppercase) {
        return trimmed.to_owned();
    }
    let mut chars = trimmed.chars();
    match chars.next() {
        Some(first) => {
            let mut out = String::with_capacity(trimmed.len());
            out.extend(first.to_uppercase());
            out.push_str(chars.as_str());
            out
        }
        None => String::new(),
    }
}

pub fn assemble_meeting_summary(
    kind: TapeKind,
    overview: &str,
    key_points: &[String],
    open_items: &[String],
    highlights: &[String],
) -> String {
    let key_heading = match kind {
        TapeKind::Meeting => "Key decisions",
        TapeKind::Lecture => "Key concepts",
        TapeKind::Interview => "Key answers",
        TapeKind::General => "Key points",
    };

    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut kept_token_sets: Vec<std::collections::HashSet<String>> = Vec::new();

    let mut out = String::new();
    let overview = clean_summary_text(&strip_marked_moments_phrase(strip_leaked_overview_labels(
        overview,
    )));
    if !overview.is_empty() {
        out.push_str(&overview);
    }

    for (heading, items, cap) in [
        (key_heading, key_points, MAX_SUMMARY_KEY_POINTS),
        ("Open items", open_items, MAX_SUMMARY_OPEN_ITEMS),
        ("Highlights", highlights, MAX_SUMMARY_HIGHLIGHTS),
    ] {
        let mut filtered: Vec<String> = Vec::new();
        for item in items {
            let trimmed = item.trim();
            if trimmed.is_empty() || trimmed.to_lowercase().contains("marked moments:") {
                continue;
            }
            let cleaned = clean_summary_text(trimmed);
            if cleaned.is_empty() || is_placeholder_bullet(&cleaned) {
                continue;
            }
            let normalized = normalize_for_dedup(&cleaned);
            if normalized.is_empty() || seen.contains(&normalized) {
                continue;
            }
            let tokens = content_tokens(&cleaned);
            if tokens.len() >= 4
                && kept_token_sets
                    .iter()
                    .any(|prev| tokens.intersection(prev).count() * 5 >= tokens.len() * 4)
            {
                continue;
            }
            seen.insert(normalized);
            kept_token_sets.push(tokens);
            filtered.push(cleaned);
            if filtered.len() >= cap {
                break;
            }
        }

        if filtered.is_empty() {
            continue;
        }

        if !out.is_empty() && !out.ends_with("\n\n") {
            out.push('\n');
            out.push('\n');
        }

        out.push_str(heading);
        out.push(':');
        for item in filtered {
            out.push_str("\n- ");
            out.push_str(&item);
        }
    }

    out
}

/// Deduplicated model highlights: trimmed, empty entries dropped,
/// case-insensitive duplicates removed, first spelling wins. No raw
/// `[MM:SS]` marker is ever prepended (Tape Mode slice 1): the moments the
/// user marked are emphasized through the per-chunk "Marked moments:"
/// header instead, so Highlights stay clean prose.
pub fn dedupe_highlights(model_highlights: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for highlight in model_highlights {
        push_unique(&mut out, highlight);
    }
    out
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

fn strip_due_prefix(raw: &str) -> &str {
    let trimmed = raw.trim();
    if trimmed.len() >= 4
        && trimmed.is_char_boundary(4)
        && (trimmed[..4].eq_ignore_ascii_case("due:") || trimmed[..4].eq_ignore_ascii_case("due "))
    {
        trimmed[4..].trim()
    } else {
        trimmed
    }
}

fn is_pure_digits_colon(s: &str) -> bool {
    !s.is_empty() && s.contains(':') && s.chars().all(|c| c.is_ascii_digit() || c == ':')
}

fn is_zero_recording_stamp(s: &str) -> bool {
    if !is_pure_digits_colon(s) {
        return false;
    }
    let parts: Vec<&str> = s.split(':').collect();
    match parts.as_slice() {
        [mm, ss] => {
            !mm.is_empty()
                && !ss.is_empty()
                && mm.parse::<u64>().ok() == Some(0)
                && ss.parse::<u64>().is_ok_and(|sec| sec < 60)
        }
        [hh, mm, ss] => {
            !hh.is_empty()
                && !mm.is_empty()
                && !ss.is_empty()
                && hh.parse::<u64>().ok() == Some(0)
                && mm.parse::<u64>().ok() == Some(0)
                && ss.parse::<u64>().is_ok_and(|sec| sec < 60)
        }
        _ => false,
    }
}

fn contains_standalone_digits_token(haystack: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return false;
    }
    let mut search_start = 0;
    while let Some(rel) = haystack[search_start..].find(needle) {
        let start = search_start + rel;
        let end = start + needle.len();
        let before_ok = haystack[..start]
            .chars()
            .next_back()
            .is_none_or(|c| !c.is_ascii_digit() && c != ':');
        let after_ok = haystack[end..]
            .chars()
            .next()
            .is_none_or(|c| !c.is_ascii_digit() && c != ':');
        if before_ok && after_ok {
            return true;
        }
        search_start = end;
    }
    false
}

fn has_hallucinated_year(due: &str, transcript: &str) -> bool {
    let bytes = due.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_digit() {
            let start = i;
            while i < bytes.len() && bytes[i].is_ascii_digit() {
                i += 1;
            }
            if i - start == 4 {
                let year = &due[start..i];
                if (year.starts_with("19") || year.starts_with("20")) && !transcript.contains(year)
                {
                    return true;
                }
            }
        } else {
            i += 1;
        }
    }
    false
}

const PLACEHOLDER_TASK_TITLES: &[&str] = &[
    "none",
    "n/a",
    "na",
    "null",
    "nil",
    "nothing",
    "no task",
    "no tasks",
    "no action",
    "no actions",
    "no action items",
    "no follow-up",
    "no follow-ups",
    "no assignments",
    "no homework",
    "none explicitly stated",
    "none identified",
    "none mentioned",
];

fn trim_task_title_start(text: &str) -> &str {
    text.trim_start_matches(|c: char| c.is_whitespace() || matches!(c, '-' | ':' | '—'))
}

fn trim_task_title_edges(text: &str) -> &str {
    text.trim_matches(|c: char| c.is_whitespace() || matches!(c, '-' | ':' | '—'))
}

fn scrub_tape_task_title(raw: &str) -> String {
    let no_stamps = strip_inline_timestamps(raw);
    let collapsed = no_stamps.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut s = trim_task_title_start(&collapsed);
    loop {
        if s.len() >= 5 && s.is_char_boundary(5) && s[..5].eq_ignore_ascii_case("owner") {
            let after = &s[5..];
            if let Some(rest) = after.strip_prefix(':') {
                s = trim_task_title_start(rest);
                continue;
            }
            if after.starts_with(' ') {
                let after_ws = after.trim_start();
                if let Some(rest) = after_ws
                    .strip_prefix(':')
                    .or_else(|| after_ws.strip_prefix('-'))
                    .or_else(|| after_ws.strip_prefix('—'))
                {
                    s = trim_task_title_start(rest);
                    continue;
                }
            }
        }
        break;
    }
    trim_task_title_edges(s).to_owned()
}

fn is_placeholder_task_title(title: &str) -> bool {
    let lower = title.trim().to_lowercase();
    let norm = lower.trim_end_matches(['.', '!', '?']).trim();
    norm.is_empty()
        || PLACEHOLDER_TASK_TITLES.contains(&norm)
        || norm.starts_with("no tasks ")
        || norm.starts_with("no action items ")
        || norm.starts_with("no follow-ups ")
        || norm.starts_with("none ")
}

/// Tape Mode Guard C: scrubs stray inline timestamps and literal `"Owner:"`
/// prefixes, drops placeholder/empty titles, deduplicates candidates, strips
/// leading `"due:"` / `"due "`, drops prose/marker/recording-timestamp/
/// hallucinated-year `due_text` values to `None`, and caps the list at
/// [`MAX_TAPE_TASKS`].
pub fn sanitize_tape_tasks(
    candidates: &[ExtractedTaskCandidate],
    transcript: &str,
    marker_timestamps_ms: &[u64],
) -> Vec<ExtractedTaskCandidate> {
    let stripped_transcript = strip_inline_timestamps(transcript);
    let mut marker_stamps: std::collections::HashSet<String> = std::collections::HashSet::new();
    for &ms in marker_timestamps_ms {
        let formatted = format_timestamp_ms(ms);
        let inner = formatted
            .strip_prefix('[')
            .and_then(|rest| rest.strip_suffix(']'))
            .unwrap_or(&formatted)
            .to_owned();
        marker_stamps.insert(formatted);
        marker_stamps.insert(inner);
    }

    let sanitize_due = |raw: &str| -> Option<String> {
        let due = strip_due_prefix(raw);
        if due.is_empty() || due.chars().count() > 60 || due.split_whitespace().count() > 8 {
            return None;
        }
        let is_bracketed = due.starts_with('[') && due.ends_with(']');
        let unbracketed = if is_bracketed {
            due[1..due.len() - 1].trim()
        } else {
            due
        };
        if is_bracketed && parse_timestamp_ms(unbracketed).is_some() {
            return None;
        }
        if marker_stamps.contains(due) || marker_stamps.contains(unbracketed) {
            return None;
        }
        if is_pure_digits_colon(unbracketed)
            && parse_timestamp_ms(unbracketed).is_some_and(|ms| marker_timestamps_ms.contains(&ms))
        {
            return None;
        }
        if is_zero_recording_stamp(unbracketed)
            && !contains_standalone_digits_token(&stripped_transcript, unbracketed)
        {
            return None;
        }
        if has_hallucinated_year(due, transcript) {
            return None;
        }
        Some(due.to_owned())
    };

    let mut out: Vec<ExtractedTaskCandidate> = Vec::new();
    let mut seen_norm: Vec<String> = Vec::new();
    let mut seen_tokens: Vec<std::collections::HashSet<String>> = Vec::new();

    for candidate in dedupe_task_candidates(candidates) {
        let title = scrub_tape_task_title(&candidate.title);
        if is_placeholder_task_title(&title) {
            continue;
        }
        let cleaned_due = candidate.due_text.as_deref().and_then(sanitize_due);
        let norm = normalize_for_dedup(&title);
        if norm.is_empty() {
            continue;
        }
        let tokens = content_tokens(&title);

        let dup_idx = seen_norm.iter().position(|prev| prev == &norm).or_else(|| {
            if tokens.len() < 3 {
                return None;
            }
            seen_tokens.iter().position(|prev_tokens| {
                let min_len = tokens.len().min(prev_tokens.len());
                min_len >= 3 && tokens.intersection(prev_tokens).count() * 5 >= min_len * 4
            })
        });

        if let Some(idx) = dup_idx {
            if out[idx].due_text.is_none() && cleaned_due.is_some() {
                out[idx].due_text = cleaned_due;
            }
            continue;
        }

        seen_norm.push(norm);
        seen_tokens.push(tokens);
        out.push(ExtractedTaskCandidate {
            title,
            due_text: cleaned_due,
        });
        if out.len() >= MAX_TAPE_TASKS {
            break;
        }
    }
    out
}

/// Merges the per-chunk Map notes into one Reduce input: every chunk's
/// summary, decisions, open items, and tasks in chunk order, deduplicated
/// on the normalized line so repeated seams do not triple-list.
pub fn merge_map_notes(notes: &[MeetingMapNotes]) -> MeetingReduceNotes {
    let mut key_points: Vec<String> = Vec::new();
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
        for key_point in &note.key_points {
            push_unique(&mut key_points, key_point);
        }
        for item in &note.open_items {
            push_unique(&mut open_items, item);
        }
        tasks.extend_from_slice(&note.tasks);
    }
    MeetingReduceNotes {
        title: String::new(),
        overview: overview_parts.join(" "),
        key_points,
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
