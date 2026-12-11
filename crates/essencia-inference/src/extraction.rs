//! Structured model output types and parsing.
//!
//! Ported from Essencia Desktop `src/integrations/ai/mod.rs` +
//! `llm.rs` (same project, GPL-3.0): [`LlmExtraction`] schema and the
//! defensive `parse_llm_json` cleanup (think-block strip, markdown
//! fence strip, brace-span extraction) that small local models need.

use serde::{Deserialize, Serialize};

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
}

/// Vision relevance gate plus structured extraction returned by the
/// local multimodal model. `keep_image == false` marks media the
/// pipeline should drop (lockscreen, homescreen, the Essencia window
/// itself, or a screen unrelated to the user's note).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LlmExtraction {
    /// `false` when the image should be discarded.
    #[serde(default = "keep_image_kept")]
    pub keep_image: bool,
    /// Short human reason recorded when the image is discarded.
    #[serde(default)]
    pub discard_reason: Option<String>,
    /// Extraction title.
    #[serde(default)]
    pub title: String,
    /// Extraction summary line.
    #[serde(default)]
    pub summary: String,
    /// Short topical tags.
    #[serde(default)]
    pub tags: Vec<String>,
    /// To-do candidates found in the note (natural-language due text).
    #[serde(default)]
    pub extracted_tasks: Vec<ExtractedTaskCandidate>,
}

fn keep_image_kept() -> bool {
    true
}

/// A single to-do candidate extracted by the local model.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExtractedTaskCandidate {
    /// Task title.
    #[serde(default)]
    pub title: String,
    /// Natural-language due hint such as `tomorrow 14:00` or `friday`.
    #[serde(default)]
    pub due_text: Option<String>,
}

/// Parse the model's reply: strips a stray `<think>...</think>` block
/// (Qwen 3.5 leaks it even with thinking disabled), optional
/// ```` ```json ... ``` ```` fences and surrounding prose, then reads
/// the JSON object.
pub fn parse_llm_json(raw: &str) -> Result<LlmExtraction, InferenceError> {
    let candidate = extract_json_object(raw).ok_or_else(|| {
        InferenceError::Parse("no JSON object found in the model output".to_owned())
    })?;
    serde_json::from_str::<LlmExtraction>(candidate)
        .map_err(|err| InferenceError::Parse(format!("model JSON did not match the schema: {err}")))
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

    const SAMPLE: &str = r#"{"keep_image": true, "discard_reason": null, "title": "Wireframe review", "summary": "Notes on the desk blueprint.", "tags": ["design", "studio"], "extracted_tasks": [{"title": "Email the studio", "due_text": "tomorrow 14:00"}]}"#;

    #[test]
    fn plain_and_fenced_json_parse() {
        let e = parse_llm_json(SAMPLE).expect("plain");
        assert!(e.keep_image);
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
    fn discard_gate_and_defaults() {
        let raw = r#"{"keep_image": false, "discard_reason": "lockscreen", "title": "Coffee run", "summary": "Buy coffee beans.", "tags": [], "extracted_tasks": []}"#;
        let e = parse_llm_json(raw).expect("discard");
        assert!(!e.keep_image);
        assert_eq!(e.discard_reason.as_deref(), Some("lockscreen"));

        let minimal: LlmExtraction = serde_json::from_str(r#"{"title": "Note"}"#).expect("minimal");
        assert!(minimal.keep_image);
        assert!(minimal.extracted_tasks.is_empty());
    }

    #[test]
    fn prose_only_is_a_parse_error() {
        assert!(matches!(
            parse_llm_json("I can't help with that."),
            Err(InferenceError::Parse(_))
        ));
    }
}
