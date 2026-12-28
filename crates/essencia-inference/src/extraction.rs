//! Structured model output types and parsing.
//!
//! Ported from Essencia Desktop `src/integrations/ai/mod.rs` +
//! `llm.rs` (same project, GPL-3.0): [`LlmExtraction`] schema, the Stage 1
//! [`VisionGate`] schema, and the defensive `parse_llm_json` cleanup
//! (think-block strip, markdown fence strip, brace-span extraction) that
//! small local models need. Prompt v8 returns only the extraction keys;
//! vision screen classification lives in its own strict Stage 1 schema.

use serde::{Deserialize, Deserializer, Serialize};

/// Inference failures. Secret-free messages only.
#[derive(Debug, thiserror::Error)]
pub enum InferenceError {
    /// Model output was not usable JSON / did not match the schema.
    #[error("model output parse failure: {0}")]
    Parse(String),
    /// The engine rejected the request shape (e.g. vision payload
    /// without a projector, thinking/json-mode fields unsupported).
    /// Pipelines retry degraded, mirroring desktop's HTTP 400/500 ladder.
    #[error("inference rejected: {0}")]
    Rejected(String),
    /// No usable model/engine is installed for this task.
    #[error("inference unavailable: {0}")]
    Unavailable(String),
    /// Local file I/O while reading capture media.
    #[error("inference I/O failure: {0}")]
    Io(String),
    /// Per-call wall-clock decode budget exceeded.
    #[error("inference timed out: {0}")]
    Timeout(String),
    /// The user stopped this run (Capture Inspector Stop). Long runs check
    /// for it between chunks/LLM calls and abort instead of burning the
    /// rest of the budget on work nobody asked for (ADR-0111 Phase 1).
    #[error("inference cancelled: {0}")]
    Cancelled(String),
}

/// Built-in title/summary for a bracket-only non-speech capture
/// (desktop parity: deterministic pre-LLM gate, no model call).
pub const NO_SPEECH_TITLE: &str = "No speech detected";
/// Built-in summary for a bracket-only non-speech capture.
pub const NO_SPEECH_SUMMARY: &str = "No speech was detected in the audio.";

/// Structured extraction returned by the local Prompt v8 model pass.
///
/// `keep_image` / `discard_reason` are pipeline-owned metadata populated
/// by the Stage 1 deterministic gate (or the pre-LLM non-speech gate);
/// Prompt v8 itself no longer asks the model for these keys.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct LlmExtraction {
    /// `false` when the capture's image should be discarded.
    #[serde(default = "keep_image_kept")]
    pub keep_image: bool,
    /// Short human reason recorded when the image is discarded.
    #[serde(default)]
    pub discard_reason: Option<String>,
    /// Extraction title.
    pub title: String,
    /// Extraction summary line.
    pub summary: String,
    /// Short topical tags.
    #[serde(default)]
    pub tags: Vec<String>,
    /// To-do candidates found in the note (natural-language due text).
    #[serde(default)]
    pub extracted_tasks: Vec<ExtractedTaskCandidate>,
}

impl LlmExtraction {
    /// Deterministic no-speech result used by the pre-LLM gate.
    pub fn no_speech() -> Self {
        Self {
            keep_image: false,
            discard_reason: None,
            title: NO_SPEECH_TITLE.to_owned(),
            summary: NO_SPEECH_SUMMARY.to_owned(),
            tags: Vec::new(),
            extracted_tasks: Vec::new(),
        }
    }
}

fn keep_image_kept() -> bool {
    true
}

/// Strict wire shape for Prompt v8 (`keep_image`/`discard_reason` removed).
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct LlmExtractionPayload {
    title: String,
    summary: String,
    tags: Vec<String>,
    extracted_tasks: Vec<ExtractedTaskCandidate>,
}

/// A single to-do candidate extracted by the local model.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ExtractedTaskCandidate {
    /// Task title.
    pub title: String,
    /// Natural-language due hint such as `tomorrow 14:00` or `friday`.
    #[serde(default)]
    pub due_text: Option<String>,
}

/// Stage 1 screen classification values (exact Prompt v8 gate vocabulary).
/// Any unrecognized string is a parse error so the pipeline's
/// grammar-enforced retry fires (fail-open) instead of silently mapping a
/// variant label to a discard decision and deleting the image.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum ScreenType {
    #[serde(rename = "lockscreen")]
    Lockscreen,
    #[serde(rename = "homescreen")]
    Homescreen,
    #[serde(rename = "useful_content")]
    UsefulContent,
    #[serde(rename = "unknown")]
    Unknown,
}

