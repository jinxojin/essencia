//! Capture processing pipeline: modes, backend attempts, extraction
//! application, and the deterministic fallback.
//!
//! Ported from Essencia Desktop `src/services/ai.rs` (same project,
//! GPL-3.0) with mobile adaptations (ADR-0008):
//! - synchronous backend trait (native runtimes block; no HTTP layer),
//! - image discard is *reported* (`ai_discarded_image`), not performed
//!   here — the bridge deletes the blob file so this crate stays pure,
//! - tags normalize through `essencia-core` (cap 8, the mobile schema
//!   authority) instead of desktop's cap-12 helper.
//!
//! Desktop behavior preserved: utterance is typed text else transcript;
//! degraded attempt ladder; on any model failure the deterministic chrono
//! fallback runs (`ai_status = "fallback"`); image-only captures never
//! discard their image; voice-no-speech captures get the honest label;
//! verb-only and split list tasks are post-processed deterministically.
//! Mobile adaptation (vision-first hand-off): with an image present the
//! Stage 1 Vision Gate runs before transcription and its useful-content
//! OCR seeds whisper's initial prompt via [`whisper_ocr_hint`].

use chrono::{Datelike, NaiveDate, NaiveDateTime, NaiveTime};
use essencia_core::domain::{TaskStatus, normalize_tags};
use std::sync::Mutex;

use crate::datetime::{format_local_iso, format_relative_label, is_overdue, parse_due_input};
use crate::extraction::{
    ExtractedTaskCandidate, InferenceError, LlmExtraction, NO_SPEECH_TITLE, ScreenType, VisionGate,
    parse_llm_json, parse_vision_gate_json, salvage_truncated_vision_gate,
};
use crate::prompt::{
    EXTRACTION_TEMPERATURE, ExtractionRequest, VISION_GATE_PROMPT, VISION_GATE_USER_PROMPT,
    attempt_ladder, system_prompt_with_extra_instructions,
};

/// AI status label set while a capture is being processed.
pub const AI_STATUS_PROCESSING: &str = "processing";
/// AI status label when a local model extraction succeeded.
pub const AI_STATUS_COMPLETED: &str = "completed";
/// AI status label when the deterministic fallback ran.
pub const AI_STATUS_FALLBACK: &str = "fallback";
/// AI status label for never-processed captures (core default).
pub const AI_STATUS_IDLE: &str = "idle";

/// Last Stage 1 Vision Gate metadata for the debug capture harness:
/// the screen-type label, the normalized discard reason, the OCR
/// character count, and whether useful-content OCR seeded whisper's
/// initial prompt. Metadata only — never raw OCR text, scene prose,
/// transcripts, or user content. [`process_capture`] overwrites the
/// snapshot on every run that has an image; the harness resets before
/// a run and reads after, so values describe the latest Stage 1.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PipelineTelemetry {
    pub screen_type: Option<String>,
    pub discard_reason: Option<String>,
    pub ocr_chars: Option<u32>,
    pub ocr_seeded_whisper: bool,
    /// Stage 2 extraction calls this run made: `0` when Stage 2 was
    /// short-circuited (lockscreen discard / empty utterance), `1` on the
    /// fast path, `2` after a grammar-enforced retry. Recorded by
    /// [`record_stage2_attempts`] once [`run_text_extraction`] finishes.
    pub stage2_attempts: u32,
}

static LAST_PIPELINE_RUN: Mutex<Option<PipelineTelemetry>> = Mutex::new(None);

/// Store the latest Stage 1 gate metadata (debug harness only reads it).
pub fn record_pipeline_telemetry(telemetry: PipelineTelemetry) {
    if let Ok(mut slot) = LAST_PIPELINE_RUN.lock() {
        *slot = Some(telemetry);
    }
}

/// The latest recorded Stage 1 telemetry, or `None` when no image run
/// happened since the last [`reset_pipeline_telemetry`].
pub fn last_pipeline_telemetry() -> Option<PipelineTelemetry> {
    LAST_PIPELINE_RUN
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .clone()
}

/// Record the Stage 2 extraction attempt count into the current snapshot
/// once [`run_text_extraction`] finishes (both engines report the same
/// honest number: 0 on a short-circuit, 1 fast path, 2 grammar retry).
fn record_stage2_attempts(attempts: u32) {
    if let Ok(mut slot) = LAST_PIPELINE_RUN.lock() {
        match slot.as_mut() {
            Some(telemetry) => telemetry.stage2_attempts = attempts,
            None => {
                *slot = Some(PipelineTelemetry {
                    screen_type: None,
                    discard_reason: None,
                    ocr_chars: None,
                    ocr_seeded_whisper: false,
                    stage2_attempts: attempts,
                });
            }
        }
    }
}

/// Clear the snapshot so the next read cannot mistake stale metadata
/// for a fresh Stage 1.
pub fn reset_pipeline_telemetry() {
    if let Ok(mut slot) = LAST_PIPELINE_RUN.lock() {
        *slot = None;
    }
}

const UNTITLED_LABEL: &str = "Quick capture";
const NO_DUE_LABEL: &str = "No due date";
/// Honest title/summary for a voice capture whose audio carried no speech.
pub const VOICE_NO_SPEECH_LABEL: &str = "Voice memo (no speech detected)";
/// Longest natural due phrase, in words (`"next friday 9 am"`).
const MAX_DUE_WORDS: usize = 4;
/// Stage 1 Vision Gate emits four short fields (scene + key OCR); cap
/// decode at 512 so a looping 0.8B model cannot burn the full user token
/// budget while leaving room for dense OCR before truncation.
pub const VISION_GATE_MAX_TOKENS: u32 = 512;
/// Stage 2 extraction cap when reasoning is off; reasoning mode keeps the
/// user's configured `max_tokens`.
pub const EXTRACTION_MAX_TOKENS: u32 = 512;

/// Per-stage generation cap applied as `min(config.max_tokens, cap)`.
pub fn stage_max_tokens_cap(is_vision_gate: bool, enable_reasoning: bool) -> Option<u32> {
    if is_vision_gate {
        Some(VISION_GATE_MAX_TOKENS)
    } else if !enable_reasoning {
        Some(EXTRACTION_MAX_TOKENS)
    } else {
        None
    }
}

/// Which inputs a capture carries (desktop quick-capture combos).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CaptureMode {
    TextOnly,
    VoiceOnly,
    ImageOnly,
    TextVoice,
    TextImage,
    VoiceImage,
    TextVoiceImage,
}

impl CaptureMode {
    /// Mode from raw presence: non-blank typed text, an audio path,
    /// and an image path.
    pub fn from_input(has_text: bool, has_audio: bool, has_image: bool) -> Self {
        match (has_text, has_audio, has_image) {
            (true, true, true) => Self::TextVoiceImage,
            (true, true, false) => Self::TextVoice,
            (true, false, true) => Self::TextImage,
            (true, false, false) => Self::TextOnly,
            (false, true, true) => Self::VoiceImage,
            (false, true, false) => Self::VoiceOnly,
            (false, false, true) => Self::ImageOnly,
            (false, false, false) => Self::TextOnly,
        }
    }

    /// Stable wire label for diagnostics/UI.
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::TextOnly => "text",
            Self::VoiceOnly => "voice",
            Self::ImageOnly => "image",
            Self::TextVoice => "text+voice",
            Self::TextImage => "text+image",
            Self::VoiceImage => "voice+image",
            Self::TextVoiceImage => "text+voice+image",
        }
    }
}

/// One capture ready for processing. Paths are *resolved local files*
/// (the bridge maps blob hashes to `filesDir/blobs/<hash>`).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct CapturePipelineInput {
    pub capture_id: String,
    /// Typed note text (may be empty for voice/image-only captures).
    pub text: String,
    /// Local screenshot/image file path, if one was captured.
    pub image_path: Option<String>,
    /// Local WAV audio path, if a voice note was recorded.
    pub audio_path: Option<String>,
    /// User extra instructions appended to the built-in extraction
    /// prompt (ADR-0084); empty = built-in prompt only.
    pub extra_instructions: String,
    /// Sampling temperature for extraction; non-finite values fall
    /// back to [`EXTRACTION_TEMPERATURE`] and finite values are
    /// clamped to `0.0..=1.0` in `process_capture`.
    pub temperature: f32,
    /// Whether the native prompt leaves the thinking block open
    /// (ADR-0098 reasoning toggle; always false for Lite).
    pub enable_reasoning: bool,
}

/// A task extracted by the pipeline, due resolved against the clock.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExtractedTaskSpec {
    pub title: String,
    /// Relative due label (`Tomorrow 14:00`), raw hint, or `No due date`.
    pub due_label: String,
    /// Structured floating-local due timestamp, when resolvable.
    pub due_at: Option<String>,
    pub status: TaskStatus,
}

/// Fully processed capture handed back to the apply layer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CapturePipelineOutput {
    pub capture_id: String,
    /// Clean display title.
    pub title: String,
    /// Summary line.
    pub summary: String,
    /// Full body (user text plus transcript when present).
    pub body: String,
    /// Whisper transcript when audio was transcribed.
    pub transcript: Option<String>,
    /// Kept image path; `None` when discarded or never present.
    pub image_path: Option<String>,
    /// Pipeline status (`completed` or `fallback`).
    pub ai_status: String,
    /// `true` when the pipeline judged the image irrelevant (the
    /// apply layer deletes the blob file).
    pub ai_discarded_image: bool,
    /// Normalized topical tags (core rules: lowercase, deduped, cap 8).
    pub tags: Vec<String>,
    /// Structured task candidates with resolved due dates.
    pub extracted_tasks: Vec<ExtractedTaskSpec>,
    /// The mode this capture was processed in.
    pub mode: CaptureMode,
}

/// Synchronous inference backend (native runtimes block; callers run
/// this on a worker thread). `extract` returns the model's raw reply
/// text; parsing/retries live in [`process_capture`].
pub trait InferenceBackend {
    /// One extraction attempt. Errors classified `Rejected` degrade to
    /// the next ladder attempt; `Parse`/`Unavailable`/`Io` stop here.
    fn extract(&mut self, request: &ExtractionRequest) -> Result<String, InferenceError>;
    /// Transcribe a WAV file to text. Blank audio is an error, never
    /// an empty success (desktop whisper parity). `initial_prompt` is the
    /// optional OCR-seeded whisper hint from the vision-first hand-off
    /// (only useful-content Stage 1 OCR produces one); native backends
    /// drop it when the audio carries no speech energy.
    fn transcribe(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
    ) -> Result<String, InferenceError>;
}

/// Honest placeholder for when no native engine is compiled or no
/// model is selected (see ADR-0008): every call is unavailable, so
/// processing deterministically uses the fallback (real titles/due
/// extraction, never fake AI output).
#[derive(Debug, Default)]
pub struct UnavailableBackend;

impl InferenceBackend for UnavailableBackend {
    fn extract(&mut self, _request: &ExtractionRequest) -> Result<String, InferenceError> {
        Err(InferenceError::Unavailable(
            "native inference engine not installed yet".to_owned(),
        ))
    }

    fn transcribe(
        &mut self,
        _wav_path: &str,
        _initial_prompt: Option<&str>,
    ) -> Result<String, InferenceError> {
        Err(InferenceError::Unavailable(
            "speech engine not installed yet".to_owned(),
        ))
    }
}

/// Longest whisper initial-prompt hint handed to the speech engine
/// (vision-first hand-off): enough OCR vocabulary to steer decoding
/// without bloating the prompt (~160–180 chars, clamped on a word
/// boundary by [`whisper_ocr_hint`]).
const WHISPER_HINT_MAX_CHARS: usize = 170;

/// OCR text from the Stage 1 Vision Gate turned into a whisper initial
/// prompt hint: whitespace/newlines cleaned, repeated lines and tokens
/// deduplicated (OCR loops are common), clamped to
/// [`WHISPER_HINT_MAX_CHARS`] on a word boundary. `None` when nothing
/// usable remains so callers pass it straight through as `Option<&str>`.
pub fn whisper_ocr_hint(ocr_text: &str) -> Option<String> {
    let mut lines: Vec<String> = Vec::new();
    for line in ocr_text.lines() {
        let cleaned = line.split_whitespace().collect::<Vec<_>>().join(" ");
        if cleaned.is_empty() || lines.last().is_some_and(|last| *last == cleaned) {
            continue;
        }
        lines.push(cleaned);
    }
    let mut tokens: Vec<String> = Vec::new();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();
    for line in &lines {
        for token in line.split(' ') {
            if seen.insert(token.to_ascii_lowercase()) {
                tokens.push(token.to_owned());
            }
        }
    }
    let mut hint = tokens.join(" ");
    if hint.len() > WHISPER_HINT_MAX_CHARS {
        // Clamp on a word boundary: back off to a char boundary, and if
        // the cut lands inside a word (alphanumeric on both sides) drop
        // the partial word entirely.
        let mut end = WHISPER_HINT_MAX_CHARS;
        while end > 0 && !hint.is_char_boundary(end) {
            end -= 1;
        }
        let before_is_word = hint[..end]
            .chars()
            .next_back()
            .is_some_and(|c| !c.is_whitespace());
        let after_is_word = hint[end..]
            .chars()
            .next()
            .is_some_and(|c| !c.is_whitespace());
        if before_is_word && after_is_word {
            end = hint[..end].rfind(' ').unwrap_or(end);
        }
        hint.truncate(end);
    }
    let hint = hint.trim();
    if hint.is_empty() {
        None
    } else {
        Some(hint.to_owned())
    }
}

