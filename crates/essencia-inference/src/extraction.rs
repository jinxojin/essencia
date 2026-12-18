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
/// Any unrecognized string deserializes to `Unknown`, which the deterministic
/// gate discards as an unrelated screen (desktop parity).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum ScreenType {
    #[serde(rename = "lockscreen")]
    Lockscreen,
    #[serde(rename = "homescreen")]
    Homescreen,
    #[serde(rename = "essencia_ui")]
    EssenciaUi,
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
            Self::EssenciaUi => "essencia_ui",
            Self::UsefulContent => "useful_content",
            Self::Unknown => "unknown",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "lockscreen" => Some(Self::Lockscreen),
            "homescreen" => Some(Self::Homescreen),
            "essencia_ui" => Some(Self::EssenciaUi),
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
        Ok(Self::parse(&raw).unwrap_or(Self::Unknown))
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
        matches!(self.screen_type, ScreenType::UsefulContent)
    }

    pub fn keep_image(&self) -> bool {
        self.is_useful_content()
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
                        ScreenType::EssenciaUi => "Essencia app window",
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
        summary: payload.summary,
        tags: payload.tags,
        extracted_tasks: payload.extracted_tasks,
    })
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

fn extract_json_object(raw: &str) -> Option<&str> {
    let mut text = raw.trim();
    if let Some(stripped) = strip_think_block(text) {
        text = stripped;
    }
    if let Some(fenced) = strip_markdown_fence(text) {
        text = fenced;
    }
    let start = text.find('{')?;
    let end = text.rfind('}')?;
    if end < start {
        return None;
    }
    Some(&text[start..=end])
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
    fn think_block_is_stripped() {
        let leaked = format!("<think>Let me look at the screen.</think>\n```json\n{SAMPLE}\n```");
        assert_eq!(
            parse_llm_json(&leaked).expect("think+fence").title,
            "Wireframe review"
        );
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
        let unknown = parse_vision_gate_json(
            r#"{"screen_type":"unknown","discard_reason":null,"ocr_text":"","scene":"x"}"#,
        )
        .expect("unknown screen type still parses to a discard decision");
        assert_eq!(unknown.screen_type, ScreenType::Unknown);
        assert!(!unknown.keep_image());
        assert_eq!(
            unknown.normalized_discard_reason().as_deref(),
            Some("Unrelated screen")
        );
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
}