impl ScreenType {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Lockscreen => "lockscreen",
            Self::Homescreen => "homescreen",
            Self::UsefulContent => "useful_content",
            Self::Unknown => "unknown",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "lockscreen" => Some(Self::Lockscreen),
            "homescreen" => Some(Self::Homescreen),
            "useful_content" => Some(Self::UsefulContent),
            _ => None,
        }
    }
}

impl<'de> Deserialize<'de> for ScreenType {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: Deserializer<'de>,
    {
        let raw = String::deserialize(deserializer)?;
        Self::parse(&raw)
            .ok_or_else(|| serde::de::Error::custom(format!("unknown screen_type {raw:?}")))
    }
}

/// Stage 1 Vision Gate perception result. Thinking is always disabled for
/// this pass; the deterministic Rust gate turns `screen_type` into the
/// pipeline's `keep_image` / `discard_reason` decision.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct VisionGate {
    pub screen_type: ScreenType,
    #[serde(default)]
    pub discard_reason: Option<String>,
    pub ocr_text: String,
    pub scene: String,
}

impl VisionGate {
    pub fn is_useful_content(&self) -> bool {
        matches!(self.screen_type, ScreenType::UsefulContent) || self.is_likely_false_discard()
    }

    pub fn keep_image(&self) -> bool {
        self.is_useful_content()
    }

    /// Deterministic sanity guard for the Stage 1 discard classes: small
    /// models sometimes read real article/post text or a URL into
    /// `ocr_text` (or describe real app/web content in `scene`) yet still
    /// emit `lockscreen`/`homescreen` — trusting that label blindly
    /// deletes a useful screenshot and drops its Whisper OCR seeding.
    /// Rescue such gates; genuine lockscreen chrome (clock, date,
    /// weather, a couple of notification lines) and homescreen app-icon
    /// labels keep discarding normally.
    pub fn is_likely_false_discard(&self) -> bool {
        if !matches!(
            self.screen_type,
            ScreenType::Lockscreen | ScreenType::Homescreen
        ) {
            return false;
        }
        // 1. A URL marker in the OCR text is real content.
        let ocr = self.ocr_text.to_ascii_lowercase();
        if ["http://", "https://", "www.", "github.com/", "reddit.com/"]
            .iter()
            .any(|marker| ocr.contains(marker))
        {
            return true;
        }
        // 2. Substantial body prose beyond status-bar chrome.
        if has_substantial_prose(&self.ocr_text) {
            return true;
        }
        // 3. Scene explicitly names real app/web content, with no
        //    lock/home-screen wording that would confirm the label.
        let scene = self.scene.to_ascii_lowercase();
        let confirms_label = ["lock screen", "lockscreen", "home screen", "homescreen"]
            .iter()
            .any(|wording| scene.contains(wording));
        !confirms_label
            && [
                "reddit", "article", "post", "webpage", "browser", "chat", "email", "document",
                "receipt", "code", "terminal",
            ]
            .iter()
            .any(|marker| scene.contains(marker))
    }

    /// Deterministic Rust gate: useful_content keeps the image with no
    /// reason; every other screen type discards it with a short phrase.
    pub fn normalized_discard_reason(&self) -> Option<String> {
        if self.is_useful_content() {
            return None;
        }
        self.discard_reason
            .as_deref()
            .map(str::trim)
            .filter(|reason| !reason.is_empty())
            .map(str::to_owned)
            .or_else(|| {
                Some(
                    match self.screen_type {
                        ScreenType::Lockscreen => "Phone lockscreen",
                        ScreenType::Homescreen => "Phone homescreen",
                        ScreenType::UsefulContent | ScreenType::Unknown => "Unrelated screen",
                    }
                    .to_owned(),
                )
            })
    }

    /// Deterministic Rust gate: combine the user text with Stage 1 scene/OCR
    /// exactly like desktop `apply_vision_gate`.
    ///
    /// - `useful_content` + typed note: `user\nImage text: {ocr}\nImage scene: {scene}`
    /// - `useful_content` + image-only: `{scene}\n{ocr}` (no labels)
    /// - any other screen + typed note: user text only (screen ignored)
    /// - any other screen + image-only: `{scene}\n{ocr}` so Stage 2 still has
    ///   honest image content to summarize while the image is discarded.
    pub fn stage2_text(&self, user_text: &str) -> String {
        let user = user_text.trim();
        let ocr = self.ocr_text.trim();
        let scene = self.scene.trim();
        if self.is_useful_content() {
            if user.is_empty() {
                combine_scene_ocr(scene, ocr)
            } else {
                let mut sections = vec![user.to_owned()];
                if !ocr.is_empty() {
                    sections.push(format!("Image text: {ocr}"));
                }
                if !scene.is_empty() {
                    sections.push(format!("Image scene: {scene}"));
                }
                sections.join("\n")
            }
        } else if user.is_empty() {
            combine_scene_ocr(scene, ocr)
        } else {
            user.to_owned()
        }
    }
}