/// Process one capture end-to-end (Stage 1 Vision Gate for images first —
/// its OCR seeds whisper's initial prompt when audio is also present →
/// transcribe → pre-LLM non-speech gate (no image) → user-intent override
/// → Stage 2 Prompt v8b text pass → deterministic post-processing),
/// mirroring desktop `LocalAiProcessor`.
pub fn process_capture(
    input: &CapturePipelineInput,
    backend: &mut dyn InferenceBackend,
    now: NaiveDateTime,
) -> CapturePipelineOutput {
    let mode = CaptureMode::from_input(
        !input.text.trim().is_empty(),
        input.audio_path.is_some(),
        input.image_path.is_some(),
    );
    let had_image = input.image_path.is_some();
    let temperature = if input.temperature.is_finite() {
        input.temperature.clamp(0.0, 1.0)
    } else {
        EXTRACTION_TEMPERATURE
    };

    // Vision-first: with an image present, Stage 1 runs before
    // transcription so its OCR can seed whisper's initial prompt (exact
    // names/codes the phonetic ASR would otherwise misspell). Only
    // useful-content OCR seeds; lockscreen/homescreen/app-UI OCR seeds
    // nothing. A rejected/unparseable gate degrades honestly to the
    // text-only Stage 2 pass with the image kept (a text-only success
    // cannot judge image relevance).
    let vision_gate = if had_image {
        input
            .image_path
            .as_deref()
            .and_then(|image_path| run_vision_gate(backend, image_path, temperature))
    } else {
        None
    };
    let whisper_hint = vision_gate
        .as_ref()
        .filter(|gate| gate.is_useful_content())
        .and_then(|gate| whisper_ocr_hint(&gate.ocr_text));
    // Debug harness Stage 1 telemetry (metadata only — never raw OCR
    // text, scene, or transcript): recorded before any short-circuit
    // return so a discarded image still reports its gate verdict.
    // stage2_attempts starts at 0 (no Stage 2 call yet); a completed
    // Stage 2 pass overwrites it via record_stage2_attempts().
    record_pipeline_telemetry(PipelineTelemetry {
        screen_type: vision_gate
            .as_ref()
            .map(|gate| gate.screen_type.as_str().to_owned()),
        discard_reason: vision_gate
            .as_ref()
            .and_then(|gate| gate.normalized_discard_reason()),
        ocr_chars: vision_gate
            .as_ref()
            .map(|gate| gate.ocr_text.chars().count() as u32),
        // Honest seeding: the OCR hint only reaches whisper when this
        // capture actually carries audio to transcribe.
        ocr_seeded_whisper: input.audio_path.is_some() && whisper_hint.is_some(),
        stage2_attempts: 0,
    });
    let transcript = input
        .audio_path
        .as_deref()
        .and_then(|path| backend.transcribe(path, whisper_hint.as_deref()).ok())
        .map(|text| text.trim().to_owned())
        .filter(|text| !text.is_empty());
    let utterance = utterance_text(&input.text, transcript.as_deref());
    // Stage 2 utterance sanitization: with an image attached, a bracket-only
    // audio transcript ("[BLANK_AUDIO]") carries no spoken words, so hand
    // Stage 2 an empty utterance — for the discarded-image empty-utterance
    // short-circuit and for prompt construction (clean image-only context,
    // never the bracket marker). The raw transcript stays intact for the
    // audio player UI.
    let stage2_base =
        if had_image && input.text.trim().is_empty() && is_non_speech_transcript(&utterance) {
            String::new()
        } else {
            utterance.clone()
        };

    // Pre-LLM bracket-only non-speech gate: "[Music]" / "[BLANK_AUDIO]" /
    // "[silence]" with no image carry no spoken words, so skip the model
    // entirely (it narrates/hallucinates intent for them) and return the
    // deterministic no-speech result. Any code or word outside brackets
    // ("e6d4-0638", "[Music] call mom") is a normal capture.
    if let Some(extraction) = pre_llm_non_speech_gate(&utterance, had_image) {
        return from_extraction(input, extraction, transcript, &utterance, now, mode);
    }

    let system_prompt = system_prompt_with_extra_instructions(&input.extra_instructions);

    // Explicit user intent overrides a Stage 1 discard class: a note that
    // names visual content ("save this", "look at this screen") keeps the
    // image and folds Stage 1 scene/OCR into Stage 2.
    let vision_gate = override_gate_for_user_intent(vision_gate, &utterance);
    // A discarded image-only capture has no user text to extract: Stage 1
    // already gave the scene and discard reason, so short-circuit Stage 2
    // (never spend a second LLM call on a lockscreen).
    if stage2_base.trim().is_empty()
        && let Some(gate) = vision_gate.as_ref()
        && !gate.keep_image()
    {
        let discard_reason = gate.normalized_discard_reason();
        let title = discard_reason
            .clone()
            .unwrap_or_else(|| "Discarded screenshot".to_owned());
        let extraction = LlmExtraction {
            keep_image: false,
            discard_reason,
            title,
            summary: ensure_trailing_period(&gate.scene),
            tags: Vec::new(),
            extracted_tasks: Vec::new(),
        };
        return from_extraction(input, extraction, transcript, &utterance, now, mode);
    }
    let stage2_utterance = match &vision_gate {
        Some(gate) => gate.stage2_text(&stage2_base),
        None => stage2_base,
    };
    // Empty-Stage-2 guard: an image capture with no spoken words and no
    // Stage 1 scene/OCR content has nothing to extract. Never spend a
    // Stage 2 call on an empty utterance: keep the image and label it
    // honestly (matches the bench harness `run_case` guard).
    if had_image && stage2_utterance.trim().is_empty() {
        let extraction = LlmExtraction {
            keep_image: true,
            discard_reason: None,
            title: "Screenshot captured".to_owned(),
            summary: "Screenshot captured.".to_owned(),
            tags: Vec::new(),
            extracted_tasks: Vec::new(),
        };
        return from_extraction(input, extraction, transcript, &utterance, now, mode);
    }

    // Stage 2: Prompt v8b text extraction pass (never attaches the image;
    // Stage 1 gate context is folded into the text when useful).
    let (extraction_result, stage2_attempts) = run_text_extraction(
        backend,
        &system_prompt,
        &stage2_utterance,
        temperature,
        input.enable_reasoning,
    );
    record_stage2_attempts(stage2_attempts);

    match extraction_result {
        Some(mut extraction) => {
            if had_image {
                let (keep_image, discard_reason) = match &vision_gate {
                    Some(gate) => (gate.keep_image(), gate.normalized_discard_reason()),
                    None => (true, None),
                };
                extraction.keep_image = keep_image;
                extraction.discard_reason = discard_reason;
            }
            from_extraction(input, extraction, transcript, &utterance, now, mode)
        }
        None => {
            let mut out = fallback_output(input, &utterance, transcript, now, mode);
            if had_image && vision_gate.as_ref().is_some_and(|gate| !gate.keep_image()) {
                out.image_path = None;
                out.ai_discarded_image = true;
            }
            out
        }
    }
}

/// Deterministic pre-LLM non-speech gate: only bracket tokens and
/// whitespace in the text, with no image attached. Returns the complete
/// no-speech extraction (keep_image false, discard_reason None).
pub fn pre_llm_non_speech_gate(text: &str, has_image: bool) -> Option<LlmExtraction> {
    if has_image || !is_non_speech_transcript(text) {
        return None;
    }
    Some(LlmExtraction::no_speech())
}

/// Deterministic user-intent override for the Stage 1 Vision Gate: when the
/// gate discarded the image but the user's own text explicitly references
/// visual/screen content, force the gate to keep (useful_content, no
/// discard reason) so Stage 1 scene/OCR still flow into Stage 2.
fn override_gate_for_user_intent(gate: Option<VisionGate>, user_text: &str) -> Option<VisionGate> {
    let discards = gate.as_ref().is_some_and(|gate| !gate.keep_image());
    if discards && user_references_visual(user_text) {
        gate.map(|gate| VisionGate {
            screen_type: ScreenType::UsefulContent,
            discard_reason: None,
            ..gate
        })
    } else {
        gate
    }
}

/// True when the user's text explicitly references visual/screen content.
/// Case-insensitive whole-word/phrase matching over a fixed term list
/// (no substring hits inside larger words, e.g. "screensaver" does not
/// match "screen"). Deterministic; no model involved.
pub fn user_references_visual(text: &str) -> bool {
    const VISUAL_TERMS: &[&str] = &[
        "screenshot",
        "screen",
        "widget",
        "widgets",
        "photo",
        "image",
        "picture",
        "wallpaper",
        "homescreen",
        "home screen",
        "lockscreen",
        "lock screen",
        "layout",
        "theme",
        "icon",
        "icons",
        "look at",
        "save this",
        "this list",
        "this page",
        "this screen",
    ];
    let haystack = text.to_ascii_lowercase();
    VISUAL_TERMS
        .iter()
        .any(|term| contains_whole_phrase(&haystack, term))
}

fn contains_whole_phrase(haystack: &str, phrase: &str) -> bool {
    let mut start = 0;
    while let Some(offset) = haystack[start..].find(phrase) {
        let from = start + offset;
        let to = from + phrase.len();
        let before_is_word = haystack[..from]
            .chars()
            .next_back()
            .is_some_and(|c| c.is_alphanumeric());
        let after_is_word = haystack[to..]
            .chars()
            .next()
            .is_some_and(|c| c.is_alphanumeric());
        if !before_is_word && !after_is_word {
            return true;
        }
        start = from + 1;
    }
    false
}

fn run_vision_gate(
    backend: &mut dyn InferenceBackend,
    image_path: &str,
    temperature: f32,
) -> Option<VisionGate> {
    let mut corrected = false;
    for attempt in attempt_ladder(false) {
        // Retry keeps the user text completely untouched: the grammar
        // sampler alone enforces valid JSON, so the model never sees a
        // "not valid JSON" scold that could perturb extraction.
        let user_text = VISION_GATE_USER_PROMPT.to_owned();
        loop {
            let request = ExtractionRequest {
                system_prompt: VISION_GATE_PROMPT.to_owned(),
                user_text: user_text.clone(),
                image_path: Some(image_path.to_owned()),
                extended: attempt.extended,
                temperature,
                enable_reasoning: false,
                // Fast path skips the 248k-vocab grammar scan; retry turns it on.
                enforce_grammar: corrected,
                max_tokens_cap: stage_max_tokens_cap(true, false),
            };
            match backend.extract(&request) {
                Ok(raw) => match parse_vision_gate_json(&raw) {
                    Ok(gate) => return Some(gate),
                    Err(_) => {
                        // Grammar-enforced retry already failed strict
                        // parsing (typically the decode cap hit mid
                        // ocr_text): salvage the cleanly parsed prefix
                        // instead of dropping the gate.
                        if corrected && let Some(gate) = salvage_truncated_vision_gate(&raw) {
                            return Some(gate);
                        }
                        if corrected {
                            return None;
                        }
                        corrected = true;
                    }
                },
                Err(InferenceError::Rejected(_)) => break,
                Err(_) => return None,
            }
        }
    }
    None
}

