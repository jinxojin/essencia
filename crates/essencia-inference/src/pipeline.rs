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
//! Desktop behavior preserved: transcribe first; utterance is typed
//! text else transcript; degraded attempt ladder; on any model failure
//! the deterministic chrono fallback runs (`ai_status = "fallback"`);
//! image-only captures never discard their image; voice-no-speech
//! captures get the honest label; verb-only and split list tasks are
//! post-processed deterministically.

use chrono::NaiveDateTime;
use essencia_core::domain::{TaskStatus, normalize_tags};

use crate::datetime::{format_local_iso, format_relative_label, is_overdue, parse_due_input};
use crate::extraction::{ExtractedTaskCandidate, InferenceError, LlmExtraction, parse_llm_json};
use crate::prompt::{
    EXTRACTION_TEMPERATURE, ExtractionRequest, attempt_ladder,
    system_prompt_with_extra_instructions,
};

/// AI status label set while a capture is being processed.
pub const AI_STATUS_PROCESSING: &str = "processing";
/// AI status label when a local model extraction succeeded.
pub const AI_STATUS_COMPLETED: &str = "completed";
/// AI status label when the deterministic fallback ran.
pub const AI_STATUS_FALLBACK: &str = "fallback";
/// AI status label for never-processed captures (core default).
pub const AI_STATUS_IDLE: &str = "idle";

const UNTITLED_LABEL: &str = "Quick capture";
const NO_DUE_LABEL: &str = "No due date";
/// Honest title/summary for a voice capture whose audio carried no speech.
pub const VOICE_NO_SPEECH_LABEL: &str = "Voice memo (no speech detected)";
/// Longest natural due phrase, in words (`"next friday 9 am"`).
const MAX_DUE_WORDS: usize = 4;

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
    /// an empty success (desktop whisper parity).
    fn transcribe(&mut self, wav_path: &str) -> Result<String, InferenceError>;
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

    fn transcribe(&mut self, _wav_path: &str) -> Result<String, InferenceError> {
        Err(InferenceError::Unavailable(
            "speech engine not installed yet".to_owned(),
        ))
    }
}

/// Process one capture end-to-end (transcribe → extract ladder →
/// deterministic post-processing), mirroring desktop `LocalAiProcessor`.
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
    let transcript = input
        .audio_path
        .as_deref()
        .and_then(|path| backend.transcribe(path).ok())
        .map(|text| text.trim().to_owned())
        .filter(|text| !text.is_empty());
    let utterance = utterance_text(&input.text, transcript.as_deref());
    // Bracket-only transcripts ("[Music]", "[BLANK_AUDIO]") carry no
    // spoken words: skip the model entirely (it narrates/hallucinates
    // intent for them — field-scanned 2026-12-15) and let the honest
    // no-speech fallback label the capture. The transcript itself is
    // preserved on the output as evidence.
    let bracket_only_audio = input.audio_path.is_some()
        && input.text.trim().is_empty()
        && transcript.as_deref().is_some_and(is_non_speech_transcript);
    let had_image = input.image_path.is_some();

    // Degraded ladder (desktop): extended → plain → text-only, retrying
    // only on Rejected. Unparseable replies get ONE corrected re-ask on
    // the same attempt shape (X0D4N reference pattern), then fallback.
    let temperature = if input.temperature.is_finite() {
        input.temperature.clamp(0.0, 1.0)
    } else {
        EXTRACTION_TEMPERATURE
    };
    let system_prompt = system_prompt_with_extra_instructions(&input.extra_instructions);
    let mut corrected = false;
    let mut extraction_result: Option<LlmExtraction> = None;
    let attempts = if bracket_only_audio {
        Vec::new()
    } else {
        attempt_ladder(had_image)
    };
    'ladder: for attempt in attempts {
        let mut user_text = utterance.clone();
        loop {
            let request = ExtractionRequest {
                system_prompt: system_prompt.clone(),
                user_text: user_text.clone(),
                image_path: if attempt.vision {
                    input.image_path.clone()
                } else {
                    None
                },
                extended: attempt.extended,
                temperature,
                enable_reasoning: input.enable_reasoning,
            };
            match backend.extract(&request) {
                Ok(raw) => match parse_llm_json(&raw) {
                    Ok(extraction) => {
                        extraction_result = Some(extraction);
                        break 'ladder;
                    }
                    Err(_) => {
                        if corrected {
                            break 'ladder;
                        }
                        corrected = true;
                        user_text = format!(
                            "{utterance}\nYour previous reply was not valid JSON. \
                             Reply with only the JSON object, nothing else."
                        );
                        continue;
                    }
                },
                Err(InferenceError::Rejected(_)) => break,
                Err(_) => break 'ladder,
            }
        }
    }
    match extraction_result {
        Some(extraction) => from_extraction(input, extraction, transcript, &utterance, now, mode),
        None => fallback_output(input, &utterance, transcript, now, mode),
    }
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
                .filter(|text| !text.is_empty());
            let Some(hint) = hint else {
                return Some(ExtractedTaskSpec {
                    title: title.to_owned(),
                    due_label: NO_DUE_LABEL.to_owned(),
                    due_at: None,
                    status: TaskStatus::Upcoming,
                });
            };
            match parse_due_input(hint, now) {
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
    // An intentional image-only capture must never discard its own
    // image even if a small VLM over-triggers `keep_image: false`.
    let keep_image = if utterance.trim().is_empty() {
        true
    } else {
        extraction.keep_image
    };
    let had_image = input.image_path.is_some();
    let image_path = if keep_image {
        input.image_path.clone()
    } else {
        None
    };
    let voice_no_speech = input.audio_path.is_some()
        && input.text.trim().is_empty()
        && transcript.as_deref().is_none_or(is_non_speech_transcript);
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
        (title, summary)
    };
    let mut extracted_tasks = tasks_from_candidates(&extraction.extracted_tasks, now);
    for task in &mut extracted_tasks {
        task.title = strip_narrator_prefix(&task.title);
        task.title = enrich_verb_only_task_title(&task.title, &title, utterance);
    }
    let extracted_tasks = collapse_repeated_list_tasks(&extracted_tasks);
    CapturePipelineOutput {
        capture_id: input.capture_id.clone(),
        title,
        summary,
        body: compose_body(&input.text, transcript.as_deref()),
        transcript,
        image_path,
        ai_status: AI_STATUS_COMPLETED.to_owned(),
        ai_discarded_image: had_image && !keep_image,
        // Desktop lowercases tags in its normalizer; core's keeps
        // first-seen spelling, so lowercase here for parity.
        tags: normalize_tags(extraction.tags.iter().map(|t| t.to_lowercase())),
        extracted_tasks,
        mode,
    }
}