fn combine_scene_ocr(scene: &str, ocr: &str) -> String {
    match (scene.is_empty(), ocr.is_empty()) {
        (true, true) => String::new(),
        (false, true) => scene.to_owned(),
        (true, false) => ocr.to_owned(),
        (false, false) => format!("{scene}\n{ocr}"),
    }
}

/// Substantial body prose: >= 160 trimmed characters across >= 4
/// non-empty lines once pure time/date/battery status lines are excluded
/// (lockscreen chrome must not pad the prose budget).
fn has_substantial_prose(text: &str) -> bool {
    let prose: Vec<&str> = text
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !is_status_line(line))
        .collect();
    let chars: usize = prose.iter().map(|line| line.chars().count()).sum();
    prose.len() >= 4 && chars >= 160
}

/// Pure time/date/battery status chrome (e.g. "11:57", "Fri, Dec 20",
/// "86%") — never prose. Deterministic char-class checks, no regex.
fn is_status_line(line: &str) -> bool {
    let trimmed = line.trim();
    let lower = trimmed.to_ascii_lowercase();
    let digits: usize = trimmed.chars().filter(|c| c.is_ascii_digit()).count();
    if digits == 0 {
        return false;
    }
    // Pure clock: digits, colons, optional am/pm — "11:57", "9:05 pm".
    let clock_like = digits >= 2
        && trimmed.chars().all(|c| {
            c.is_ascii_digit()
                || c == ':'
                || c == ' '
                || matches!(c, 'a' | 'p' | 'm' | 'A' | 'P' | 'M' | '.')
        });
    if clock_like {
        return true;
    }
    // Battery / charging chrome: "86%", "Battery 86%", "Charging".
    if lower.contains('%') || lower.contains("batter") || lower == "charging" {
        return true;
    }
    // Date-ish chrome: short, digit-bearing, month name or dash/slash
    // separators — "Fri, Dec 20", "2026-12-20".
    const MONTHS: [&str; 12] = [
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
    ];
    trimmed.chars().count() <= 24
        && trimmed.chars().filter(|c| c.is_alphabetic()).count() <= 12
        && (MONTHS.iter().any(|month| lower.contains(month))
            || lower.contains('-')
            || lower.contains('/'))
}

/// Parse the model's reply: strips a stray `<think>...</think>` block
/// (Qwen 3.5 leaks it even with thinking disabled), optional
/// ```` ```json ... ``` ```` fences and surrounding prose, then reads
/// the strict Prompt v8 JSON object.
pub fn parse_llm_json(raw: &str) -> Result<LlmExtraction, InferenceError> {
    let candidate = extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the model output".to_owned())
    })?;
    let payload: LlmExtractionPayload = serde_json::from_str(candidate).map_err(|err| {
        InferenceError::Parse(format!("model JSON did not match the schema: {err}"))
    })?;
    Ok(LlmExtraction {
        keep_image: true,
        discard_reason: None,
        title: payload.title,
        summary: strip_image_context_labels(&payload.summary),
        tags: payload.tags,
        extracted_tasks: payload.extracted_tasks,
    })
}

/// Remove accidental `"Image text:"` / `"Image scene:"` label leaks from a
/// model summary: the model sometimes echoes the Stage 2 context headers
/// verbatim instead of condensing them. Allocation-free `&str` prefix scan:
/// labels are matched case-insensitively at the current prefix position
/// (advancing by the label's byte length); every other character is copied
/// and advanced by its UTF-8 width. Whitespace runs left behind are
/// collapsed and the ends trimmed (empty-safe).
fn strip_image_context_labels(summary: &str) -> String {
    let mut out = String::with_capacity(summary.len());
    let mut rest = summary;
    while !rest.is_empty() {
        let label = ["image text:", "image scene:"].iter().find(|label| {
            rest.get(..label.len())
                .is_some_and(|prefix| prefix.eq_ignore_ascii_case(label))
        });
        if let Some(label) = label {
            rest = rest[label.len()..].trim_start();
            continue;
        }
        let ch = rest.chars().next().expect("rest is non-empty");
        out.push(ch);
        rest = &rest[ch.len_utf8()..];
    }
    // Collapse whitespace runs left where labels were removed, and trim
    // the ends.
    let mut collapsed = String::with_capacity(out.len());
    let mut in_space = false;
    for c in out.chars() {
        if c.is_whitespace() {
            in_space = true;
            continue;
        }
        if in_space && !collapsed.is_empty() {
            collapsed.push(' ');
        }
        in_space = false;
        collapsed.push(c);
    }
    collapsed.trim().to_owned()
}