/// One Stage 2 extraction pass over the attempt ladder. Returns the parsed
/// extraction (or `None` on fail-open) plus the honest count of
/// `backend.extract` calls this pass made (1 fast path, 2 after a
/// grammar-enforced retry), recorded by the caller via
/// [`record_stage2_attempts`].
fn run_text_extraction(
    backend: &mut dyn InferenceBackend,
    system_prompt: &str,
    utterance: &str,
    temperature: f32,
    enable_reasoning: bool,
) -> (Option<LlmExtraction>, u32) {
    let mut corrected = false;
    let mut attempts = 0u32;
    for attempt in attempt_ladder(false) {
        // Retry keeps the utterance completely untouched (grammar sampler
        // enforces valid JSON on the corrected attempt).
        let user_text = utterance.to_owned();
        loop {
            let request = ExtractionRequest {
                system_prompt: system_prompt.to_owned(),
                user_text: user_text.clone(),
                image_path: None,
                extended: attempt.extended,
                temperature,
                enable_reasoning,
                // Fast path skips the 248k-vocab grammar scan; retry turns it on.
                enforce_grammar: corrected,
                max_tokens_cap: stage_max_tokens_cap(false, enable_reasoning),
            };
            attempts += 1;
            match backend.extract(&request) {
                Ok(raw) => match parse_llm_json(&raw) {
                    Ok(extraction) => return (Some(extraction), attempts),
                    Err(_) => {
                        if corrected {
                            return (None, attempts);
                        }
                        corrected = true;
                    }
                },
                Err(InferenceError::Rejected(_)) => break,
                Err(_) => return (None, attempts),
            }
        }
    }
    (None, attempts)
}

/// Deterministic chrono-based extraction used when no local model is
/// reachable (or none is installed yet): cleans a title from reminder
/// phrasing, finds a natural due phrase, resolves it. Model-free.
pub fn fallback_process(input: &CapturePipelineInput, now: NaiveDateTime) -> CapturePipelineOutput {
    let mode = CaptureMode::from_input(
        !input.text.trim().is_empty(),
        input.audio_path.is_some(),
        input.image_path.is_some(),
    );
    fallback_output(input, input.text.trim(), None, now, mode)
}

fn fallback_output(
    input: &CapturePipelineInput,
    utterance: &str,
    transcript: Option<String>,
    now: NaiveDateTime,
    mode: CaptureMode,
) -> CapturePipelineOutput {
    let due = find_due_phrase(utterance, now);
    // Voice-only capture with no transcript: label honestly rather
    // than pretending a title was extracted.
    let title = if input.audio_path.is_some()
        && input.text.trim().is_empty()
        && transcript.as_deref().is_none_or(is_non_speech_transcript)
    {
        VOICE_NO_SPEECH_LABEL.to_owned()
    } else {
        match due {
            Some((_, cut)) => title_from_words(utterance, cut),
            None => fallback_title(utterance),
        }
    };
    let extracted_tasks = due
        .map(|(due_at, _)| {
            let due_stamp = format_local_iso(due_at);
            ExtractedTaskSpec {
                title: title.clone(),
                due_label: format_relative_label(due_at, now),
                due_at: Some(due_stamp.clone()),
                status: if is_overdue(&due_stamp, now) {
                    TaskStatus::Overdue
                } else {
                    TaskStatus::Upcoming
                },
            }
        })
        .into_iter()
        .collect();
    CapturePipelineOutput {
        capture_id: input.capture_id.clone(),
        title: title.clone(),
        summary: title,
        body: compose_body(&input.text, transcript.as_deref()),
        transcript,
        // Fallback keeps every raw asset.
        image_path: input.image_path.clone(),
        ai_status: AI_STATUS_FALLBACK.to_owned(),
        ai_discarded_image: false,
        tags: Vec::new(),
        extracted_tasks,
        mode,
    }
}

/// Resolve model-extracted task candidates into structured specs using
/// the ported natural due-date parser against an explicit clock.
pub fn tasks_from_candidates(
    candidates: &[ExtractedTaskCandidate],
    now: NaiveDateTime,
) -> Vec<ExtractedTaskSpec> {
    candidates
        .iter()
        .filter_map(|candidate| {
            let title = candidate.title.trim();
            if title.is_empty() {
                return None;
            }
            let hint = candidate
                .due_text
                .as_deref()
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .and_then(|text| sanitize_due_text(text, now));
            let Some(hint) = hint else {
                return Some(ExtractedTaskSpec {
                    title: title.to_owned(),
                    due_label: NO_DUE_LABEL.to_owned(),
                    due_at: None,
                    status: TaskStatus::Upcoming,
                });
            };
            match parse_due_input(&hint, now) {
                Some(due) => {
                    let due_at = format_local_iso(due);
                    Some(ExtractedTaskSpec {
                        title: title.to_owned(),
                        due_label: format_relative_label(due, now),
                        status: if is_overdue(&due_at, now) {
                            TaskStatus::Overdue
                        } else {
                            TaskStatus::Upcoming
                        },
                        due_at: Some(due_at),
                    })
                }
                None => Some(ExtractedTaskSpec {
                    title: title.to_owned(),
                    due_label: hint.to_owned(),
                    due_at: None,
                    status: TaskStatus::Upcoming,
                }),
            }
        })
        .collect()
}

fn from_extraction(
    input: &CapturePipelineInput,
    extraction: LlmExtraction,
    transcript: Option<String>,
    utterance: &str,
    now: NaiveDateTime,
    mode: CaptureMode,
) -> CapturePipelineOutput {
    // Stage 1 Vision Gate owns the decision (and the pre-LLM no-speech
    // gate sets keep_image=false). There is deliberately no blanket
    // "empty utterance keeps the image" override: an image-only lockscreen
    // must still be discarded when screen_type != useful_content.
    let keep_image = extraction.keep_image;
    let had_image = input.image_path.is_some();
    let image_path = if keep_image {
        input.image_path.clone()
    } else {
        None
    };
    let voice_no_speech = input.audio_path.is_some()
        && input.text.trim().is_empty()
        && transcript.as_deref().is_none_or(is_non_speech_transcript)
        && extraction.title.trim() != NO_SPEECH_TITLE
        && (!keep_image || !had_image);
    let (title, summary) = if voice_no_speech {
        (
            VOICE_NO_SPEECH_LABEL.to_owned(),
            VOICE_NO_SPEECH_LABEL.to_owned(),
        )
    } else {
        let title = if extraction.title.trim().is_empty() {
            fallback_title(utterance)
        } else {
            strip_narrator_prefix(extraction.title.trim())
        };
        let summary = if extraction.summary.trim().is_empty() {
            title.clone()
        } else {
            strip_narrator_prefix(extraction.summary.trim())
        };
        (title, ensure_trailing_period(&summary))
    };
    let (tags, extracted_tasks) = if voice_no_speech {
        (Vec::new(), Vec::new())
    } else {
        let mut extracted_tasks = tasks_from_candidates(&extraction.extracted_tasks, now);
        for task in &mut extracted_tasks {
            task.title = strip_narrator_prefix(&task.title);
            task.title = enrich_verb_only_task_title(&task.title, &title, utterance);
        }
        extracted_tasks.retain(|task| !is_capture_meta_task(&task.title));
        (
            normalize_extraction_tags(&extraction.tags),
            collapse_repeated_list_tasks(&extracted_tasks),
        )
    };
    CapturePipelineOutput {
        capture_id: input.capture_id.clone(),
        title,
        summary,
        body: compose_body(&input.text, transcript.as_deref()),
        transcript,
        image_path,
        ai_status: AI_STATUS_COMPLETED.to_owned(),
        ai_discarded_image: had_image && !keep_image,
        tags,
        extracted_tasks,
        mode,
    }
}

/// True when a transcript carries no spoken words: at least one bracketed
/// non-speech marker such as "[Music]" / "[BLANK_AUDIO]" / "[silence]",
/// with only whitespace outside brackets. Any word, code, or identifier
/// outside brackets (including "e6d4-0638" or "[Music] call mom") is a
/// normal capture.
fn is_non_speech_transcript(text: &str) -> bool {
    let mut rest = String::new();
    let mut saw_bracket = false;
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        if c == '[' {
            saw_bracket = true;
            let mut closed = false;
            for inner in chars.by_ref() {
                if inner == ']' {
                    closed = true;
                    break;
                }
            }
            if !closed {
                return false;
            }
        } else {
            rest.push(c);
        }
    }
    saw_bracket && rest.chars().all(char::is_whitespace)
}

/// Deterministic summary punctuation: keep `!`/`?`/ellipsis, otherwise
/// append a trailing period.
pub fn ensure_trailing_period(text: &str) -> String {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if trimmed.ends_with('.')
        || trimmed.ends_with('!')
        || trimmed.ends_with('?')
        || trimmed.ends_with('…')
    {
        trimmed.to_owned()
    } else {
        format!("{trimmed}.")
    }
}

const FILLER_DUE_TEXTS: &[&str] = &[
    "now",
    "immediately",
    "later",
    "someday",
    "soon",
    "asap",
    "right now",
    "right away",
    "as soon as possible",
    "eventually",
    "whenever",
    "none",
    "null",
    "n/a",
    "unspecified",
    "none stated",
    "not specified",
    "tbd",
    "unknown",
];

/// Words that count as genuine temporal cues in an unparsed due hint:
/// weekdays and relative/anchor keywords, matched whole-word.
const TEMPORAL_CUE_WORDS: &[&str] = &[
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
    "mon",
    "tue",
    "tues",
    "wed",
    "thu",
    "thur",
    "thurs",
    "fri",
    "sat",
    "sun",
    "today",
    "tonight",
    "tomorrow",
    "yesterday",
    "morning",
    "afternoon",
    "evening",
    "night",
    "lunch",
    "dinner",
    "weekend",
    "week",
    "month",
    "next",
    "this",
    "after",
    "before",
    "until",
    "by",
    "later",
    "soon",
    "eod",
    "asap",
];

/// True when `text` carries at least one genuine temporal cue: a clock
/// (`HH:MM`), a numeric date (`D/D`), an am/pm time, a standalone 4-digit
/// year (`20xx`), a weekday or month word, or a relative temporal keyword.
/// Pure Rust, no crates: guards against non-date filler ("about the card",
/// "14 Rosewood Lane", "Snapdragon 7s") surviving `sanitize_due_text`.
fn has_temporal_cue(text: &str) -> bool {
    let lower = text.to_lowercase();
    let chars: Vec<char> = lower.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == ':' || chars[i] == '/' {
            // HH:MM or D/D
            if i > 0
                && i + 1 < chars.len()
                && chars[i - 1].is_ascii_digit()
                && chars[i + 1].is_ascii_digit()
            {
                return true;
            }
        }
        if chars[i].is_ascii_digit() {
            let start = i;
            while i < chars.len() && chars[i].is_ascii_digit() {
                i += 1;
            }
            let run_len = i - start;
            // Standalone 4-digit year 20xx.
            if run_len == 4 && chars[start] == '2' && chars[start + 1] == '0' {
                return true;
            }
            // \d+\s*(am|pm)\b
            let mut j = i;
            while j < chars.len() && chars[j].is_whitespace() {
                j += 1;
            }
            if chars[j..].len() >= 2
                && (chars[j..j + 2] == ['a', 'm'] || chars[j..j + 2] == ['p', 'm'])
                && (j + 2 >= chars.len() || !chars[j + 2].is_alphabetic())
            {
                return true;
            }
            continue;
        }
        if chars[i].is_alphabetic() {
            let start = i;
            while i < chars.len() && chars[i].is_alphabetic() {
                i += 1;
            }
            let word: String = chars[start..i].iter().collect();
            if TEMPORAL_CUE_WORDS.contains(&word.as_str()) || month_number(&word).is_some() {
                return true;
            }
            continue;
        }
        i += 1;
    }
    false
}

/// True when a task title is pure capture bookkeeping ("Save this …",
/// "Keep this …", "Bookmark this …", "Check this out") with no separate
/// action clause, so it should not become an extracted task.
fn is_capture_meta_task(title: &str) -> bool {
    let lower = title.trim().to_lowercase();
    let meta = [
        "save this ",
        "keep this ",
        "bookmark this ",
        "check this out",
    ]
    .iter()
    .any(|prefix| lower.starts_with(prefix));
    if !meta {
        return false;
    }
    let action_clause = [
        " and call",
        " and email",
        " and send",
        " and text",
        " and book",
        " and buy",
        " and remind",
        " for later review",
        " to review",
    ]
    .iter()
    .any(|clause| lower.contains(clause));
    !action_clause
}

/// Drop filler or invalid-date due hints to `None`; keep valid parsed hints
/// and unresolved-but-plausible natural phrases (e.g. "Dec 20 at 5pm").
fn sanitize_due_text(raw: &str, now: NaiveDateTime) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lower = trimmed.to_lowercase();
    let key = lower
        .trim_matches(|c: char| c.is_whitespace() || matches!(c, '.' | ',' | ';' | '!' | '?'))
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if FILLER_DUE_TEXTS.contains(&key.as_str()) {
        return None;
    }
    if parse_due_input(trimmed, now).is_some() {
        return Some(trimmed.to_owned());
    }
    if is_invalid_date_text(trimmed, now) {
        return None;
    }
    if !has_temporal_cue(&lower) {
        return None;
    }
    Some(trimmed.to_owned())
}

