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

use chrono::NaiveDateTime;
use essencia_core::domain::TaskStatus;
use std::sync::Mutex;

use crate::datetime::{format_local_iso, format_relative_label, is_overdue, parse_due_input};
use crate::extraction::{
    ExtractedTaskCandidate, InferenceError, LlmExtraction, NO_SPEECH_TITLE, ScreenType, VisionGate,
    parse_llm_json, parse_vision_gate_json, salvage_truncated_vision_gate,
};
pub use crate::postprocess::{collapse_repeated_list_tasks, normalize_extraction_tags};
use crate::postprocess::{sanitize_due_text, strip_narrator_prefix};
use crate::prompt::{
    EXTRACTION_TEMPERATURE, ExtractionRequest, TAPE_CLASSIFY_PROMPT, VISION_GATE_PROMPT,
    VISION_GATE_USER_PROMPT, attempt_ladder, system_prompt_with_extra_instructions,
    tape_map_prompt, tape_reduce_prompt,
};
use crate::tape::{
    MEETING_SINGLE_PASS_CHARS, MeetingMapNotes, MeetingReduceNotes, TAPE_TAG, TapeKind,
    assemble_meeting_summary, chunk_excerpt_fallback, classifier_transcript_excerpt,
    dedupe_highlights, format_chunk_with_markers, format_timestamp_ms, map_chunk_char_budget,
    markers_for_chunks, merge_map_notes, normalize_tape_title, parse_meeting_map_notes,
    parse_meeting_reduce_notes, parse_tape_kind_reply, sanitize_tape_tasks,
    split_transcript_chunks, tape_tags, user_body_markers, user_marker_timestamps_ms,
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
    /// Tape Mode: the classified tape kind (meeting/lecture/interview/general),
    /// or None when no classify call was made or classify failed open.
    pub tape_kind: Option<String>,
    /// Tape Mode: whether the classifier failed open to General (parse or backend error).
    pub classify_failed_open: bool,
    /// Tape Mode: secret-free reduce error metadata (e.g. "parse: missing closing brace (len=1234)").
    pub reduce_error: Option<String>,
    /// Secret-free transcription failure metadata: a fixed class label
    /// ("no_speech", "no_speech_model", "wav_io", "whisper_unavailable",
    /// "timeout", "cancelled") — never file paths, raw transcripts, or
    /// user content. `None` when transcription succeeded, was seeded from
    /// a stored transcript, or never ran (no audio this run).
    pub transcribe_error: Option<String>,
}

static LAST_PIPELINE_RUN: Mutex<Option<PipelineTelemetry>> = Mutex::new(None);

/// Store the latest Stage 1 gate metadata (debug harness only reads it).
fn record_pipeline_telemetry(telemetry: PipelineTelemetry) {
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
                    tape_kind: None,
                    classify_failed_open: false,
                    reduce_error: None,
                    transcribe_error: None,
                });
            }
        }
    }
}

/// Record secret-free Tape Reduce failure metadata into the current
/// telemetry snapshot (error class + reply byte length only — never text).
fn record_reduce_error(reason: String) {
    if let Ok(mut slot) = LAST_PIPELINE_RUN.lock()
        && let Some(telemetry) = slot.as_mut()
    {
        telemetry.reduce_error = Some(reason);
    }
}

/// Map a Reduce failure to a concise, secret-free diagnostic label.
fn classify_reduce_error(err: &InferenceError, raw_len: Option<usize>) -> String {
    match err {
        InferenceError::Timeout(_) => "backend: timeout".to_owned(),
        InferenceError::Unavailable(_) => "backend: unavailable".to_owned(),
        InferenceError::Rejected(_) => "backend: rejected".to_owned(),
        InferenceError::Io(_) => "backend: io".to_owned(),
        InferenceError::Cancelled(_) => "backend: cancelled".to_owned(),
        InferenceError::Parse(msg) => {
            let class =
                if msg.contains("no JSON object") || msg.contains("EOF") || msg.contains("missing")
                {
                    "parse: missing closing brace"
                } else if msg.contains("invalid type") {
                    "parse: invalid type"
                } else {
                    "parse: error"
                };
            format!("{class} (len={})", raw_len.unwrap_or(0))
        }
    }
}

/// Record secret-free transcription failure metadata into the current
/// telemetry snapshot (fixed class labels only — never file paths, raw
/// transcripts, or user content).
fn record_transcribe_error(reason: String) {
    if let Ok(mut slot) = LAST_PIPELINE_RUN.lock()
        && let Some(telemetry) = slot.as_mut()
    {
        telemetry.transcribe_error = Some(reason);
    }
}