/// Strict Stage 1 Vision Gate parser: exact JSON object, exact screen_type
/// vocabulary, no unknown keys, no prose fallback beyond the shared
/// think/fence cleanup.
pub fn parse_vision_gate_json(raw: &str) -> Result<VisionGate, InferenceError> {
    let candidate = extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the vision gate output".to_owned())
    })?;
    let value: serde_json::Value = serde_json::from_str(candidate)
        .map_err(|err| InferenceError::Parse(format!("vision gate JSON was invalid: {err}")))?;
    let object = value.as_object().ok_or_else(|| {
        InferenceError::Parse("vision gate output was not a JSON object".to_owned())
    })?;
    for key in ["screen_type", "discard_reason", "ocr_text", "scene"] {
        if !object.contains_key(key) {
            return Err(InferenceError::Parse(format!(
                "vision gate JSON missing required key {key}"
            )));
        }
    }
    serde_json::from_value::<VisionGate>(value).map_err(|err| {
        InferenceError::Parse(format!("vision gate JSON did not match the schema: {err}"))
    })
}

/// Best-effort salvage of a Vision Gate reply truncated mid-object (e.g.
/// the decode cap hit while `ocr_text` was still emitting). Scans the
/// object field by field with a lenient scanner instead of strict JSON:
/// - `screen_type` must be a complete, valid class string — missing,
///   truncated, or invalid yields `None` (the honest fail-open path
///   stays in charge);
/// - `scene` / `ocr_text` may end mid-string, yielding their partial
///   content (a trailing partial escape sequence is dropped);
/// - `discard_reason` accepts a complete string or `null`; a truncated
///   or malformed value becomes `None`;
/// - any unknown key or malformed structure yields `None`.
pub fn salvage_truncated_vision_gate(raw: &str) -> Option<VisionGate> {
    let open = raw.find('{')?;
    let mut chars = raw[open + 1..].char_indices().peekable();
    let mut screen_type = None;
    let mut discard_reason = None;
    let mut ocr_text = String::new();
    let mut scene = String::new();
    loop {
        while matches!(
            chars.peek().map(|&(_, c)| c),
            Some(' ') | Some('\t') | Some('\n') | Some('\r') | Some(',')
        ) {
            chars.next();
        }
        let Some(&(_, c)) = chars.peek() else {
            // Truncated exactly at a field boundary: salvage whatever
            // parsed cleanly (screen_type is validated below).
            break;
        };
        if c == '}' {
            break;
        }
        let key = salvage_json_string(&mut chars, false)?;
        while matches!(
            chars.peek().map(|&(_, c)| c),
            Some(' ') | Some('\t') | Some('\n') | Some('\r')
        ) {
            chars.next();
        }
        if !matches!(chars.peek().map(|&(_, c)| c), Some(':')) {
            return None;
        }
        chars.next();
        // Pretty-printed JSON puts whitespace after the colon: skip it
        // before matching the field value.
        while matches!(
            chars.peek().map(|&(_, c)| c),
            Some(' ') | Some('\t') | Some('\n') | Some('\r')
        ) {
            chars.next();
        }
        match key.as_str() {
            "screen_type" => {
                let value = salvage_json_string(&mut chars, false)?;
                screen_type = ScreenType::parse(&value);
            }
            "discard_reason" => match chars.peek().map(|&(_, c)| c) {
                Some('"') => discard_reason = salvage_json_string(&mut chars, false),
                Some('n') => {
                    if !salvage_consume_literal(&mut chars, "null") {
                        return None;
                    }
                }
                _ => return None,
            },
            "scene" => scene = salvage_json_string(&mut chars, true).unwrap_or_default(),
            "ocr_text" => ocr_text = salvage_json_string(&mut chars, true).unwrap_or_default(),
            _ => return None,
        }
    }
    Some(VisionGate {
        screen_type: screen_type?,
        discard_reason,
        ocr_text,
        scene,
    })
}

/// Read one JSON string from the scanner, consuming the opening quote.
/// With `partial` false a truncated (unterminated) string or a
/// non-string value is `None`; with `partial` true the content read so
/// far is returned (a trailing lone `\` is dropped).
fn salvage_json_string(
    chars: &mut std::iter::Peekable<std::str::CharIndices<'_>>,
    partial: bool,
) -> Option<String> {
    match chars.next() {
        Some((_, '"')) => {}
        _ => return None,
    }
    let mut value = String::new();
    loop {
        let Some((_, c)) = chars.next() else {
            // Truncated mid-string: keep the partial content when allowed.
            if partial {
                return Some(value);
            }
            return None;
        };
        match c {
            '"' => return Some(value),
            '\\' => {
                let Some((_, escaped)) = chars.next() else {
                    if partial {
                        return Some(value);
                    }
                    return None;
                };
                match escaped {
                    'n' => value.push('\n'),
                    't' => value.push('\t'),
                    'r' => value.push('\r'),
                    other => value.push(other),
                }
            }
            other => value.push(other),
        }
    }
}