fn month_number(token: &str) -> Option<u32> {
    match token {
        "january" | "jan" => Some(1),
        "february" | "feb" => Some(2),
        "march" | "mar" => Some(3),
        "april" | "apr" => Some(4),
        "may" => Some(5),
        "june" | "jun" => Some(6),
        "july" | "jul" => Some(7),
        "august" | "aug" => Some(8),
        "september" | "sep" | "sept" => Some(9),
        "october" | "oct" => Some(10),
        "november" | "nov" => Some(11),
        "december" | "dec" => Some(12),
        _ => None,
    }
}

fn looks_like_clock_token(token: &str) -> bool {
    let cleaned = token.trim_matches(|c: char| matches!(c, '.' | ',' | ';'));
    cleaned.chars().any(|c| c.is_ascii_digit())
        && (cleaned.contains(':')
            || cleaned.ends_with("am")
            || cleaned.ends_with("pm")
            || cleaned.ends_with("a.m.")
            || cleaned.ends_with("p.m."))
}

fn is_valid_clock_token(raw: &str) -> bool {
    let token = raw
        .trim_matches(|c: char| matches!(c, '.' | ',' | ';'))
        .to_lowercase();
    if token.is_empty() {
        return false;
    }
    if NaiveTime::parse_from_str(&token, "%H:%M:%S").is_ok()
        || NaiveTime::parse_from_str(&token, "%H:%M").is_ok()
    {
        return true;
    }
    let normalized = token.replace("a.m.", "am").replace("p.m.", "pm");
    let (digits, pm) = if let Some(rest) = normalized.strip_suffix("pm") {
        (rest, true)
    } else if let Some(rest) = normalized.strip_suffix("am") {
        (rest, false)
    } else {
        return false;
    };
    let digits = digits.trim();
    let (hour, minute) = match digits.split_once(':') {
        Some((h, m)) => (h.parse::<u32>().ok(), m.parse::<u32>().ok()),
        None => (digits.parse::<u32>().ok(), Some(0)),
    };
    let (Some(hour), Some(minute)) = (hour, minute) else {
        return false;
    };
    if minute > 59 {
        return false;
    }
    let hour_24h = pm && (13..=23).contains(&hour);
    (1..=12).contains(&hour) || hour_24h
}

fn is_valid_numeric_date_token(token: &str, now: NaiveDateTime) -> bool {
    let (date_part, time_part) = match token.split_once('t') {
        Some((date, time)) => (date, Some(time)),
        None => (token, None),
    };
    if let Some(time) = time_part
        && !is_valid_clock_token(time)
    {
        return false;
    }
    if date_part.contains('/') {
        let parts: Vec<&str> = date_part.split('/').filter(|p| !p.is_empty()).collect();
        return match parts.as_slice() {
            [y, m, d] if y.len() == 4 => {
                let (Ok(y), Ok(m), Ok(d)) = (y.parse::<i32>(), m.parse::<u32>(), d.parse::<u32>())
                else {
                    return false;
                };
                NaiveDate::from_ymd_opt(y, m, d).is_some()
            }
            [a, b, c] => {
                let (Some(a), Some(b), Some(c)) = (
                    a.parse::<u32>().ok(),
                    b.parse::<u32>().ok(),
                    c.parse::<u32>().ok(),
                ) else {
                    return false;
                };
                NaiveDate::from_ymd_opt(c as i32, a, b).is_some()
                    || NaiveDate::from_ymd_opt(c as i32, b, a).is_some()
            }
            [a, b] => {
                let (Ok(a), Ok(b)) = (a.parse::<u32>(), b.parse::<u32>()) else {
                    return false;
                };
                let year = now.year();
                NaiveDate::from_ymd_opt(year, a, b).is_some()
                    || NaiveDate::from_ymd_opt(year, b, a).is_some()
            }
            _ => false,
        };
    }
    let parts: Vec<&str> = date_part.split('-').filter(|p| !p.is_empty()).collect();
    match parts.as_slice() {
        [y, m, d] if y.len() == 4 => y
            .parse::<i32>()
            .ok()
            .zip(m.parse::<u32>().ok())
            .zip(d.parse::<u32>().ok())
            .and_then(|((y, m), d)| NaiveDate::from_ymd_opt(y, m, d))
            .is_some(),
        [a, b] => {
            let (Ok(a), Ok(b)) = (a.parse::<u32>(), b.parse::<u32>()) else {
                return false;
            };
            let year = now.year();
            NaiveDate::from_ymd_opt(year, a, b).is_some()
                || NaiveDate::from_ymd_opt(year, b, a).is_some()
        }
        _ => false,
    }
}

fn is_invalid_date_text(raw: &str, now: NaiveDateTime) -> bool {
    let tokens: Vec<String> = raw
        .split_whitespace()
        .map(|token| {
            token
                .trim_matches(|c: char| matches!(c, ',' | ';' | '(' | ')' | '"' | '\''))
                .to_lowercase()
        })
        .filter(|token| !token.is_empty())
        .collect();

    let mut month: Option<u32> = None;
    let mut day_numbers: Vec<u32> = Vec::new();
    for token in &tokens {
        if looks_like_clock_token(token) {
            if !is_valid_clock_token(token) {
                return true;
            }
            continue;
        }
        if (token.contains('-') || token.contains('/'))
            && token.chars().any(|c| c.is_ascii_digit())
            && token
                .chars()
                .all(|c| c.is_ascii_digit() || matches!(c, '-' | '/' | '.' | 't' | ':'))
        {
            if !is_valid_numeric_date_token(token, now) {
                return true;
            }
            continue;
        }
        let alphabetic: String = token.chars().filter(|c| c.is_ascii_alphabetic()).collect();
        if month.is_none()
            && let Some(number) = month_number(&alphabetic)
        {
            month = Some(number);
            continue;
        }
        let core = token.trim_matches(|c: char| !c.is_ascii_digit());
        if !core.is_empty()
            && core.chars().all(|c| c.is_ascii_digit())
            && let Ok(number) = core.parse::<u32>()
        {
            day_numbers.push(number);
        }
    }

    if let Some(month) = month {
        let year = day_numbers
            .iter()
            .copied()
            .find(|&number| number >= 1000)
            .unwrap_or(now.year() as u32);
        let day = day_numbers
            .iter()
            .copied()
            .find(|&number| number <= 31)
            .or_else(|| day_numbers.iter().copied().find(|&number| number < 1000));
        if let Some(day) = day
            && NaiveDate::from_ymd_opt(year as i32, month, day).is_none()
        {
            return true;
        }
        if day_numbers
            .iter()
            .any(|&number| number < 1000 && number != day.unwrap_or(number) && number > 31)
        {
            return true;
        }
    }
    false
}

const GENERIC_TAGS: &[&str] = &[
    "app",
    "essencia",
    "screenshot",
    "screenshots",
    "note",
    "notes",
    "text",
    "time",
    "extraction",
    "capture",
    "captures",
    "content",
];

const TIME_DATE_TAGS: &[&str] = &[
    "today",
    "tomorrow",
    "tonight",
    "yesterday",
    "morning",
    "afternoon",
    "evening",
    "night",
    "noon",
    "midnight",
    "week",
    "weekend",
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
    "mon",
    "tue",
    "tues",
    "wed",
    "thu",
    "thur",
    "fri",
    "sat",
    "sun",
    "january",
    "february",
    "march",
    "april",
    "may",
    "june",
    "july",
    "august",
    "september",
    "october",
    "november",
    "december",
    "jan",
    "feb",
    "mar",
    "apr",
    "jun",
    "jul",
    "aug",
    "sep",
    "sept",
    "oct",
    "nov",
    "dec",
];

fn is_time_or_date_tag(tag: &str) -> bool {
    if TIME_DATE_TAGS.contains(&tag) {
        return true;
    }
    if !tag.chars().any(|c| c.is_ascii_digit()) {
        return false;
    }
    // Clock/date-like tokens such as 14:30, 5pm, 2026-12-18, 12/25.
    if tag
        .chars()
        .all(|c| c.is_ascii_digit() || matches!(c, ':' | '-' | '/' | '.' | 'a' | 'm' | 'p'))
    {
        return true;
    }
    let parts: Vec<&str> = tag
        .split(|c: char| !c.is_ascii_alphabetic())
        .filter(|part| !part.is_empty())
        .collect();
    parts
        .iter()
        .any(|part| month_number(part).is_some() || TIME_DATE_TAGS.contains(part))
}

/// Deterministic tag post-processing: lowercase, trim `#`, hyphenate
/// internal whitespace, drop empty/time/date/generic tags, dedupe
/// case-insensitively, and cap at 4.
pub fn normalize_extraction_tags(tags: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for raw in tags {
        let lowered = raw.trim().trim_start_matches('#').trim().to_lowercase();
        if lowered.is_empty() {
            continue;
        }
        let hyphenated = lowered.split_whitespace().collect::<Vec<_>>().join("-");
        let tag = hyphenated.trim_matches('-');
        if tag.is_empty() || is_time_or_date_tag(tag) || GENERIC_TAGS.contains(&tag) {
            continue;
        }
        if out.iter().any(|existing| existing == tag) {
            continue;
        }
        out.push(tag.to_owned());
        if out.len() == 4 {
            break;
        }
    }
    normalize_tags(out)
}

/// Deterministic narrator-voice strip for model-written fields
/// (title/summary/task titles): small models still slip into
/// "User requests to …" / "Remind user to …" despite the prompt's
/// voice rule (bench-measured residual), so the pipeline rewrites
/// those leading patterns instead of trusting compliance. Only
/// leading prefixes are touched; mid-sentence pronouns stay.
fn strip_narrator_prefix(text: &str) -> String {
    let trimmed = text.trim();
    let lower = trimmed.to_lowercase();
    let capitalize = |rest: &str| -> String {
        let mut chars = rest.chars();
        match chars.next() {
            Some(first) => first.to_uppercase().collect::<String>() + chars.as_str(),
            None => String::new(),
        }
    };
    if let Some(rest) = lower.strip_prefix("remind user to ") {
        let _ = rest;
        return format!("Remind me to {}", &trimmed["remind user to ".len()..]);
    }
    for verb in [
        "requests",
        "wants",
        "needs",
        "asks",
        "requested",
        "wanted",
        "needed",
        "asked",
    ] {
        for lead in ["the user ", "user "] {
            let pattern = format!("{lead}{verb} to ");
            if lower.starts_with(&pattern) {
                return capitalize(&trimmed[pattern.len()..]);
            }
        }
    }
    for lead in ["the user ", "user "] {
        if lower.starts_with(lead) {
            return capitalize(&trimmed[lead.len()..]);
        }
    }
    trimmed.to_string()
}

/// The utterance the model sees: typed note, else the transcript.
fn utterance_text(text: &str, transcript: Option<&str>) -> String {
    let text = text.trim();
    if !text.is_empty() {
        return text.to_owned();
    }
    transcript
        .map(str::trim)
        .filter(|line| !line.is_empty())
        .unwrap_or("")
        .to_owned()
}

/// Stored body: typed note with transcript appended when both exist.
fn compose_body(text: &str, transcript: Option<&str>) -> String {
    let text = text.trim();
    match transcript.map(str::trim).filter(|line| !line.is_empty()) {
        Some(voice) if text.is_empty() => voice.to_owned(),
        Some(voice) => format!("{text}\n\nTranscript: {voice}"),
        None => text.to_owned(),
    }
}

/// Longest natural due phrase (≤ 4 words) `parse_due_input` accepts;
/// returns the instant and the word index where the phrase starts.
fn find_due_phrase(text: &str, now: NaiveDateTime) -> Option<(NaiveDateTime, usize)> {
    let words: Vec<&str> = text.split_whitespace().collect();
    for (start, _head) in words.iter().enumerate() {
        for size in (1..=MAX_DUE_WORDS).rev() {
            let Some(slice) = words.get(start..start + size) else {
                continue;
            };
            if slice.is_empty() {
                continue;
            }
            if let Some(due) = parse_due_input(&slice.join(" "), now) {
                return Some((due, start));
            }
        }
    }
    None
}

fn title_from_words(text: &str, cut_words: usize) -> String {
    let head: Vec<&str> = text.split_whitespace().take(cut_words).collect();
    fallback_title(&head.join(" "))
}