/// True when a transcript carries no spoken words: empty, or only
/// Whisper non-speech markers such as "[Music]" / "[BLANK_AUDIO]"
/// (bracketed spans are stripped; any remaining alphanumeric
/// character counts as speech).
fn is_non_speech_transcript(text: &str) -> bool {
    let mut rest = String::new();
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        if c == '[' {
            for inner in chars.by_ref() {
                if inner == ']' {
                    break;
                }
            }
        } else {
            rest.push(c);
        }
    }
    !rest.chars().any(|c| c.is_alphanumeric())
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

    /// Scripted backend: plays back queued extraction replies/errors
    /// and one canned transcript; records attempt shapes.
    struct FakeBackend {
        replies: Vec<Result<String, InferenceError>>,
        transcript: Option<String>,
        attempts: Vec<(bool, bool)>,
        user_texts: Vec<String>,
        system_prompts: Vec<String>,
        temperatures: Vec<f32>,
    }

    impl InferenceBackend for FakeBackend {
        fn extract(&mut self, request: &ExtractionRequest) -> Result<String, InferenceError> {
            self.attempts
                .push((request.extended, request.image_path.is_some()));
            self.user_texts.push(request.user_text.clone());
            self.system_prompts.push(request.system_prompt.clone());
            self.temperatures.push(request.temperature);
            if self.replies.is_empty() {
                return Err(InferenceError::Unavailable("script exhausted".into()));
            }
            self.replies.remove(0)
        }

        fn transcribe(&mut self, _wav_path: &str) -> Result<String, InferenceError> {
            self.transcript
                .clone()
                .ok_or_else(|| InferenceError::Unavailable("no speech".into()))
        }
    }

    const GOOD_JSON: &str = r#"{"keep_image": true, "discard_reason": null, "title": "Email the studio", "summary": "Email the studio tomorrow.", "tags": ["Work", "studio"], "extracted_tasks": [{"title": "Email the studio", "due_text": "tomorrow 14:00"}]}"#;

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
    fn successful_extraction_applies_gate_and_tasks() {
        let mut backend = FakeBackend {
            replies: vec![Ok(GOOD_JSON.to_owned())],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let mut inp = input("emial the studio tomorrow");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(out.mode, CaptureMode::TextImage);
        assert_eq!(out.title, "Email the studio");
        assert_eq!(out.tags, ["work", "studio"]); // core normalize: lowercase+dedup
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
        assert_eq!(out.extracted_tasks[0].due_label, "Tomorrow 14:00");
        assert_eq!(backend.attempts, [(true, true)]);
    }

    #[test]
    fn reasoning_flag_reaches_backend() {
        struct ReasoningProbe(bool);
        impl InferenceBackend for ReasoningProbe {
            fn extract(&mut self, request: &ExtractionRequest) -> Result<String, InferenceError> {
                self.0 = request.enable_reasoning;
                Err(InferenceError::Unavailable("probe".into()))
            }

            fn transcribe(&mut self, _wav_path: &str) -> Result<String, InferenceError> {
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
        let mut backend = FakeBackend {
            replies: vec![Ok(GOOD_JSON.to_owned())],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let mut inp = input("email the studio tomorrow");
        inp.extra_instructions = "Prefer short titles.".to_owned();
        inp.temperature = 0.6;
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert!(backend.system_prompts[0].contains("Prefer short titles."));
        assert_eq!(backend.temperatures, [0.6]);
    }

    #[test]
    fn unparseable_reply_gets_one_corrected_retry() {
        let mut backend = FakeBackend {
            replies: vec![
                Ok("here is your answer {{{".to_owned()),
                Ok(GOOD_JSON.to_owned()),
            ],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let out = process_capture(&input("email the studio"), &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(backend.attempts, [(true, false), (true, false)]);
        assert!(backend.user_texts[1].contains("not valid JSON"));
        assert!(backend.user_texts[1].contains("only the JSON object"));
    }

    #[test]
    fn twice_unparseable_falls_back() {
        let mut backend = FakeBackend {
            replies: vec![Ok("nope".to_owned()), Ok("still nope".to_owned())],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let out = process_capture(&input("email the studio"), &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert_eq!(backend.attempts.len(), 2);
    }

    #[test]
    fn vision_rejection_degrades_to_text_only() {
        let mut backend = FakeBackend {
            replies: vec![
                Err(InferenceError::Rejected("no mmproj".into())),
                Err(InferenceError::Rejected("still no".into())),
                Ok(GOOD_JSON.to_owned()),
            ],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let mut inp = input("email the studio");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        assert_eq!(
            backend.attempts,
            [(true, true), (false, true), (false, false)]
        );
        // Text-only success cannot judge the image: kept, not discarded.
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
    }

    #[test]
    fn image_only_capture_never_discards_its_image() {
        let mut backend = FakeBackend {
            replies: vec![Ok(
                r#"{"keep_image": false, "discard_reason": "lockscreen", "title": "Lock screen", "summary": "A lock screen.", "tags": [], "extracted_tasks": []}"#
                    .to_owned(),
            )],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let mut inp = input("");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.mode, CaptureMode::ImageOnly);
        assert!(out.image_path.is_some());
        assert!(!out.ai_discarded_image);
    }

    #[test]
    fn irrelevant_screen_discards_when_note_present() {
        let mut backend = FakeBackend {
            replies: vec![Ok(
                r#"{"keep_image": false, "discard_reason": "lockscreen", "title": "Coffee run", "summary": "Buy coffee beans.", "tags": [], "extracted_tasks": []}"#
                    .to_owned(),
            )],
            transcript: None,
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let mut inp = input("buy coffee beans");
        inp.image_path = Some("/tmp/shot.png".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert!(out.ai_discarded_image);
        assert!(out.image_path.is_none());
    }

    #[test]
    fn voice_transcript_becomes_utterance_and_body() {
        let mut backend = FakeBackend {
            replies: vec![Ok(GOOD_JSON.to_owned())],
            transcript: Some("email the studio tomorrow".into()),
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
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
    fn bracket_only_transcript_skips_extraction_for_honest_label() {
        assert!(is_non_speech_transcript("[BLANK_AUDIO]"));
        assert!(is_non_speech_transcript("[Music] [silence]"));
        assert!(!is_non_speech_transcript("[Music] play something"));
        assert!(!is_non_speech_transcript("call the dentist"));
        let mut backend = FakeBackend {
            replies: vec![Ok(GOOD_JSON.to_owned())],
            transcript: Some("[Music]".into()),
            attempts: Vec::new(),
            user_texts: Vec::new(),
            system_prompts: Vec::new(),
            temperatures: Vec::new(),
        };
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert!(backend.attempts.is_empty());
        assert_eq!(out.title, VOICE_NO_SPEECH_LABEL);
        assert_eq!(out.summary, VOICE_NO_SPEECH_LABEL);
        assert_eq!(out.transcript.as_deref(), Some("[Music]"));
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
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
}