fn salvage_consume_literal(
    chars: &mut std::iter::Peekable<std::str::CharIndices<'_>>,
    literal: &str,
) -> bool {
    for expected in literal.chars() {
        match chars.next() {
            Some((_, c)) if c == expected => {}
            _ => return false,
        }
    }
    true
}

pub(crate) fn extract_json_object(raw: &str) -> Option<&str> {
    let mut text = raw.trim();
    if let Some(stripped) = strip_think_block(text) {
        text = stripped;
    }
    if let Some(fenced) = strip_markdown_fence(text) {
        text = fenced;
    }
    let start = text.find('{')?;
    // Balanced-brace scan from the first '{': track depth plus in_string /
    // escaped state so braces inside string values never terminate the
    // object, and a stray trailing '}' (Qwen 3.5's merged `}}` token) is
    // dropped instead of poisoning serde_json. Byte scan is UTF-8 safe:
    // '{', '}', '"', '\\' never occur inside multi-byte sequences.
    // Returns None when braces never balance, so truncated JSON still
    // triggers the grammar-enforced retry.
    let bytes = text.as_bytes();
    let mut depth = 0usize;
    let mut in_string = false;
    let mut escaped = false;
    for (cursor, &byte) in bytes.iter().enumerate().skip(start) {
        if in_string {
            if escaped {
                escaped = false;
            } else if byte == b'\\' {
                escaped = true;
            } else if byte == b'"' {
                in_string = false;
            }
            continue;
        }
        match byte {
            b'{' => depth += 1,
            b'}' => {
                depth -= 1;
                if depth == 0 {
                    return Some(&text[start..=cursor]);
                }
            }
            b'"' => in_string = true,
            _ => {}
        }
    }
    None
}

fn strip_think_block(text: &str) -> Option<&str> {
    let open = text.find("<think>")?;
    let after_open = &text[open + "<think>".len()..];
    let close = after_open.find("</think>")?;
    Some(after_open[close + "</think>".len()..].trim_start())
}