/// Deterministic title: first non-blank line, reminder prefixes
/// stripped, capitalized, capped at 80 chars.
pub fn fallback_title(text: &str) -> String {
    let line = text
        .lines()
        .find(|line| !line.trim().is_empty())
        .unwrap_or("")
        .trim();
    let lowered = line.to_lowercase();
    let mut rest = lowered.as_str();
    for prefix in [
        "remind me to ",
        "remember to ",
        "note to self: ",
        "add a task: ",
        "add task: ",
        "todo: ",
        "task: ",
        "note: ",
    ] {
        if rest.starts_with(prefix) {
            rest = &rest[prefix.len()..];
            break;
        }
    }
    let trimmed = rest.trim();
    if trimmed.is_empty() {
        return UNTITLED_LABEL.to_owned();
    }
    let mut chars = trimmed.chars();
    let first = chars.next().map(|c| c.to_ascii_uppercase()).unwrap_or('Q');
    let title: String = first.to_string() + chars.as_str();
    truncate_label(&title, 80)
}

fn truncate_label(value: &str, max_chars: usize) -> String {
    if value.chars().count() <= max_chars {
        return value.to_owned();
    }
    let cut: String = value.chars().take(max_chars.saturating_sub(1)).collect();
    format!("{cut}…")
}

fn capitalize_first(word: &str) -> String {
    let mut chars = word.chars();
    match chars.next() {
        Some(first) => first.to_ascii_uppercase().to_string() + chars.as_str(),
        None => String::new(),
    }
}

/// Bare single-word generic action verbs a small model sometimes emits
/// as whole task titles ("attend", "call", ...).
const BARE_ACTION_VERBS: &[&str] = &[
    "attend", "call", "send", "buy", "email", "check", "review", "finish", "submit", "pay", "book",
    "schedule", "reply", "read", "write", "fix", "update", "clean", "pick", "drop", "meet",
];

/// Words that trail a task phrase as due-date noise. Deterministic.
const DUE_TRAILING_WORDS: &[&str] = &[
    "today",
    "tomorrow",
    "tonight",
    "next",
    "later",
    "soon",
    "week",
    "month",
    "morning",
    "evening",
    "afternoon",
    "noon",
    "midnight",
    "at",
    "by",
    "around",
    "this",
    "on",
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
    "mon",
    "tue",
    "tues",
    "wed",
    "thu",
    "thur",
    "fri",
    "sat",
    "sun",
];

fn is_due_trailing_word(word: &str) -> bool {
    let lowered = word.to_lowercase();
    if lowered.contains(':') || lowered.chars().any(|c| c.is_ascii_digit()) {
        return true;
    }
    DUE_TRAILING_WORDS.contains(&lowered.as_str())
        || lowered.ends_with("am")
        || lowered.ends_with("pm")
        || lowered == "o'clock"
}

/// Leading verbs that mark a repeated list item ("Get milk", ...).
const LIST_ERRAND_VERBS: &[&str] = &[
    "get", "buy", "pick up", "grab", "pack", "bring", "order", "add", "find", "purchase",
];

fn split_list_verb(title: &str) -> Option<(&'static str, String)> {
    let trimmed = title.trim();
    let lowered = trimmed.to_lowercase();
    let mut best: Option<&'static str> = None;
    for verb in LIST_ERRAND_VERBS {
        let matched = lowered
            .strip_prefix(*verb)
            .is_some_and(|rest| rest.is_empty() || rest.starts_with(' '));
        if matched && best.is_none_or(|current| verb.len() > current.len()) {
            best = Some(verb);
        }
    }
    let verb = best?;
    let item: String = trimmed.chars().skip(verb.chars().count()).collect();
    let item = item.trim().trim_matches(['.', '!', '?', ',']).to_owned();
    (!item.is_empty()).then_some((verb, item))
}

fn due_group_key(task: &ExtractedTaskSpec) -> String {
    match task.due_at.as_deref() {
        Some(iso) => format!("resolved:{iso}"),
        None => format!("label:{}", task.due_label.trim().to_lowercase()),
    }
}

/// Collapse split list tasks ("Get milk", "Get eggs") sharing one
/// leading verb + due key into one combined task. Pure, clock-free.
pub fn collapse_repeated_list_tasks(tasks: &[ExtractedTaskSpec]) -> Vec<ExtractedTaskSpec> {
    struct Group {
        verb: &'static str,
        due: String,
        items: Vec<String>,
        first: ExtractedTaskSpec,
    }
    let mut groups: Vec<Group> = Vec::new();
    for task in tasks {
        let due = due_group_key(task);
        match split_list_verb(&task.title) {
            Some((verb, item)) => {
                if let Some(group) = groups.iter_mut().find(|g| g.verb == verb && g.due == due) {
                    if !group
                        .items
                        .iter()
                        .any(|existing| existing.eq_ignore_ascii_case(&item))
                    {
                        group.items.push(item);
                    }
                } else {
                    groups.push(Group {
                        verb,
                        due,
                        items: vec![item],
                        first: task.clone(),
                    });
                }
            }
            None => groups.push(Group {
                verb: "",
                due,
                items: Vec::new(),
                first: task.clone(),
            }),
        }
    }
    groups
        .into_iter()
        .map(|group| {
            if group.verb.is_empty() || group.items.len() < 2 {
                return group.first;
            }
            let combined = format!(
                "{} {}",
                capitalize_first(group.verb),
                group.items.join(", ")
            );
            ExtractedTaskSpec {
                title: truncate_label(&combined, 160),
                due_label: group.first.due_label.clone(),
                due_at: group.first.due_at.clone(),
                status: group.first.status,
            }
        })
        .collect()
}

/// Enrich a bare verb-only task title from capture context
/// (`"attend"` + `"Annual meeting today"` → `"Attend annual meeting"`).
pub fn enrich_verb_only_task_title(
    task_title: &str,
    capture_title: &str,
    utterance: &str,
) -> String {
    let title = task_title.trim();
    if title.split_whitespace().count() != 1 {
        return task_title.to_owned();
    }
    let verb = title.to_lowercase();
    if !BARE_ACTION_VERBS.contains(&verb.as_str()) {
        return task_title.to_owned();
    }
    let phrase = match clean_task_phrase(capture_title).or_else(|| clean_task_phrase(utterance)) {
        Some(phrase) => {
            let lowered = phrase.to_lowercase();
            if lowered == verb {
                return task_title.to_owned();
            }
            if lowered.starts_with(&format!("{verb} ")) {
                let rest = phrase[verb.len() + 1..].trim();
                if rest.is_empty() {
                    return task_title.to_owned();
                }
                rest.to_owned()
            } else {
                phrase
            }
        }
        None => return task_title.to_owned(),
    };
    let mut enriched = capitalize_first(&verb);
    enriched.push(' ');
    enriched.push_str(&phrase.to_lowercase());
    truncate_label(&enriched, 80)
}