/// Map a transcription failure to a concise, secret-free diagnostic
/// label. Fixed vocabulary: "cancelled", "wav_io", "timeout",
/// "no_speech_model", "no_speech", "whisper_unavailable" — the Kotlin
/// notice layer switches on these exact strings.
fn classify_transcribe_error(err: &InferenceError) -> String {
    match err {
        InferenceError::Cancelled(_) => "cancelled".to_owned(),
        InferenceError::Io(_) => "wav_io".to_owned(),
        InferenceError::Timeout(_) => "timeout".to_owned(),
        InferenceError::Unavailable(msg) => {
            let lower = msg.to_ascii_lowercase();
            // "no speech model" also contains "no speech": the model-missing
            // class must win so the notice points at the fix (install
            // Whisper), not at the recording.
            if lower.contains("no speech model") || lower.contains("speech model file not found") {
                "no_speech_model".to_owned()
            } else if lower.contains("no speech")
                || lower.contains("no audible speech")
                || lower.contains("silence")
            {
                "no_speech".to_owned()
            } else {
                "whisper_unavailable".to_owned()
            }
        }
        InferenceError::Rejected(_) | InferenceError::Parse(_) => "whisper_unavailable".to_owned(),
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
fn stage_max_tokens_cap(is_vision_gate: bool, enable_reasoning: bool) -> Option<u32> {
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
    /// Meeting/Tape Mode (ADR-0111 Phase 1, Tape Mode slice 1): the
    /// capture is a long recording, so the transcript goes through the
    /// classifier + Map-Reduce instead of one Stage 2 pass. Set by the
    /// shell from a capture tagged `tape` (canonical) or `meeting`
    /// (legacy spelling).
    pub is_meeting: bool,
    /// Engine context window in tokens, used to size Map chunks
    /// (`0` = engine default, treated as the smallest supported window).
    pub context_window_tokens: u32,
    /// Transcript already stored on the capture (the debug harness seeds
    /// it from a committed `.txt` fixture through `enrich_capture_ai`,
    /// and a re-process of a processed voice note reuses the stored
    /// text). A trimmed non-blank value is reused as the run's
    /// transcript and the speech backend is never called for it;
    /// `None`/blank keeps the normal audio path.
    pub existing_transcript: Option<String>,
    /// Optional `Default tape type` override from `Settings > Tape`
    /// (ADR-0112). When `Some(kind)`, skips `TAPE_CLASSIFY_PROMPT` and
    /// routes straight into that kind's Map/Reduce prompts.
    pub tape_kind_override: Option<TapeKind>,
}

/// Live progress of one pipeline run, polled by the shell while a long
/// Meeting/Tape Mode classify/map/reduce is decoding (ADR-0111 Phase 1,
/// Tape Mode slice 1). Counts and stage labels only — never transcripts
/// or user content.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PipelineProgress {
    /// `transcribe` / `processing` / `classify` / `map` / `reduce`.
    pub stage: &'static str,
    /// Units finished so far.
    pub completed: u64,
    /// Total units for the stage.
    pub total: u64,
}

/// Cancellation and progress viewpoint handed to [`process_capture_with_hooks`].
/// The shell implements it over its cancel token and progress slot; the
/// pipeline checks [`PipelineObserver::is_cancelled`] before every chunk
/// and LLM call so Stop lands between units, never mid-write.
pub trait PipelineObserver {
    /// Report stage progress.
    fn on_progress(&mut self, stage: &'static str, completed: u64, total: u64);
    /// `true` once the user stopped this run.
    fn is_cancelled(&self) -> bool;
}

/// No-op observer: never cancels, records nothing. Used by the plain
/// [`process_capture`] wrapper so existing callers keep their behaviour.
#[derive(Debug, Default)]
pub struct NoopObserver;

impl PipelineObserver for NoopObserver {
    fn on_progress(&mut self, _stage: &'static str, _completed: u64, _total: u64) {}
    fn is_cancelled(&self) -> bool {
        false
    }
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

    /// Transcribe with cancellation and progress hooks (ADR-0111 Phase 1).
    /// Backends that stream audio in windows check [`PipelineObserver::is_cancelled`]
    /// between windows and report progress; the default simply forwards to
    /// [`Self::transcribe`], so every existing backend stays valid unchanged.
    fn transcribe_with_hooks(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
        observer: &mut dyn PipelineObserver,
    ) -> Result<String, InferenceError> {
        let _ = observer;
        self.transcribe(wav_path, initial_prompt)
    }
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
fn whisper_ocr_hint(ocr_text: &str) -> Option<String> {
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
///
/// Thin wrapper over [`process_capture_with_hooks`] with a no-op observer:
/// no cancellation checks, no progress reporting.
pub fn process_capture(
    input: &CapturePipelineInput,
    backend: &mut dyn InferenceBackend,
    now: NaiveDateTime,
) -> CapturePipelineOutput {
    let mut observer = NoopObserver;
    process_capture_with_hooks(input, backend, now, &mut observer)
}

/// [`process_capture`] plus cooperative cancellation and progress
/// reporting (ADR-0111 Phase 1). The observer is consulted before every
/// chunk and LLM call, and Meeting/Tape Mode classify + Map-Reduce runs
/// whenever [`CapturePipelineInput::is_meeting`] is set or the transcript
/// outgrows [`MEETING_SINGLE_PASS_CHARS`].
pub fn process_capture_with_hooks(
    input: &CapturePipelineInput,
    backend: &mut dyn InferenceBackend,
    now: NaiveDateTime,
    observer: &mut dyn PipelineObserver,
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
    // Transcript-fed run (debug harness tape bench + re-process of a
    // processed voice note): a stored transcript seeds the capture
    // before processing, so the speech backend never runs for it and
    // the OCR hint has nothing to seed.
    let seeded_transcript = input
        .existing_transcript
        .as_deref()
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .map(str::to_owned);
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
        // capture actually transcribes audio — never when the stored
        // transcript short-circuits the speech backend.
        ocr_seeded_whisper: seeded_transcript.is_none()
            && input.audio_path.is_some()
            && whisper_hint.is_some(),
        stage2_attempts: 0,
        tape_kind: None,
        classify_failed_open: false,
        reduce_error: None,
        transcribe_error: None,
    });
    // Transcribe progress exists only when Whisper actually runs: never
    // for text-only, image-only, or seeded-transcript runs (the latter
    // reuses a stored transcript verbatim). Emitting it unconditionally
    // showed "Transcribing" on captures with no speech work to do.
    let will_transcribe = seeded_transcript.is_none() && input.audio_path.is_some();
    if will_transcribe {
        observer.on_progress("transcribe", 0, 1);
    }
    // Transcription failure honesty: an empty/failed transcription records
    // a secret-free class label into the telemetry snapshot (never file
    // paths, raw transcripts, or user content) so the Kotlin notice layer
    // can say what actually happened instead of blaming the text engine.
    // A seeded transcript or a run without audio leaves the label at None.
    let transcript = seeded_transcript.or_else(|| {
        input.audio_path.as_deref().and_then(|path| {
            match backend.transcribe_with_hooks(path, whisper_hint.as_deref(), observer) {
                Ok(text) => {
                    let trimmed = text.trim();
                    if trimmed.is_empty() {
                        record_transcribe_error("no_speech".to_owned());
                        None
                    } else {
                        Some(trimmed.to_owned())
                    }
                }
                Err(err) => {
                    record_transcribe_error(classify_transcribe_error(&err));
                    None
                }
            }
        })
    });
    if will_transcribe {
        observer.on_progress("transcribe", 1, 1);
    }
    let utterance = utterance_text(&input.text, transcript.as_deref());

    // Meeting/Tape Mode (ADR-0111 Phase 1, Tape Mode slice 1): a long
    // recording cannot fit one Stage 2 prompt, so classify it and
    // Map-Reduce it. The user's body markers stay untouched and the full
    // transcript travels in its own field.
    let meeting = input.is_meeting
        || transcript
            .as_deref()
            .is_some_and(|text| text.chars().count() > MEETING_SINGLE_PASS_CHARS);
    if meeting {
        // Tape-path bracket-only no-speech gate: whisper's "[BLANK_AUDIO]"
        // (or "[Music] [silence]") marker carries no spoken words, and the
        // map-reduce path would narrate a fabricated meeting summary from
        // it. Same honesty contract as the voice-note pre-LLM gate below:
        // record the no_speech class and return the deterministic fallback
        // with zero LLM calls. The raw bracket marker never reaches the
        // title or the stored transcript — the marker-free fallback title
        // comes from the body's first plain line, else the honest no-speech
        // label, else "Tape". The user's body markers stay untouched.
        if transcript.as_deref().is_some_and(is_non_speech_transcript) {
            record_transcribe_error("no_speech".to_owned());
            return meeting_fallback(input, None, now);
        }
        if let Some(out) = run_meeting_map_reduce(input, backend, transcript.clone(), observer, now)
        {
            return out;
        }
        // Cancelled or every stage failed: keep the honest deterministic
        // result rather than dropping the transcript or the markers.
        return meeting_fallback(input, transcript, now);
    }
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
    // Stage 1 gate context is folded into the text when useful). Emit
    // "processing" first so a voice note flips from "Transcribing" to the
    // generic label once Whisper finishes.
    observer.on_progress("processing", 0, 1);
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

/// Per-stage generation caps for Meeting/Tape Mode (ADR-0111, Tape Mode
/// slice 1): the classifier emits one enum word, Map notes are compact
/// per-chunk summaries, and Reduce merges them into one record — none
/// needs the full Stage 2 budget, and tight caps keep one verbose reply
/// from stalling a run that has many calls.
const MEETING_CLASSIFY_MAX_TOKENS: u32 = 24;
const MEETING_MAP_MAX_TOKENS: u32 = 384;
const MEETING_REDUCE_MAX_TOKENS: u32 = 1024;

/// One Meeting/Tape Mode extraction call (classify, Map, or Reduce): a
/// single attempt with no automatic retry ladder — a meeting has many
/// chunks, so a failed chunk degrades to an excerpt instead of doubling
/// cost. The caller owns the ladder and matches Stage 2's shape: Attempt 1
/// runs `enforce_grammar: false` (the 248k-vocabulary grammar scan costs
/// more than a short reply on CPU decode, which is how a tape Reduce blew
/// the decode deadline), and only an unparseable reply earns one
/// grammar-enforced retry. `max_tokens_cap` is the per-stage generation
/// ceiling (applied as `min(configured max_tokens, cap)`).
fn run_meeting_stage(
    backend: &mut dyn InferenceBackend,
    system_prompt: &str,
    user_text: &str,
    temperature: f32,
    enforce_grammar: bool,
    max_tokens_cap: Option<u32>,
) -> Result<String, InferenceError> {
    backend.extract(&ExtractionRequest {
        system_prompt: system_prompt.to_owned(),
        user_text: user_text.to_owned(),
        image_path: None,
        // Extended on: the tape stage grammar attaches via
        // schema_for_request on extended + enforce_grammar +
        // reasoning-off, so the retry gets the real JSON schema.
        extended: true,
        temperature,
        // Reasoning forced off on every tape stage (see the note at the
        // Reduce call): a Reasoning-mode toggle must never drop the stage
        // grammar. Reasoning-off also keeps the backend's
        // `stop_on_json_close` early stop active.
        enable_reasoning: false,
        enforce_grammar,
        max_tokens_cap,
    })
}

/// Parse one classifier reply into a [`TapeKind`], or `None` when the text
/// is neither the expected JSON object nor a bare kind label (the retry trigger).
fn tape_classify_kind(raw: &str) -> Option<TapeKind> {
    parse_tape_kind_reply(raw)
}

/// Tape Mode classifier (slice 1): one cheap call over the
/// marker-agnostic transcript excerpt. Temperature 0.0, reasoning off,
/// 24-token cap. Attempt 1 skips the grammar scan (Stage 2's fast-path
/// shape); only an unparseable reply earns one grammar-enforced retry, and
/// any backend failure — a decode timeout above all — degrades honestly to
/// [`TapeKind::General`] at once (fail-open). A classifier hiccup never
/// sinks a meeting run, and never buys a second decode. Returns the kind
/// and a boolean indicating whether the classifier failed open (parse or
/// backend error).
fn run_tape_classify(backend: &mut dyn InferenceBackend, transcript: &str) -> (TapeKind, bool) {
    for enforce_grammar in [false, true] {
        let raw = match backend.extract(&ExtractionRequest {
            system_prompt: TAPE_CLASSIFY_PROMPT.to_owned(),
            user_text: classifier_transcript_excerpt(transcript),
            image_path: None,
            // Extended on: the classifier grammar (the four-word `kind`
            // enum) attaches via schema_for_request on extended +
            // enforce_grammar + reasoning-off.
            extended: true,
            temperature: 0.0,
            enable_reasoning: false,
            enforce_grammar,
            max_tokens_cap: Some(MEETING_CLASSIFY_MAX_TOKENS),
        }) {
            // Backend failure (timeout, unavailable, rejected): fail open
            // now — retrying a dead engine only doubles the wait.
            Err(_) => return (TapeKind::default(), true),
            Ok(raw) => raw,
        };
        if let Some(kind) = tape_classify_kind(&raw) {
            return (kind, false);
        }
        // Unparseable reply: fall through to the one grammar-enforced
        // retry, then fail open to General.
    }
    (TapeKind::default(), true)
}

/// Meeting/Tape Mode Map-Reduce (ADR-0111 Phase 1, Tape Mode slice 1).
/// Returns `None` when the run was cancelled or no stage produced usable
/// output, so the caller can fall back honestly instead of dropping the
/// transcript. Flow: classify (fail-open) → per-chunk Map with the
/// user's markers injected as a "Marked moments:" header → Reduce.
fn run_meeting_map_reduce(
    input: &CapturePipelineInput,
    backend: &mut dyn InferenceBackend,
    transcript: Option<String>,
    observer: &mut dyn PipelineObserver,
    now: NaiveDateTime,
) -> Option<CapturePipelineOutput> {
    let transcript = transcript?;
    if observer.is_cancelled() {
        return None;
    }
    let temperature = if input.temperature.is_finite() {
        input.temperature.clamp(0.0, 1.0)
    } else {
        EXTRACTION_TEMPERATURE
    };
    let budget = map_chunk_char_budget(input.context_window_tokens);
    let chunks = split_transcript_chunks(&transcript, budget);
    if chunks.is_empty() {
        return None;
    }

    // Classify before Map unless Settings > Tape pins a fixed tape type
    // (ADR-0112). Marker-agnostic input; fail-open to General on any error.
    let (kind, classify_failed_open) = if let Some(forced) = input.tape_kind_override {
        (forced, false)
    } else {
        observer.on_progress("classify", 0, 1);
        let result = run_tape_classify(backend, &transcript);
        observer.on_progress("classify", 1, 1);
        result
    };

    // Record classify telemetry metadata (secret-free).
    if let Ok(mut slot) = LAST_PIPELINE_RUN.lock()
        && let Some(telemetry) = slot.as_mut()
    {
        telemetry.tape_kind = Some(kind.as_str().to_owned());
        telemetry.classify_failed_open = classify_failed_open;
    }

    // Marker emphasis: the user's `[MM:SS]` body markers are injected
    // per chunk as a "Marked moments:" header — never into the Reduce
    // input for multi-chunk runs and never prepended to Highlights.
    let marker_ms = user_marker_timestamps_ms(&input.text);
    let chunk_markers = markers_for_chunks(&marker_ms, &chunks);
    let chunk_marker_headers: Vec<Vec<String>> = chunk_markers
        .iter()
        .map(|markers| {
            markers
                .iter()
                .map(|&moment| format_timestamp_ms(moment))
                .collect()
        })
        .collect();

    // Map: one condensed note per chunk. A single chunk short-circuits
    // straight to Reduce — summarizing a chunk that already fits is waste.
    let mut notes: Vec<MeetingMapNotes> = Vec::new();
    if chunks.len() > 1 {
        for (index, chunk) in chunks.iter().enumerate() {
            if observer.is_cancelled() {
                return None;
            }
            observer.on_progress(
                "map",
                u64::try_from(index).unwrap_or(0),
                chunks.len() as u64,
            );
            let chunk_input = format_chunk_with_markers(chunk, &chunk_marker_headers[index]);
            // Attempt 1 runs ungrammar'd (Stage 2's fast-path shape): the
            // grammar scan is what pushed a tape Reduce past the decode
            // deadline. Only an unparseable reply buys the grammar retry.
            let reply = run_meeting_stage(
                backend,
                &tape_map_prompt(kind),
                &chunk_input,
                temperature,
                false,
                Some(MEETING_MAP_MAX_TOKENS),
            );
            notes.push(match reply {
                // Backend error or timeout: the chunk keeps its own text.
                Err(_) => chunk_excerpt_fallback(chunk),
                Ok(raw) => match parse_meeting_map_notes(&raw) {
                    Ok(notes) => notes,
                    Err(_) if observer.is_cancelled() => chunk_excerpt_fallback(chunk),
                    Err(_) => match run_meeting_stage(
                        backend,
                        &tape_map_prompt(kind),
                        &chunk_input,
                        temperature,
                        true,
                        Some(MEETING_MAP_MAX_TOKENS),
                    ) {
                        Ok(retry_raw) => parse_meeting_map_notes(&retry_raw)
                            .unwrap_or_else(|_| chunk_excerpt_fallback(chunk)),
                        Err(_) => chunk_excerpt_fallback(chunk),
                    },
                },
            });
        }
    }
    observer.on_progress("map", chunks.len() as u64, chunks.len() as u64);

    // Reduce: merge the notes (or the single chunk itself) into one record.
    if observer.is_cancelled() {
        return None;
    }
    observer.on_progress("reduce", 0, 1);
    let merged = merge_map_notes(&notes);
    // Single-chunk short-circuit: hand the chunk — with its marker header
    // — straight to Reduce. Multi-chunk Reduce sees only the merged
    // notes; raw markers never re-enter its input.
    let reduce_source = if chunks.len() == 1 {
        format_chunk_with_markers(&chunks[0], &chunk_marker_headers[0])
    } else {
        merged.overview.clone()
    };
    let user_text = meeting_reduce_user_text(&reduce_source, &merged);
    // Reasoning forced off on every tape stage (Map, Reduce, Reduce retry),
    // unlike the single-pass ladder which honours `input.enable_reasoning`:
    // `schema_for_request` attaches the JSON grammar only on
    // `enforce_grammar + extended + reasoning-off`, so honouring the user's
    // Reasoning-mode toggle here would silently drop the grammar and let one
    // malformed reply sink a Reduce (its parse failure sinks the whole run).
    // Matches Desktop `llm.rs`, which sets `enable_thinking = false` for tape.
    //
    // Attempt 1 runs ungrammar'd like every other tape stage: the Reduce
    // grammar scan is what blew the CPU decode deadline on-device (a 90 s
    // timeout with the reply never landing). A backend error returns at once
    // — never burn a second deadline — and only an unparseable reply earns
    // the one grammar-enforced retry. `reduce_attempts` is the honest
    // Stage 2 count the debug harness reads.
    let mut reduce_attempts = 1u32;
    let raw = match run_meeting_stage(
        backend,
        &tape_reduce_prompt(kind),
        &user_text,
        temperature,
        false,
        Some(MEETING_REDUCE_MAX_TOKENS),
    ) {
        Err(err) => {
            // Backend failure (a decode timeout above all): the run falls
            // back honestly, and the one call it made stays visible in the
            // harness telemetry instead of reporting 0.
            record_stage2_attempts(reduce_attempts);
            record_reduce_error(classify_reduce_error(&err, None));
            return None;
        }
        Ok(raw) => raw,
    };
    let mut last_raw_len = raw.len();
    // Reduce is the one call whose parse failure sinks the whole run (Map
    // chunks degrade to excerpts individually), so it earns exactly one
    // grammar-enforced retry before the honest fallback.
    let mut reduce = parse_meeting_reduce_notes(&raw);
    if reduce.is_err() && !observer.is_cancelled() {
        reduce_attempts = 2;
        let retry_user_text = format!(
            "{user_text}\n\nReturn ONLY a single valid JSON object matching the required keys."
        );
        reduce = match run_meeting_stage(
            backend,
            &tape_reduce_prompt(kind),
            &retry_user_text,
            temperature,
            true,
            Some(MEETING_REDUCE_MAX_TOKENS),
        ) {
            Ok(retry_raw) => {
                last_raw_len = retry_raw.len();
                parse_meeting_reduce_notes(&retry_raw)
            }
            Err(err) => Err(err),
        };
    }
    record_stage2_attempts(reduce_attempts);
    let reduce = match reduce {
        Ok(reduce) => reduce,
        Err(err) => {
            // Record secret-free error metadata before falling back.
            record_reduce_error(classify_reduce_error(&err, Some(last_raw_len)));
            return None;
        }
    };
    observer.on_progress("reduce", 1, 1);

    let title = if reduce.title.trim().is_empty() {
        // Transcript-backed title: the first spoken sentence, never the
        // user's bare `[MM:SS]` marker line (Tape Mode slice 1).
        let sentence = first_transcript_sentence(&transcript);
        let sentence = sentence.trim();
        if sentence.is_empty() {
            fallback_title(&transcript)
        } else {
            truncate_label(sentence, 80)
        }
    } else {
        normalize_tape_title(&strip_narrator_prefix(reduce.title.trim()))
    };
    // Highlights stay clean prose: no raw marker prepending.
    let highlights = dedupe_highlights(&reduce.highlights);
    let summary = assemble_meeting_summary(
        kind,
        &reduce.overview,
        &reduce.key_points,
        &reduce.open_items,
        &highlights,
    );
    let summary = if summary.trim().is_empty() {
        title.clone()
    } else {
        ensure_trailing_period(&summary)
    };
    let tasks = tasks_from_candidates(
        &sanitize_tape_tasks(&reduce.tasks, &transcript, &marker_ms),
        now,
    );
    Some(CapturePipelineOutput {
        capture_id: input.capture_id.clone(),
        title,
        summary,
        // Markers only: the transcript never overwrites the user's body.
        body: input.text.trim().to_owned(),
        transcript: Some(transcript),
        image_path: input.image_path.clone(),
        ai_status: AI_STATUS_COMPLETED.to_owned(),
        ai_discarded_image: false,
        tags: tape_tags(&reduce.tags),
        extracted_tasks: tasks,
        mode: CaptureMode::VoiceOnly,
    })
}

/// Reduce prompt body: the chunk notes to merge (single-chunk runs hand
/// the raw chunk over; multi-chunk runs hand the merged notes). The
/// user's markers are no longer injected here (Tape Mode slice 1): they
/// travel as the per-chunk "Marked moments:" header instead.
fn meeting_reduce_user_text(source: &str, merged: &MeetingReduceNotes) -> String {
    let mut out = String::new();
    out.push_str("Notes:\n");
    if merged.key_points.is_empty() && merged.open_items.is_empty() && merged.tasks.is_empty() {
        // Single-chunk short-circuit: hand the raw transcript over.
        out.push_str(source.trim());
    } else {
        if !source.trim().is_empty() {
            out.push_str(source.trim());
            out.push('\n');
        }
        if !merged.key_points.is_empty() {
            out.push_str("Key points: ");
            out.push_str(&merged.key_points.join("; "));
            out.push('\n');
        }
        if !merged.open_items.is_empty() {
            out.push_str("Open items: ");
            out.push_str(&merged.open_items.join("; "));
            out.push('\n');
        }
        if !merged.tasks.is_empty() {
            let formatted: Vec<String> = merged
                .tasks
                .iter()
                .map(|task| match task.due_text.as_deref().map(str::trim) {
                    Some(due) if !due.is_empty() => format!("{} (due: {due})", task.title),
                    _ => task.title.clone(),
                })
                .collect();
            out.push_str("Tasks: ");
            out.push_str(&formatted.join("; "));
        }
    }
    out
}

/// Honest Meeting/Tape Mode result when Map-Reduce was cancelled or
/// produced nothing usable: the full transcript and the user's markers
/// are kept, and the canonical `tape` tag is applied. Never fabricated
/// model output. The title derives from the first transcript sentence,
/// else the first non-marker plain line of the body, else the honest
/// `"Tape"` label — never a bare `[MM:SS]` marker.
fn meeting_fallback(
    input: &CapturePipelineInput,
    transcript: Option<String>,
    now: NaiveDateTime,
) -> CapturePipelineOutput {
    let utterance = transcript
        .as_deref()
        .map(first_transcript_sentence)
        .filter(|sentence| !sentence.is_empty())
        .or_else(|| first_plain_body_line(&input.text))
        .unwrap_or_else(|| "Tape".to_owned());
    let mut out = fallback_output(input, &utterance, transcript, now, CaptureMode::VoiceOnly);
    // Markers only: the fallback never pastes the transcript over the
    // user's body either — it travels in `transcript`.
    out.body = input.text.trim().to_owned();
    out.tags = vec![TAPE_TAG.to_owned()];
    out
}

/// First non-marker plain line of the user body: the fallback title's
/// second source, after the transcript sentence. Marker lines (the
/// `[MM:SS]` stamps [`user_body_markers`] finds) never qualify — a
/// bare stamp is never a title.
fn first_plain_body_line(body: &str) -> Option<String> {
    let markers = user_body_markers(body);
    body.lines()
        .map(str::trim)
        .find(|line| !line.is_empty() && !markers.iter().any(|marker| marker == *line))
        .map(str::to_owned)
}

/// Strips leading inline `[MM:SS]` / `[H:MM:SS]` bracket timestamps from a
/// string (digits and colons containing `:`) so fallback titles read as clean
/// spoken text instead of `"[00:00] hello everyone"`.
fn strip_leading_timestamps(text: &str) -> &str {
    let mut rest = text.trim_start();
    while let Some(after_open) = rest.strip_prefix('[') {
        let Some(close) = after_open.find(']') else {
            break;
        };
        let inside = &after_open[..close];
        if !inside.is_empty()
            && inside.contains(':')
            && inside.bytes().all(|b| b.is_ascii_digit() || b == b':')
        {
            rest = after_open[close + 1..].trim_start();
        } else {
            break;
        }
    }
    rest
}

/// First sentence of a transcript (up to the first terminator), so the
/// fallback title stays a short label. Non-empty input stays non-empty:
/// a transcript with no terminator contributes its whole trimmed text.
fn first_transcript_sentence(transcript: &str) -> String {
    let text = strip_leading_timestamps(transcript.trim());
    if text.is_empty() {
        return String::new();
    }
    let sentence = match text.find(['.', '!', '?', '\n']) {
        Some(end) if end > 0 => &text[..end],
        _ => text,
    };
    let sentence = sentence.trim();
    if sentence.is_empty() {
        text.to_owned()
    } else {
        sentence.to_owned()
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
fn user_references_visual(text: &str) -> bool {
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

fn is_timestamp_bracket(inner: &str) -> bool {
    let mut parts = inner.split(':');
    let (Some(first), Some(second)) = (parts.next(), parts.next()) else {
        return false;
    };
    let all_digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    match parts.next() {
        None => all_digits(first) && second.len() == 2 && all_digits(second),
        Some(third) => {
            parts.next().is_none()
                && all_digits(first)
                && second.len() == 2
                && all_digits(second)
                && third.len() == 2
                && all_digits(third)
        }
    }
}

/// True when a transcript carries no spoken words: at least one non-blank
/// line and at least one balanced bracketed non-speech marker such as
/// "[Music]" / "[BLANK_AUDIO]" / "[silence]", with only whitespace outside
/// brackets. On each line, a leading `[MM:SS]` or `[H:MM:SS]` timestamp
/// bracket is stripped; only when that timestamp leads the line may a
/// following whitespace-delimited `<SpeakerLabel>:` prefix also be stripped
/// (so `"Note: [draft]"` is never stripped and returns `false`). Any word,
/// code, or identifier outside brackets (including "e6d4-0638" or
/// "[Music] call mom") is a normal capture.
fn is_non_speech_transcript(text: &str) -> bool {
    let mut saw_non_blank_line = false;
    let mut saw_bracket = false;
    for raw_line in text.lines() {
        let mut line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        saw_non_blank_line = true;
        if let Some(after_open) = line.strip_prefix('[')
            && let Some(close) = after_open.find(']')
            && is_timestamp_bracket(&after_open[..close])
        {
            let after_ts = &after_open[close + 1..];
            let trimmed_after_ts = after_ts.trim_start();
            line = if trimmed_after_ts.len() < after_ts.len()
                && let Some(colon) = trimmed_after_ts.find(':')
            {
                let label = &trimmed_after_ts[..colon];
                if !label.is_empty() && !label.contains(['[', ']', '\n', '\r']) {
                    &trimmed_after_ts[colon + 1..]
                } else {
                    after_ts
                }
            } else {
                after_ts
            };
        }
        let mut chars = line.chars();
        while let Some(c) = chars.next() {
            if c == '[' {
                saw_bracket = true;
                let mut closed = false;
                for inner in chars.by_ref() {
                    if inner == '[' {
                        return false;
                    }
                    if inner == ']' {
                        closed = true;
                        break;
                    }
                }
                if !closed {
                    return false;
                }
            } else if !c.is_whitespace() {
                return false;
            }
        }
    }
    saw_non_blank_line && saw_bracket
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

/// True when a task title is pure capture bookkeeping ("Save this …",
/// "Keep this …", "Bookmark this …", "Check this out") with no separate
/// action clause, so it should not become an extracted task.
pub(crate) fn is_capture_meta_task(title: &str) -> bool {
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

pub(crate) fn truncate_label(value: &str, max_chars: usize) -> String {
    if value.chars().count() <= max_chars {
        return value.to_owned();
    }
    let cut: String = value.chars().take(max_chars.saturating_sub(1)).collect();
    format!("{cut}…")
}

pub(crate) fn capitalize_first(word: &str) -> String {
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

/// Enrich a bare verb-only task title from capture context
/// (`"attend"` + `"Annual meeting today"` → `"Attend annual meeting"`).
fn enrich_verb_only_task_title(task_title: &str, capture_title: &str, utterance: &str) -> String {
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
#[path = "pipeline_tests.rs"]
mod tests;