fn strip_markdown_fence(text: &str) -> Option<&str> {
    let open = text.find("```")?;
    let after_open = &text[open + 3..];
    let body_start = after_open
        .find('\n')
        .map(|newline| open + 3 + newline + 1)
        .unwrap_or(text.len());
    let rest = &text[body_start..];
    let close = rest
        .find("```")
        .map(|index| body_start + index)
        .unwrap_or(text.len());
    Some(text[body_start..close].trim())
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = r#"{"title": "Wireframe review", "summary": "Notes on the desk blueprint.", "tags": ["design", "studio"], "extracted_tasks": [{"title": "Email the studio", "due_text": "tomorrow 14:00"}]}"#;

    #[test]
    fn plain_and_fenced_json_parse() {
        let e = parse_llm_json(SAMPLE).expect("plain");
        assert!(e.keep_image);
        assert_eq!(e.discard_reason, None);
        assert_eq!(e.title, "Wireframe review");
        assert_eq!(e.tags, ["design", "studio"]);
        assert_eq!(
            e.extracted_tasks[0].due_text.as_deref(),
            Some("tomorrow 14:00")
        );

        let fenced = format!("Here is the extraction:\n```json\n{SAMPLE}\n```");
        assert_eq!(
            parse_llm_json(&fenced).expect("fenced").summary,
            "Notes on the desk blueprint."
        );
    }

    #[test]
    fn summary_strips_image_context_label_leaks() {
        // Leading label leak: the model echoed the Stage 2 context header.
        let leaked = r#"{"title": "Kestrel release", "summary": "Image text: Kestrel 2.0 launched with a faster incremental compiler.", "tags": [], "extracted_tasks": []}"#;
        assert_eq!(
            parse_llm_json(leaked).expect("leading leak").summary,
            "Kestrel 2.0 launched with a faster incremental compiler."
        );
        // Inline label leak mid-summary, case-insensitive.
        let inline = r#"{"title": "Launch note", "summary": "New build ships. image scene: a laptop on a desk.", "tags": [], "extracted_tasks": []}"#;
        assert_eq!(
            parse_llm_json(inline).expect("inline leak").summary,
            "New build ships. a laptop on a desk."
        );
        // Both labels in one summary: whitespace collapses, ends trim.
        let both = r#"{"title": "Desk", "summary": "Image text:  tickets  Image scene: a cluttered desk.", "tags": [], "extracted_tasks": []}"#;
        assert_eq!(
            parse_llm_json(both).expect("both leaks").summary,
            "tickets a cluttered desk."
        );
        // Non-ASCII characters whose lowercase expands in UTF-8 bytes
        // (e.g. 'İ' -> 3 bytes) must never panic or corrupt offsets.
        let unicode = r#"{"title": "Travel", "summary": "İstanbul trip. Image text: Flight 42.", "tags": [], "extracted_tasks": []}"#;
        assert_eq!(
            parse_llm_json(unicode).expect("unicode leak").summary,
            "İstanbul trip. Flight 42."
        );
        // Multi-byte UTF-8 word directly before the label: the &str prefix
        // scanner advances by char width and keeps the word intact.
        assert_eq!(
            strip_image_context_labels("İstanbul Image text: Kestrel 2.0."),
            "İstanbul Kestrel 2.0."
        );
        // Clean summaries pass through untouched.
        let clean = parse_llm_json(SAMPLE).expect("clean");
        assert_eq!(clean.summary, "Notes on the desk blueprint.");
    }

    #[test]
    fn think_block_is_stripped() {
        let leaked = format!("<think>Let me look at the screen.</think>\n```json\n{SAMPLE}\n```");
        assert_eq!(
            parse_llm_json(&leaked).expect("think+fence").title,
            "Wireframe review"
        );
    }

    #[test]
    fn trailing_extra_brace_from_doubled_token_parses() {
        // Qwen 3.5's merged `}}` token emits one extra closing brace after
        // valid JSON; the scanner must stop at the true object close instead
        // of letting serde_json fail with "trailing characters" (which wastes
        // a full grammar-enforced retry).
        let doubled = format!("{SAMPLE}}}");
        let extraction = parse_llm_json(&doubled).expect("trailing }} parses");
        assert_eq!(extraction.title, "Wireframe review");
        assert_eq!(extract_json_object(&doubled), Some(SAMPLE));
    }

    #[test]
    fn braces_and_escaped_quotes_in_strings_do_not_end_object_early() {
        // `}` and escaped quotes inside a string value must not terminate the
        // scan; the trailing `}}` after the true close is dropped.
        let tricky =
            r#"{"title":"Tricky","summary":"a } \" b }","tags":["plants"],"extracted_tasks":[]}}"#;
        let expected =
            r#"{"title":"Tricky","summary":"a } \" b }","tags":["plants"],"extracted_tasks":[]}"#;
        assert_eq!(extract_json_object(tricky), Some(expected));
        let extraction = parse_llm_json(tricky).expect("escaped braces parse");
        assert_eq!(extraction.summary, "a } \" b }");
    }

    #[test]
    fn truncated_unbalanced_json_stays_a_parse_error() {
        // Braces never balance -> None, so the grammar-enforced retry fires.
        assert_eq!(extract_json_object(r#"{"title":"cut"#), None);
        assert!(matches!(
            parse_llm_json(r#"{"title":"cut"#),
            Err(InferenceError::Parse(_))
        ));
    }

    #[test]
    fn second_trailing_object_is_not_returned() {
        // `{...}{...}` returns only the first complete object.
        let second = r#"{"title":"Second","summary":"x.","tags":[],"extracted_tasks":[]}"#;
        let both = format!("{SAMPLE}{second}");
        assert_eq!(extract_json_object(&both), Some(SAMPLE));
        let extraction = parse_llm_json(&both).expect("first object only");
        assert_eq!(extraction.title, "Wireframe review");
    }

    #[test]
    fn prompt_v8_schema_is_strict() {
        // Prompt v8: no keep_image/discard_reason keys; all four required.
        let legacy = r#"{"keep_image": true, "discard_reason": null, "title": "Note", "summary": "Note.", "tags": [], "extracted_tasks": []}"#;
        assert!(matches!(
            parse_llm_json(legacy),
            Err(InferenceError::Parse(_))
        ));
        assert!(matches!(
            parse_llm_json(r#"{"title": "Note", "summary": "Note.", "tags": []}"#),
            Err(InferenceError::Parse(_))
        ));
        assert!(matches!(
            parse_llm_json(
                r#"{"title": "Note", "summary": "Note.", "tags": [], "extracted_tasks": [], "extra": 1}"#
            ),
            Err(InferenceError::Parse(_))
        ));
        let okay = parse_llm_json(
            r#"{"title": "Note", "summary": "Note.", "tags": [], "extracted_tasks": [{"title": "Call mom"}]}"#,
        )
        .expect("optional due_text");
        assert_eq!(okay.extracted_tasks[0].due_text, None);
    }

    #[test]
    fn vision_gate_parses_strictly_and_classifies() {
        let useful = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"Tent\nSunscreen","scene":"A packing checklist on a table."}"#;
        let gate = parse_vision_gate_json(useful).expect("useful gate");
        assert_eq!(gate.screen_type, ScreenType::UsefulContent);
        assert!(gate.keep_image());
        assert_eq!(gate.normalized_discard_reason(), None);
        let context = gate.stage2_text("pack tomorrow");
        assert!(context.contains("Tent\nSunscreen"));
        assert!(context.contains("packing checklist"));
        assert!(context.contains("Image text:"));
        assert!(context.contains("Image scene:"));

        let lock = r#"{"screen_type":"lockscreen","discard_reason":"Phone lockscreen","ocr_text":"12:30","scene":"A lock screen with the time."}"#;
        let gate = parse_vision_gate_json(lock).expect("lock gate");
        assert_eq!(gate.screen_type, ScreenType::Lockscreen);
        assert!(!gate.keep_image());
        assert_eq!(
            gate.normalized_discard_reason().as_deref(),
            Some("Phone lockscreen")
        );
        assert_eq!(gate.stage2_text("call mom"), "call mom");
        // Variant labels (e.g. Lite 0.8B fast-path output) must be parse
        // errors so the grammar-enforced retry fires — never a silent
        // Unknown -> discard mapping that deletes the image. The retired
        // `essencia_ui` class is rejected the same way.
        for variant in ["widget", "useful", "screenshot", "unknown", "essencia_ui"] {
            let raw = format!(
                r#"{{"screen_type":"{variant}","discard_reason":null,"ocr_text":"","scene":"x"}}"#
            );
            assert!(
                matches!(parse_vision_gate_json(&raw), Err(InferenceError::Parse(_))),
                "variant screen_type {variant} must be rejected"
            );
        }
        assert!(matches!(
            parse_vision_gate_json(r#"{"screen_type":"lockscreen","ocr_text":"","scene":"x"}"#),
            Err(InferenceError::Parse(_))
        ));
        assert!(matches!(
            parse_vision_gate_json(
                r#"{"screen_type":"lockscreen","discard_reason":null,"ocr_text":"","scene":"x","extra":true}"#
            ),
            Err(InferenceError::Parse(_))
        ));
    }

    #[test]
    fn prose_only_is_a_parse_error() {
        assert!(matches!(
            parse_llm_json("I can't help with that."),
            Err(InferenceError::Parse(_))
        ));
        assert!(matches!(
            parse_vision_gate_json("not json"),
            Err(InferenceError::Parse(_))
        ));
    }

    #[test]
    fn salvage_recovers_truncated_gate_with_clean_prefix() {
        // Decode cap hit mid-ocr_text: screen_type/discard_reason/scene
        // parsed cleanly, ocr_text is cut -> close the string/object and
        // keep the partial gate instead of dropping to None.
        let truncated = r#"{"screen_type":"useful_content","discard_reason":null,"scene":"A packing list.","ocr_text":"Tent\nSun"#;
        let gate = salvage_truncated_vision_gate(truncated).expect("salvaged gate");
        assert_eq!(gate.screen_type, ScreenType::UsefulContent);
        assert_eq!(gate.discard_reason, None);
        assert_eq!(gate.scene, "A packing list.");
        assert_eq!(gate.ocr_text, "Tent\nSun");
        assert!(gate.keep_image());

        // Truncation right after a clean scene also salvages (empty ocr).
        let gate = salvage_truncated_vision_gate(
            r#"{"screen_type":"lockscreen","discard_reason":"Phone lockscreen","scene":"A clock"#,
        )
        .expect("salvaged lockscreen");
        assert_eq!(gate.screen_type, ScreenType::Lockscreen);
        assert_eq!(gate.scene, "A clock");
        assert_eq!(gate.ocr_text, "");

        // Trailing partial escape sequence (lone backslash) is dropped.
        let gate = salvage_truncated_vision_gate(
            r#"{"screen_type":"useful_content","discard_reason":null,"scene":"s","ocr_text":"ab\"#,
        )
        .expect("salvaged partial escape");
        assert_eq!(gate.ocr_text, "ab");

        // Prose prefix around the object is skipped by the brace scan.
        let gate = salvage_truncated_vision_gate(
            r#"Sure! {"screen_type":"homescreen","discard_reason":null,"scene":"Home"#,
        )
        .expect("salvaged with prefix");
        assert_eq!(gate.screen_type, ScreenType::Homescreen);
    }

    #[test]
    fn salvage_accepts_whitespace_after_colon() {
        // Pretty-printed gate JSON: whitespace after each ':' must not
        // poison the field-value match.
        let spaced = r#"{
  "screen_type": "useful_content",
  "discard_reason": null,
  "scene": "A packing list.",
  "ocr_text": "Tent
Sun"#;
        let gate = salvage_truncated_vision_gate(spaced).expect("salvaged spaced gate");
        assert_eq!(gate.screen_type, ScreenType::UsefulContent);
        assert_eq!(gate.discard_reason, None);
        assert_eq!(gate.scene, "A packing list.");
        assert_eq!(gate.ocr_text, "Tent\nSun");
    }

    #[test]
    fn salvage_rejects_missing_or_invalid_screen_type() {
        // Truncated before/concurrently with screen_type: no salvage.
        assert!(salvage_truncated_vision_gate(r#"{"screen_type":"lockscr"#).is_none());
        assert!(salvage_truncated_vision_gate(r#"{"screen"#).is_none());
        assert!(salvage_truncated_vision_gate("{}").is_none());
        assert!(salvage_truncated_vision_gate("no object").is_none());
        // Invalid/retired class labels are never salvaged into a gate.
        assert!(
            salvage_truncated_vision_gate(
                r#"{"screen_type":"essencia_ui","discard_reason":null,"scene":"s","ocr_text":"t"#
            )
            .is_none()
        );
        assert!(
            salvage_truncated_vision_gate(
                r#"{"screen_type":"widget","discard_reason":null,"scene":"s"#
            )
            .is_none()
        );
        // Unknown keys make the object untrustworthy.
        assert!(
            salvage_truncated_vision_gate(r#"{"screen_type":"lockscreen","extra":1,"scene":"s"#)
                .is_none()
        );
    }

    #[test]
    fn false_discard_rescued_by_url_marker() {
        // Small model read a real repo URL into ocr_text but still
        // emitted lockscreen — the deterministic guard must keep it.
        let gate = VisionGate {
            screen_type: ScreenType::Lockscreen,
            discard_reason: Some("Phone lockscreen".to_owned()),
            ocr_text: "Repo: https://github.com/the-shop/mitnc".to_owned(),
            scene: "A phone lock screen".to_owned(),
        };
        assert!(gate.is_likely_false_discard());
        assert!(gate.keep_image());
        assert!(gate.is_useful_content());
        assert_eq!(gate.normalized_discard_reason(), None);
    }

    #[test]
    fn false_discard_rescued_by_dense_prose() {
        // 4+ lines of real post prose (>160 chars) with a neutral scene:
        // the prose path alone must rescue a lockscreen mislabel.
        let gate = VisionGate {
            screen_type: ScreenType::Lockscreen,
            discard_reason: None,
            ocr_text: "MIT is a permissive license that allows\ncommercial use, modification, and distribution\nof the software with minimal restrictions.\nThe shop is open-sourcing its tooling."
                .to_owned(),
            scene: "A screenshot".to_owned(),
        };
        assert!(gate.is_likely_false_discard());
        assert!(gate.keep_image());
    }

    #[test]
    fn false_discard_rescued_by_scene_content() {
        // Homescreen label but the scene names real app/web content and
        // omits lock/home wording: rescued even with short ocr_text.
        let gate = VisionGate {
            screen_type: ScreenType::Homescreen,
            discard_reason: None,
            ocr_text: "MIT license".to_owned(),
            scene: "A dark-mode Reddit post discussing an MIT license".to_owned(),
        };
        assert!(gate.is_likely_false_discard());
        assert!(gate.keep_image());
    }

    #[test]
    fn true_lockscreen_still_discarded() {
        // Clock/date/battery chrome only: no prose, no URL, scene confirms
        // the lockscreen label — must keep discarding.
        let gate = VisionGate {
            screen_type: ScreenType::Lockscreen,
            discard_reason: Some("Phone lockscreen".to_owned()),
            ocr_text: "11:57\nFri, Dec 20\n5G".to_owned(),
            scene: "A phone lock screen showing 11:57 and Friday".to_owned(),
        };
        assert!(!gate.is_likely_false_discard());
        assert!(!gate.keep_image());
        assert_eq!(
            gate.normalized_discard_reason().as_deref(),
            Some("Phone lockscreen")
        );
    }

    #[test]
    fn true_homescreen_still_discarded() {
        // App-icon labels only: fewer than 4 prose lines, scene confirms
        // the homescreen label — must keep discarding.
        let gate = VisionGate {
            screen_type: ScreenType::Homescreen,
            discard_reason: Some("Phone homescreen".to_owned()),
            ocr_text: "Photos\nSettings\nChrome".to_owned(),
            scene: "Android home screen with app icons".to_owned(),
        };
        assert!(!gate.is_likely_false_discard());
        assert!(!gate.keep_image());
    }
}