/// Strip reminder phrasing + trailing due words; None if nothing remains.
fn clean_task_phrase(text: &str) -> Option<String> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    let lowered = trimmed.to_lowercase();
    let mut rest = trimmed;
    if lowered.starts_with("reminder:") {
        rest = &trimmed["reminder:".len()..];
    } else {
        for prefix in [
            "remind me to ",
            "remind to ",
            "remember to ",
            "don't forget to ",
            "note to self: ",
            "todo: ",
            "task: ",
            "add a task: ",
            "add task: ",
            "note: ",
        ] {
            if lowered.starts_with(prefix) {
                rest = &trimmed[prefix.len()..];
                break;
            }
        }
    }
    let words: Vec<&str> = rest.split_whitespace().collect();
    let mut end = words.len();
    while end > 0 && is_due_trailing_word(words[end - 1]) {
        end -= 1;
    }
    let kept = words[..end]
        .join(" ")
        .trim_matches(['.', '!', '?', ',', ';'])
        .to_owned();
    (!kept.is_empty()).then_some(kept)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::extraction::{NO_SPEECH_SUMMARY, NO_SPEECH_TITLE};
    use crate::prompt::SYSTEM_PROMPT;
    use chrono::{NaiveDate, NaiveTime};

    fn fixed_now() -> NaiveDateTime {
        // Monday, 2026-12-07, 11:00:00 local (desktop fixture clock).
        NaiveDateTime::new(
            NaiveDate::from_ymd_opt(2026, 12, 7).expect("fixture date"),
            NaiveTime::from_hms_opt(11, 0, 0).expect("fixture time"),
        )
    }

    fn input(text: &str) -> CapturePipelineInput {
        CapturePipelineInput {
            capture_id: "cap-1".to_owned(),
            text: text.to_owned(),
            image_path: None,
            audio_path: None,
            extra_instructions: String::new(),
            temperature: EXTRACTION_TEMPERATURE,
            enable_reasoning: false,
        }
    }

    /// Serializes the stage2_attempts telemetry tests against each other:
    /// they assert on the same process-global snapshot field, so parallel
    /// runs of two of them could fold one run's count into the other's
    /// marker-matched read. Other pipeline tests may still interleave
    /// freely — their snapshots simply miss the unique OCR marker and the
    /// re-arm loop retries.
    static STAGE2_TEST_LOCK: Mutex<()> = Mutex::new(());

    fn lock_stage2_test() -> std::sync::MutexGuard<'static, ()> {
        STAGE2_TEST_LOCK
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Scripted backend: plays back queued extraction replies/errors
    /// and one canned transcript; records attempt shapes, the whisper
    /// initial prompts it received, and a cross-call event log so tests
    /// can assert the vision-first ordering (Stage 1 before transcribe).
    struct FakeBackend {
        replies: Vec<Result<String, InferenceError>>,
        transcript: Option<String>,
        attempts: Vec<(bool, bool)>,
        user_texts: Vec<String>,
        system_prompts: Vec<String>,
        temperatures: Vec<f32>,
        reasoning_flags: Vec<bool>,
        grammar_flags: Vec<bool>,
        max_token_caps: Vec<Option<u32>>,
        transcribe_prompts: Vec<Option<String>>,
        events: Vec<String>,
    }

    impl FakeBackend {
        fn new(replies: Vec<Result<String, InferenceError>>) -> Self {
            Self {
                replies,
                transcript: None,
                attempts: Vec::new(),
                user_texts: Vec::new(),
                system_prompts: Vec::new(),
                temperatures: Vec::new(),
                reasoning_flags: Vec::new(),
                grammar_flags: Vec::new(),
                max_token_caps: Vec::new(),
                transcribe_prompts: Vec::new(),
                events: Vec::new(),
            }
        }
    }

    impl InferenceBackend for FakeBackend {
        fn extract(&mut self, request: &ExtractionRequest) -> Result<String, InferenceError> {
            self.events.push("extract".to_owned());
            self.attempts
                .push((request.extended, request.image_path.is_some()));
            self.user_texts.push(request.user_text.clone());
            self.system_prompts.push(request.system_prompt.clone());
            self.temperatures.push(request.temperature);
            self.reasoning_flags.push(request.enable_reasoning);
            self.grammar_flags.push(request.enforce_grammar);
            self.max_token_caps.push(request.max_tokens_cap);
            if self.replies.is_empty() {
                return Err(InferenceError::Unavailable("script exhausted".into()));
            }
            self.replies.remove(0)
        }

        fn transcribe(
            &mut self,
            _wav_path: &str,
            initial_prompt: Option<&str>,
        ) -> Result<String, InferenceError> {
            self.events.push("transcribe".to_owned());
            self.transcribe_prompts
                .push(initial_prompt.map(str::to_owned));
            self.transcript
                .clone()
                .ok_or_else(|| InferenceError::Unavailable("no speech".into()))
        }
    }

    const GOOD_JSON: &str = r#"{"title": "Email the studio", "summary": "Email the studio tomorrow", "tags": ["Work", "studio"], "extracted_tasks": [{"title": "Email the studio", "due_text": "tomorrow 14:00"}]}"#;
    const USEFUL_GATE: &str = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"Tent\nSunscreen","scene":"A packing checklist on a table."}"#;
    const LOCKSCREEN_GATE: &str = r#"{"screen_type":"lockscreen","discard_reason":"Phone lockscreen","ocr_text":"12:30","scene":"A phone lock screen with the time."}"#;

    #[test]
    fn modes_cover_every_input_combination() {
        assert_eq!(
            CaptureMode::from_input(true, false, false),
            CaptureMode::TextOnly
        );
        assert_eq!(
            CaptureMode::from_input(false, true, false),
            CaptureMode::VoiceOnly
        );
        assert_eq!(
            CaptureMode::from_input(false, false, true),
            CaptureMode::ImageOnly
        );
        assert_eq!(
            CaptureMode::from_input(true, true, false),
            CaptureMode::TextVoice
        );
        assert_eq!(
            CaptureMode::from_input(true, false, true),
            CaptureMode::TextImage
        );
        assert_eq!(
            CaptureMode::from_input(false, true, true),
            CaptureMode::VoiceImage
        );
        assert_eq!(
            CaptureMode::from_input(true, true, true),
            CaptureMode::TextVoiceImage
        );
        assert_eq!(
            CaptureMode::from_input(false, false, false),
            CaptureMode::TextOnly
        );
    }

    #[test]
    fn unavailable_backend_falls_back_deterministically() {
        let mut backend = UnavailableBackend;
        let out = process_capture(
            &input("Remind me to buy coffee tomorrow 14:00"),
            &mut backend,
            fixed_now(),
        );
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert_eq!(out.title, "Buy coffee");
        assert_eq!(out.summary, "Buy coffee");
        assert_eq!(out.extracted_tasks.len(), 1);
        assert_eq!(
            out.extracted_tasks[0].due_at.as_deref(),
            Some("2026-12-08T14:00:00")
        );
        assert_eq!(out.extracted_tasks[0].due_label, "Tomorrow 14:00");
        assert!(out.tags.is_empty());
    }

    #[test]
    fn fallback_without_due_keeps_clean_title() {
        let out = fallback_process(&input("note: hello essencia world"), fixed_now());
        assert_eq!(out.title, "Hello essencia world");
        assert!(out.extracted_tasks.is_empty());
        assert_eq!(out.mode, CaptureMode::TextOnly);
    }

    #[test]
    fn successful_extraction_applies_post_processing_and_tasks() {
        let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        let out = process_capture(
            &input("emial the studio tomorrow"),
            &mut backend,
            fixed_now(),
        );
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(out.mode, CaptureMode::TextOnly);
        assert_eq!(out.title, "Email the studio");
        // Trailing period added deterministically.
        assert_eq!(out.summary, "Email the studio tomorrow.");
        assert_eq!(out.tags, ["work", "studio"]); // lowercase+dedup
        assert!(out.image_path.is_none());
        assert!(!out.ai_discarded_image);
        assert_eq!(out.extracted_tasks[0].due_label, "Tomorrow 14:00");
        assert_eq!(backend.attempts, [(true, false)]);
    }

    #[test]
    fn post_processing_normalizes_tags_period_and_due_fillers() {
        // Tags: spaces -> hyphen, drop time/date/generic, dedupe, cap 4.
        let tags = vec![
            "Plant Care".to_owned(),
            "plant-care".to_owned(),
            "Today".to_owned(),
            "app".to_owned(),
            "14:30".to_owned(),
            "Work".to_owned(),
            "work".to_owned(),
            "design".to_owned(),
            "extra".to_owned(),
            "overflow".to_owned(),
        ];
        assert_eq!(
            normalize_extraction_tags(&tags),
            ["plant-care", "work", "design", "extra"]
        );
        assert_eq!(ensure_trailing_period("Buy milk"), "Buy milk.");
        assert_eq!(ensure_trailing_period("Already done."), "Already done.");
        assert_eq!(ensure_trailing_period("Really?"), "Really?");

        let now = fixed_now();
        for filler in [
            "now",
            "immediately",
            "later",
            "someday",
            "soon",
            "asap",
            "ASAP!",
            "none",
            "null",
            "n/a",
            "N/A",
            "unspecified",
        ] {
            assert_eq!(sanitize_due_text(filler, now), None, "{filler}");
        }
        for invalid in ["2026-02-30", "Feb 30", "2026-13-40", "tomorrow 25:00"] {
            assert_eq!(sanitize_due_text(invalid, now), None, "{invalid}");
        }
        assert_eq!(
            sanitize_due_text("tomorrow 14:00", now).as_deref(),
            Some("tomorrow 14:00")
        );
        assert_eq!(
            sanitize_due_text("Dec 20 at 5pm", now).as_deref(),
            Some("Dec 20 at 5pm")
        );
        assert_eq!(
            sanitize_due_text("next friday morning", now).as_deref(),
            Some("next friday morning")
        );

        let raw = r#"{"title":"Plan","summary":"Buy milk later","tags":["Plant Care","Today","app","work","work","extra1","extra2"],"extracted_tasks":[{"title":"Buy milk","due_text":"later"},{"title":"Submit form","due_text":"2026-02-30"},{"title":"Call bank","due_text":"tomorrow"}]}"#;
        let mut backend = FakeBackend::new(vec![Ok(raw.to_owned())]);
        let out = process_capture(&input("buy milk later"), &mut backend, now);
        assert_eq!(out.summary, "Buy milk later.");
        assert_eq!(out.tags, ["plant-care", "work", "extra1", "extra2"]);
        assert_eq!(out.extracted_tasks.len(), 3);
        assert_eq!(out.extracted_tasks[0].due_label, NO_DUE_LABEL);
        assert_eq!(out.extracted_tasks[0].due_at, None);
        assert_eq!(out.extracted_tasks[1].due_label, NO_DUE_LABEL);
        assert_eq!(
            out.extracted_tasks[2].due_at.as_deref(),
            Some("2026-12-08T09:00:00")
        );
    }

    #[test]
    fn reasoning_flag_reaches_backend() {
        struct ReasoningProbe(bool);
        impl InferenceBackend for ReasoningProbe {
            fn extract(&mut self, request: &ExtractionRequest) -> Result<String, InferenceError> {
                self.0 = request.enable_reasoning;
                Err(InferenceError::Unavailable("probe".into()))
            }

            fn transcribe(
                &mut self,
                _wav_path: &str,
                _initial_prompt: Option<&str>,
            ) -> Result<String, InferenceError> {
                Err(InferenceError::Unavailable("no speech".into()))
            }
        }
        let mut backend = ReasoningProbe(false);
        let mut inp = input("note: reasoning flag");
        inp.enable_reasoning = true;
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert!(backend.0);
    }

    #[test]
    fn extra_instructions_and_temperature_reach_backend() {
        let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        let mut inp = input("email the studio tomorrow");
        inp.extra_instructions = "Prefer short titles.".to_owned();
        inp.temperature = 0.6;
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(backend.system_prompts[0].contains("Prefer short titles."));
        assert_eq!(backend.temperatures, [0.6]);
    }

    #[test]
    fn unparseable_reply_gets_one_clean_grammar_retry() {
        let mut backend = FakeBackend::new(vec![
            Ok("here is your answer {{{".to_owned()),
            Ok(GOOD_JSON.to_owned()),
        ]);
        let out = process_capture(&input("email the studio"), &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(backend.attempts, [(true, false), (true, false)]);
        // Clean retry: user text untouched, grammar sampler enforces JSON.
        assert_eq!(backend.grammar_flags, [false, true]);
        assert_eq!(backend.user_texts[0], "email the studio");
        assert_eq!(backend.user_texts[1], "email the studio");
        assert!(!backend.user_texts[1].contains("not valid JSON"));
    }

    #[test]
    fn twice_unparseable_falls_back() {
        let mut backend =
            FakeBackend::new(vec![Ok("nope".to_owned()), Ok("still nope".to_owned())]);
        let out = process_capture(&input("email the studio"), &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert_eq!(backend.attempts.len(), 2);
    }

    #[test]
    fn pre_llm_nonspeech_gate_matches_bracket_only_inputs() {
        for text in [
            "[Music]",
            "[BLANK_AUDIO]",
            "[silence]",
            " [Music] [silence] ",
        ] {
            let extraction = pre_llm_non_speech_gate(text, false).expect("gate match");
            assert_eq!(extraction.title, NO_SPEECH_TITLE);
            assert_eq!(extraction.summary, NO_SPEECH_SUMMARY);
            assert!(extraction.tags.is_empty());
            assert!(extraction.extracted_tasks.is_empty());
            assert!(!extraction.keep_image);
            assert_eq!(extraction.discard_reason, None);
            // With an image attached the text is not a bracket-only audio gate.
            assert!(pre_llm_non_speech_gate(text, true).is_none());
        }
        for text in ["e6d4-0638", "[Music] call mom", "call the dentist", ""] {
            assert!(
                pre_llm_non_speech_gate(text, false).is_none(),
                "should not gate: {text:?}"
            );
        }
    }

    #[test]
    fn nonspeech_gate_short_circuits_before_backend() {
        let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        let out = process_capture(&input("[Music]"), &mut backend, fixed_now());
        assert!(backend.attempts.is_empty(), "gate must not call the LLM");
        assert_eq!(out.title, NO_SPEECH_TITLE);
        assert_eq!(out.summary, NO_SPEECH_SUMMARY);
        assert!(out.tags.is_empty());
        assert!(out.extracted_tasks.is_empty());
        assert!(!out.ai_discarded_image);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);

        // A code or words outside brackets are normal notes and call the model.
        let code_json = r#"{"title":"Reference code","summary":"Reference code e6d4-0638.","tags":["code","reference"],"extracted_tasks":[]}"#;
        let mut backend = FakeBackend::new(vec![Ok(code_json.to_owned())]);
        let out = process_capture(&input("e6d4-0638"), &mut backend, fixed_now());
        assert_eq!(backend.attempts.len(), 1);
        assert_eq!(out.title, "Reference code");

        let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        let out = process_capture(&input("[Music] call mom"), &mut backend, fixed_now());
        assert_eq!(backend.attempts.len(), 1);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    }

    #[test]
    fn sanitize_due_text_preserves_space_separated_am_pm() {
        assert_eq!(
            sanitize_due_text("tomorrow 7:30 AM", fixed_now()).as_deref(),
            Some("tomorrow 7:30 AM")
        );
        assert_eq!(
            sanitize_due_text("tomorrow 9 p.m.", fixed_now()).as_deref(),
            Some("tomorrow 9 p.m.")
        );
        assert_eq!(sanitize_due_text("tomorrow 25:00", fixed_now()), None);
    }

    #[test]
    fn sanitize_due_text_requires_temporal_cue() {
        let now = fixed_now();
        for rejected in [
            "about the card",
            "14 Rosewood Lane",
            "None stated",
            "Snapdragon 7s",
            "p99 dropped from 18ms to 2.4ms",
            "not specified",
            "tbd",
            "unknown",
        ] {
            assert_eq!(sanitize_due_text(rejected, now), None, "{rejected}");
        }
        for preserved in [
            "tomorrow morning",
            "Friday 14:30",
            "Dec 20 at 5pm",
            "23/04",
            "after work",
            "6pm",
        ] {
            assert_eq!(
                sanitize_due_text(preserved, now).as_deref(),
                Some(preserved),
                "{preserved}"
            );
        }
    }

    #[test]
    fn capture_meta_tasks_are_filtered() {
        for dropped in [
            "Save this booking confirmation",
            "Save this homescreen widget layout",
            "Keep this note",
            "Bookmark this page",
            "Check this out",
        ] {
            assert!(is_capture_meta_task(dropped), "{dropped}");
        }
        for preserved in [
            "Save the Q4 report and email Sarah",
            "Save this link for later review",
            "Book train to Cork",
        ] {
            assert!(!is_capture_meta_task(preserved), "{preserved}");
        }
    }

    #[test]
    fn vision_two_stage_useful_content_keeps_image_and_passes_context() {
        let packing_json = r#"{"title":"Packing list","summary":"Pack the tent and sunscreen.","tags":["packing","travel"],"extracted_tasks":[]}"#;
        let mut backend = FakeBackend::new(vec![
            Ok(USEFUL_GATE.to_owned()),
            Ok(packing_json.to_owned()),
        ]);
        let mut inp = input("");
        inp.image_path = Some("/tmp/shot.png".into());
        inp.enable_reasoning = true;
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::ImageOnly);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
        assert_eq!(out.title, "Packing list");
        assert_eq!(out.summary, "Pack the tent and sunscreen.");
        // Stage 1 vision gate: image attached, thinking OFF, exact gate prompt.
        assert_eq!(backend.attempts, [(true, true), (true, false)]);
        assert_eq!(backend.system_prompts[0], VISION_GATE_PROMPT);
        assert_eq!(backend.user_texts[0], VISION_GATE_USER_PROMPT);
        assert!(!backend.reasoning_flags[0]);
        // Stage 2 Prompt v8b text pass: no image attached, context folded in,
        // caller reasoning preference preserved.
        assert_eq!(backend.system_prompts[1], SYSTEM_PROMPT);
        assert_eq!(backend.user_texts[1].matches("Tent").count(), 1);
        assert!(backend.user_texts[1].contains("A packing checklist on a table."));
        assert!(backend.user_texts[1].contains("Tent\nSunscreen"));
        assert!(backend.reasoning_flags[1]);
        assert!(
            backend
                .temperatures
                .iter()
                .all(|&t| t == EXTRACTION_TEMPERATURE)
        );
    }

    #[test]
    fn image_only_lockscreen_short_circuits_stage_two() {
        let mut backend = FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned())]);
        let mut inp = input("");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::ImageOnly);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(
            out.image_path.is_none(),
            "lockscreen image must be discarded"
        );
        assert!(out.ai_discarded_image);
        assert_eq!(backend.attempts, [(true, true)]);
        assert_eq!(backend.attempts.len(), 1, "Stage 2 must be skipped");
        assert_eq!(backend.system_prompts.len(), 1);
        assert_eq!(backend.system_prompts[0], VISION_GATE_PROMPT);
        assert_eq!(backend.user_texts[0], VISION_GATE_USER_PROMPT);
        assert_eq!(out.title, "Phone lockscreen");
        assert_eq!(out.summary, "A phone lock screen with the time.");
        assert!(out.tags.is_empty());
        assert!(out.extracted_tasks.is_empty());
    }

    #[test]
    fn image_only_gate_failure_with_empty_stage2_skips_stage_two() {
        // Image-only capture, Stage 1 replies unparseable junk twice: the
        // empty-Stage-2 guard must short-circuit with the deterministic
        // "Screenshot captured" result and never call Stage 2 at all.
        let mut backend = FakeBackend::new(vec![
            Ok("The image shows nothing readable.".to_owned()),
            Ok("still not json".to_owned()),
        ]);
        let mut inp = input("");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::ImageOnly);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        // Exactly the two Stage 1 attempts (both extended, image attached);
        // Stage 2 NEVER runs.
        assert_eq!(backend.attempts, [(true, true), (true, true)]);
        assert_eq!(backend.attempts.len(), 2, "Stage 2 must be skipped");
        assert!(
            backend
                .system_prompts
                .iter()
                .all(|prompt| prompt == VISION_GATE_PROMPT)
        );
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
        assert_eq!(out.title, "Screenshot captured");
        assert_eq!(out.summary, "Screenshot captured.");
        assert!(out.tags.is_empty());
        assert!(out.extracted_tasks.is_empty());
    }

    #[test]
    fn irrelevant_screen_discards_when_note_present() {
        let coffee = r#"{"title":"Coffee run","summary":"Buy coffee beans.","tags":[],"extracted_tasks":[]}"#;
        let mut backend =
            FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(coffee.to_owned())]);
        let mut inp = input("buy coffee beans");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert!(out.ai_discarded_image);
        assert!(out.image_path.is_none());
        assert_eq!(backend.user_texts[1], "buy coffee beans");
        assert!(!backend.user_texts[1].contains("12:30"));
    }

    #[test]
    fn vision_rejection_degrades_to_text_only() {
        let mut backend = FakeBackend::new(vec![
            Err(InferenceError::Rejected("no mmproj".into())),
            Err(InferenceError::Rejected("still no".into())),
            Ok(GOOD_JSON.to_owned()),
        ]);
        let mut inp = input("email the studio");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(
            backend.attempts,
            [(true, true), (false, true), (true, false)]
        );
        // Text-only success cannot judge the image: kept, not discarded.
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
    }

    #[test]
    fn vision_gate_failure_still_discards_deterministically() {
        // Gate parsed as lockscreen, Stage 2 fails on a note-bearing capture
        // -> fallback must still honor the deterministic discard (never
        // resurrect the blob).
        let mut backend = FakeBackend::new(vec![
            Ok(LOCKSCREEN_GATE.to_owned()),
            Err(InferenceError::Unavailable("no model".into())),
        ]);
        let mut inp = input("call mom");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert_eq!(backend.attempts.len(), 2);
        assert!(out.image_path.is_none());
        assert!(out.ai_discarded_image);
    }

    #[test]
    fn user_references_visual_matches_explicit_visual_terms() {
        for text in [
            "save this",
            "save This for later",
            "look at this screen",
            "check the widgets",
            "what's this wallpaper",
            "SCREENSHOT of the deal",
            "home screen layout",
            "the lock screen clock",
            "change the icons",
            "this page",
            "this list",
            "photo of the receipt",
            "picture",
            "image",
            "new theme",
            "homescreen",
            "lockscreen",
        ] {
            assert!(
                user_references_visual(text),
                "should reference visuals: {text:?}"
            );
        }
        for text in [
            "call the dentist tomorrow about moving my appointment",
            "buy milk and eggs",
            "screensaver mode",
            "picturesque town",
            "themesong",
        ] {
            assert!(
                !user_references_visual(text),
                "should not reference visuals: {text:?}"
            );
        }
    }

    #[test]
    fn visual_reference_override_keeps_discarded_image() {
        // Stage 1 says lockscreen, but the note names visual content:
        // override to keep, and Stage 2 still receives scene/OCR.
        let widget_json = r#"{"title":"Widget layout","summary":"Save the widget layout idea.","tags":[],"extracted_tasks":[]}"#;
        let mut backend = FakeBackend::new(vec![
            Ok(LOCKSCREEN_GATE.to_owned()),
            Ok(widget_json.to_owned()),
        ]);
        let mut inp = input("save this widget layout");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
        assert_eq!(
            backend.user_texts[1],
            "save this widget layout\nImage text: 12:30\nImage scene: A phone lock screen with the time."
        );
    }

    #[test]
    fn unrelated_note_does_not_override_discard() {
        let coffee = r#"{"title":"Coffee run","summary":"Buy coffee beans.","tags":[],"extracted_tasks":[]}"#;
        let mut backend =
            FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(coffee.to_owned())]);
        let mut inp = input("call the dentist tomorrow about moving my appointment");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert!(out.ai_discarded_image);
        assert!(out.image_path.is_none());
        assert_eq!(
            backend.user_texts[1],
            "call the dentist tomorrow about moving my appointment"
        );
        assert!(!backend.user_texts[1].contains("12:30"));
    }

    /// Debug harness telemetry: a lockscreen gate run records the
    /// Stage 1 verdict metadata (screen type, normalized discard
    /// reason, OCR char count) and honestly reports whisper as not
    /// seeded (no audio). The snapshot is process-global and other
    /// pipeline tests call `process_capture` concurrently, so the run
    /// re-arms until this test's own recording (unique OCR marker)
    /// wins the read — bounded, and every attempt is a fake-backend
    /// no-op.
    #[test]
    fn pipeline_telemetry_records_stage1_verdict() {
        let gate = r#"{"screen_type":"lockscreen","discard_reason":null,"ocr_text":"QQZZXX7","scene":"A telemetry probe lockscreen."}"#;
        for _ in 0..64 {
            reset_pipeline_telemetry();
            let mut inp = input("");
            inp.image_path = Some("/tmp/shot.png".into());
            let mut backend = FakeBackend::new(vec![Ok(gate.to_owned())]);
            let out = process_capture(&inp, &mut backend, fixed_now());
            assert!(out.ai_discarded_image);
            if let Some(telemetry) = last_pipeline_telemetry()
                && telemetry.ocr_chars == Some(7)
            {
                assert_eq!(telemetry.screen_type.as_deref(), Some("lockscreen"));
                assert_eq!(
                    telemetry.discard_reason.as_deref(),
                    Some("Phone lockscreen")
                );
                assert!(!telemetry.ocr_seeded_whisper);
                return;
            }
        }
        panic!("telemetry snapshot never reflected this run under parallel tests");
    }

    /// Fast path: one `backend.extract` call in Stage 2 reports
    /// `stage2_attempts == 1`. Unique OCR marker (useful gate, 6 chars)
    /// re-arms until this run's own snapshot wins the read. Serialized
    /// against the other stage2_attempts tests (they share the same
    /// process-global snapshot field).
    #[test]
    fn pipeline_telemetry_records_stage2_fast_path_attempts() {
        let _stage2_guard = lock_stage2_test();
        let gate = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"ZZTT1A","scene":"A telemetry probe."}"#;
        for _ in 0..64 {
            reset_pipeline_telemetry();
            let mut inp = input("email the studio");
            inp.image_path = Some("/tmp/shot.png".into());
            let mut backend = FakeBackend::new(vec![Ok(gate.to_owned()), Ok(GOOD_JSON.to_owned())]);
            let out = process_capture(&inp, &mut backend, fixed_now());
            assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
            if let Some(telemetry) = last_pipeline_telemetry()
                && telemetry.ocr_chars == Some(6)
                && telemetry.screen_type.as_deref() == Some("useful_content")
                && telemetry.stage2_attempts == 1
            {
                return;
            }
        }
        panic!("stage2_attempts snapshot never reflected this run under parallel tests");
    }

    /// Grammar retry: a Stage 2 parse failure triggers exactly one more
    /// `backend.extract` call, reported as `stage2_attempts == 2`.
    #[test]
    fn pipeline_telemetry_records_stage2_grammar_retry_attempts() {
        let _stage2_guard = lock_stage2_test();
        let gate = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"ZZTT2AB","scene":"A telemetry probe."}"#;
        for _ in 0..64 {
            reset_pipeline_telemetry();
            let mut inp = input("email the studio");
            inp.image_path = Some("/tmp/shot.png".into());
            let mut backend = FakeBackend::new(vec![
                Ok(gate.to_owned()),
                Ok("not json".to_owned()),
                Ok(GOOD_JSON.to_owned()),
            ]);
            let out = process_capture(&inp, &mut backend, fixed_now());
            assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
            if let Some(telemetry) = last_pipeline_telemetry()
                && telemetry.ocr_chars == Some(7)
                && telemetry.screen_type.as_deref() == Some("useful_content")
                && telemetry.stage2_attempts == 2
            {
                return;
            }
        }
        panic!("stage2_attempts snapshot never reflected this run under parallel tests");
    }

    /// Lockscreen short-circuit: Stage 2 never runs, so the snapshot keeps
    /// the initial `stage2_attempts == 0`. Unique 6-char lockscreen OCR
    /// marker (differs from LOCKSCREEN_GATE's 5-char "12:30").
    #[test]
    fn pipeline_telemetry_records_zero_attempts_on_lockscreen_short_circuit() {
        let _stage2_guard = lock_stage2_test();
        let gate = r#"{"screen_type":"lockscreen","discard_reason":"Phone lockscreen","ocr_text":"ZZLCKK","scene":"A telemetry probe lockscreen."}"#;
        for _ in 0..64 {
            reset_pipeline_telemetry();
            let mut inp = input("");
            inp.image_path = Some("/tmp/shot.png".into());
            let mut backend = FakeBackend::new(vec![Ok(gate.to_owned())]);
            let out = process_capture(&inp, &mut backend, fixed_now());
            assert!(out.ai_discarded_image);
            if let Some(telemetry) = last_pipeline_telemetry()
                && telemetry.ocr_chars == Some(6)
                && telemetry.screen_type.as_deref() == Some("lockscreen")
                && telemetry.stage2_attempts == 0
            {
                return;
            }
        }
        panic!("stage2_attempts snapshot never reflected this run under parallel tests");
    }

    #[test]
    fn variant_screen_type_retries_with_grammar_and_fails_open() {
        // Fast path (grammar off) emits a variant label -> parse error ->
        // one grammar-enforced retry with untouched user text; that also
        // fails -> fail open: gate None keeps the image and Stage 2 runs
        // on the plain utterance.
        let variant = r#"{"screen_type":"widget","discard_reason":null,"ocr_text":"","scene":"x"}"#;
        let mut backend = FakeBackend::new(vec![
            Ok(variant.to_owned()),
            Ok(variant.to_owned()),
            Ok(GOOD_JSON.to_owned()),
        ]);
        let mut inp = input("email the studio");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(
            backend.attempts,
            [(true, true), (true, true), (true, false)]
        );
        assert_eq!(backend.grammar_flags, [false, true, false]);
        // Clean retry: the gate prompt is re-sent verbatim, no scold suffix.
        assert_eq!(backend.user_texts[0], VISION_GATE_USER_PROMPT);
        assert_eq!(backend.user_texts[1], VISION_GATE_USER_PROMPT);
        assert!(!backend.user_texts[1].contains("not valid JSON"));
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
        assert_eq!(backend.system_prompts[2], SYSTEM_PROMPT);
        assert_eq!(backend.user_texts[2], "email the studio");
    }

    #[test]
    fn voice_transcript_becomes_utterance_and_body() {
        let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        backend.transcript = Some("email the studio tomorrow".into());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::VoiceOnly);
        assert_eq!(out.transcript.as_deref(), Some("email the studio tomorrow"));
        assert_eq!(out.body, "email the studio tomorrow");
    }

    #[test]
    fn voice_no_speech_gets_honest_label() {
        // UnavailableBackend: transcribe fails, no typed text.
        let mut backend = UnavailableBackend;
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.title, VOICE_NO_SPEECH_LABEL);
        assert_eq!(out.summary, VOICE_NO_SPEECH_LABEL);
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
    }

    #[test]
    fn bracket_only_transcript_short_circuits_for_honest_label() {
        assert!(is_non_speech_transcript("[BLANK_AUDIO]"));
        assert!(is_non_speech_transcript("[Music] [silence]"));
        assert!(!is_non_speech_transcript("[Music] play something"));
        assert!(!is_non_speech_transcript("call the dentist"));
        assert!(!is_non_speech_transcript("e6d4-0638"));
        assert!(!is_non_speech_transcript(""));
        let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        backend.transcript = Some("[Music]".into());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert!(backend.attempts.is_empty());
        assert_eq!(out.title, NO_SPEECH_TITLE);
        assert_eq!(out.summary, NO_SPEECH_SUMMARY);
        assert_eq!(out.transcript.as_deref(), Some("[Music]"));
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    }

    #[test]
    fn verb_only_titles_enriched_and_lists_collapsed() {
        assert_eq!(
            enrich_verb_only_task_title(
                "attend",
                "Annual meeting today 14:30",
                "attend annual meeting"
            ),
            "Attend annual meeting",
        );
        let spec = |title: &str| ExtractedTaskSpec {
            title: title.to_owned(),
            due_label: NO_DUE_LABEL.to_owned(),
            due_at: None,
            status: TaskStatus::Upcoming,
        };
        let collapsed = collapse_repeated_list_tasks(&[
            spec("Get milk"),
            spec("Get eggs"),
            spec("Get bread"),
            spec("Call the plumber"),
        ]);
        assert_eq!(collapsed.len(), 2);
        assert_eq!(collapsed[0].title, "Get milk, eggs, bread");
        assert_eq!(collapsed[1].title, "Call the plumber");
    }
    #[test]
    fn narrator_prefixes_are_stripped_from_model_fields() {
        assert_eq!(
            strip_narrator_prefix("User requests to call the dentist tomorrow."),
            "Call the dentist tomorrow."
        );
        assert_eq!(
            strip_narrator_prefix("The user wants to buy milk today."),
            "Buy milk today."
        );
        assert_eq!(
            strip_narrator_prefix("User missed the dentist yesterday and needs to rebook."),
            "Missed the dentist yesterday and needs to rebook."
        );
        assert_eq!(
            strip_narrator_prefix("Remind user to purchase sweets for their girlfriend."),
            "Remind me to purchase sweets for their girlfriend."
        );
        // Untouched: ordinary field text and bare words.
        assert_eq!(
            strip_narrator_prefix("Call the dentist tomorrow."),
            "Call the dentist tomorrow."
        );
        assert_eq!(strip_narrator_prefix("User"), "User");
    }

    #[test]
    fn compound_hyphenated_and_topical_tags_are_preserved() {
        let raw: Vec<String> = [
            "day-trip",
            "night-shift",
            "task",
            "reminder",
            "today",
            "app",
            "extraction",
        ]
        .into_iter()
        .map(str::to_owned)
        .collect();
        assert_eq!(
            normalize_extraction_tags(&raw),
            vec!["day-trip", "night-shift", "task", "reminder"]
        );
    }

    #[test]
    fn voice_music_without_image_clears_tags_and_tasks_for_voice_no_speech_label() {
        let extraction = LlmExtraction {
            keep_image: true,
            discard_reason: None,
            title: "Music playing".to_owned(),
            summary: "A song is playing.".to_owned(),
            tags: vec!["music".to_owned()],
            extracted_tasks: vec![ExtractedTaskCandidate {
                title: "Play music".to_owned(),
                due_text: None,
            }],
        };
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        let out = from_extraction(
            &inp,
            extraction,
            Some("[Music]".to_owned()),
            "[Music]",
            fixed_now(),
            CaptureMode::VoiceOnly,
        );
        assert_eq!(out.title, VOICE_NO_SPEECH_LABEL);
        assert_eq!(out.summary, VOICE_NO_SPEECH_LABEL);
        assert!(out.tags.is_empty());
        assert!(out.extracted_tasks.is_empty());
    }

    #[test]
    fn whisper_ocr_hint_cleans_dedupes_and_clamps() {
        // Nothing usable seeds nothing.
        assert_eq!(whisper_ocr_hint(""), None);
        assert_eq!(whisper_ocr_hint("  \n\t \n"), None);

        // Whitespace/newline cleanup, adjacent duplicate lines dropped,
        // repeated tokens deduplicated case-insensitively (first spelling
        // wins).
        assert_eq!(
            whisper_ocr_hint("  Tent\nTent\nsunscreen  sun SCREEN\n"),
            Some("Tent sunscreen sun SCREEN".to_owned())
        );

        // Long hints clamp on a word boundary at WHISPER_HINT_MAX_CHARS:
        // whole words only, no trailing space, never mid-word.
        let words: Vec<String> = (0..40).map(|i| format!("token{i:03}")).collect();
        let hint = whisper_ocr_hint(&words.join(" ")).expect("hint");
        let mut expected = String::new();
        for word in &words {
            let candidate = if expected.is_empty() {
                word.clone()
            } else {
                format!("{expected} {word}")
            };
            if candidate.len() > WHISPER_HINT_MAX_CHARS {
                break;
            }
            expected = candidate;
        }
        assert_eq!(hint, expected);
        assert!(hint.len() <= WHISPER_HINT_MAX_CHARS);
        assert!(!hint.ends_with(' '));
    }

    #[test]
    fn multimodal_useful_content_seeds_whisper_after_vision_gate() {
        // Vision-first ordering: Stage 1 runs BEFORE transcription and its
        // useful-content OCR is handed to whisper as the initial prompt.
        let packing = r#"{"title":"Packing list","summary":"Pack the tent and sunscreen.","tags":[],"extracted_tasks":[]}"#;
        let mut backend =
            FakeBackend::new(vec![Ok(USEFUL_GATE.to_owned()), Ok(packing.to_owned())]);
        backend.transcript = Some("pack the tent and sunscreen".into());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::VoiceImage);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(backend.events, ["extract", "transcribe", "extract"]);
        assert_eq!(
            backend.transcribe_prompts,
            vec![Some("Tent Sunscreen".to_owned())]
        );
    }

    #[test]
    fn multimodal_lockscreen_seeds_no_whisper_hint() {
        // Lockscreen OCR must not seed whisper: the hint stays None.
        let coffee =
            r#"{"title":"Coffee run","summary":"Buy coffee.","tags":[],"extracted_tasks":[]}"#;
        let mut backend =
            FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(coffee.to_owned())]);
        backend.transcript = Some("buy coffee".into());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::VoiceImage);
        assert!(out.ai_discarded_image);
        assert_eq!(backend.events, ["extract", "transcribe", "extract"]);
        assert_eq!(backend.transcribe_prompts, vec![None]);
    }

    #[test]
    fn multimodal_user_intent_override_still_applies_after_transcribe() {
        // Override runs after transcription: the transcript names visual
        // content, so the lockscreen discard flips to keep and Stage 2
        // still receives scene/OCR.
        let widget = r#"{"title":"Widget layout","summary":"Save the widget layout.","tags":[],"extracted_tasks":[]}"#;
        let mut backend =
            FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(widget.to_owned())]);
        backend.transcript = Some("save this widget layout".into());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
        assert_eq!(backend.transcribe_prompts, vec![None]);
        assert_eq!(
            backend.user_texts[1],
            "save this widget layout\nImage text: 12:30\nImage scene: A phone lock screen with the time."
        );
    }

    #[test]
    fn voice_plus_image_with_music_transcript_preserves_useful_image_fields() {
        let gate = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"Tent","scene":"A packing list."}"#;
        let stage2 = r#"{"title":"Packing list","summary":"Tent on the list.","tags":["packing"],"extracted_tasks":[{"title":"Pack the tent"}]}"#;
        let mut backend = FakeBackend::new(vec![Ok(gate.to_owned()), Ok(stage2.to_owned())]);
        backend.transcript = Some("[Music]".to_owned());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.title, "Packing list");
        assert_eq!(out.summary, "Tent on the list.");
        assert_eq!(out.tags, ["packing"]);
        assert_eq!(out.extracted_tasks.len(), 1);
        assert_eq!(out.extracted_tasks[0].title, "Pack the tent");
        assert_eq!(out.image_path.as_deref(), Some("/tmp/shot.png"));
        assert!(!out.ai_discarded_image);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    }

    #[test]
    fn fast_path_skips_grammar_and_enables_it_on_retry_with_stage_caps() {
        // Stage 1: bad JSON on first attempt -> retry enables grammar; both capped at 512.
        // Stage 2 (reasoning OFF): bad JSON on first attempt -> retry enables grammar; both capped at 512.
        let mut backend = FakeBackend::new(vec![
            Ok("not json".to_owned()),
            Ok(USEFUL_GATE.to_owned()),
            Ok("still not json".to_owned()),
            Ok(GOOD_JSON.to_owned()),
        ]);
        let mut inp = input("email the studio");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(backend.grammar_flags, vec![false, true, false, true]);
        assert_eq!(
            backend.max_token_caps,
            vec![Some(512), Some(512), Some(512), Some(512)]
        );

        // Reasoning ON leaves Stage 2 uncapped so user's max_tokens is honored.
        let mut reasoning_backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
        let mut reasoning_inp = input("plan the trip");
        reasoning_inp.enable_reasoning = true;
        let _ = process_capture(&reasoning_inp, &mut reasoning_backend, fixed_now());
        assert_eq!(reasoning_backend.grammar_flags, vec![false]);
        assert_eq!(reasoning_backend.max_token_caps, vec![None]);
    }

    #[test]
    fn vision_gate_cap_is_512_for_dense_ocr() {
        assert_eq!(VISION_GATE_MAX_TOKENS, 512);
        assert_eq!(stage_max_tokens_cap(true, false), Some(512));
    }

    #[test]
    fn truncated_gate_after_grammar_retry_is_salvaged_not_dropped() {
        // Fast path garbage -> grammar-enforced retry hits the decode cap
        // mid-ocr_text: strict parse fails, salvage recovers the clean
        // prefix instead of failing open and dropping the gate.
        let truncated = r#"{"screen_type":"useful_content","discard_reason":null,"scene":"A packing list.","ocr_text":"Tent"#;
        let mut backend = FakeBackend::new(vec![
            Ok("not json".to_owned()),
            Ok(truncated.to_owned()),
            Ok(GOOD_JSON.to_owned()),
        ]);
        let mut inp = input("");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(out.image_path.is_some(), "salvaged useful gate keeps image");
        assert!(!out.ai_discarded_image);
        assert_eq!(backend.grammar_flags, vec![false, true, false]);
        assert_eq!(
            backend.max_token_caps,
            vec![Some(512), Some(512), Some(512)]
        );
        assert_eq!(backend.user_texts[1], VISION_GATE_USER_PROMPT);
        // Stage 2 sees the salvaged scene + partial OCR as image-only context.
        assert_eq!(backend.user_texts[2], "A packing list.\nTent");
    }

    #[test]
    fn blank_audio_voice_image_kept_passes_clean_context_to_stage_two() {
        // VoiceImage with a bracket-only transcript and a kept UsefulContent
        // gate: Stage 2 receives the clean image-only context, never the
        // "[BLANK_AUDIO]" marker; the raw transcript stays for the player.
        let mut backend =
            FakeBackend::new(vec![Ok(USEFUL_GATE.to_owned()), Ok(GOOD_JSON.to_owned())]);
        backend.transcript = Some("[BLANK_AUDIO]".to_owned());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(backend.events, ["extract", "transcribe", "extract"]);
        assert_eq!(
            backend.user_texts[1],
            "A packing checklist on a table.\nTent\nSunscreen"
        );
        assert!(!backend.user_texts[1].contains("BLANK_AUDIO"));
        assert_eq!(out.image_path.as_deref(), Some("/tmp/shot.png"));
        assert!(!out.ai_discarded_image);
        assert_eq!(out.transcript.as_deref(), Some("[BLANK_AUDIO]"));
        assert_eq!(out.body, "[BLANK_AUDIO]");
        assert_eq!(out.title, "Email the studio");
    }

    #[test]
    fn blank_audio_voice_image_discarded_lockscreen_skips_stage_two() {
        // VoiceImage with a bracket-only transcript and a discarded
        // Lockscreen gate: the empty-utterance short-circuit fires — no
        // extra LLM call — while the raw transcript stays for the player.
        let mut backend = FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned())]);
        backend.transcript = Some("[BLANK_AUDIO]".to_owned());
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(backend.events, ["extract", "transcribe"]);
        assert_eq!(backend.attempts.len(), 1, "Stage 2 must be skipped");
        assert!(out.image_path.is_none());
        assert!(out.ai_discarded_image);
        assert_eq!(out.transcript.as_deref(), Some("[BLANK_AUDIO]"));
        assert_eq!(out.title, VOICE_NO_SPEECH_LABEL);
    }
}
