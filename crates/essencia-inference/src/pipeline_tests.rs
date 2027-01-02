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
        is_meeting: false,
        context_window_tokens: 0,
        existing_transcript: None,
        tape_kind_override: None,
    }
}

/// Serializes the snapshot-asserting telemetry tests (stage2_attempts,
/// transcribe_error, stage1 verdict, stored-transcript seeding): they
/// all read the same process-global snapshot field, so parallel runs of
/// two of them could fold one run's values into the other's
/// marker-matched read. Other pipeline tests may still interleave
/// freely — their snapshots simply miss the unique markers and the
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
    /// Scripted transcription failure: when set, `transcribe` returns
    /// this error once (take), so the transcribe_error telemetry tests
    /// prove the honest classification paths end to end.
    transcript_error: Option<InferenceError>,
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
            transcript_error: None,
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
        if let Some(err) = self.transcript_error.take() {
            return Err(err);
        }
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
fn text_only_run_never_emits_transcribe_and_emits_processing() {
    let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(
        &input("Email the studio tomorrow"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert!(
        !observer
            .progress
            .iter()
            .any(|(stage, _, _)| *stage == "transcribe"),
        "text-only run must never emit transcribe: {:?}",
        observer.progress
    );
    assert!(
        observer.progress.contains(&("processing", 0, 1)),
        "text-only run must emit processing before Stage 2: {:?}",
        observer.progress
    );
}

#[test]
fn seeded_transcript_skips_transcribe_progress_and_emits_processing() {
    let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
    let mut inp = input("Stored voice note");
    inp.audio_path = Some("/tmp/voice.wav".into());
    inp.existing_transcript = Some("stored transcript from a previous run".to_owned());
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(&inp, &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert!(
        !backend.events.iter().any(|event| event == "transcribe"),
        "seeded transcript must not call Whisper"
    );
    assert!(
        !observer
            .progress
            .iter()
            .any(|(stage, _, _)| *stage == "transcribe"),
        "seeded run must never emit transcribe: {:?}",
        observer.progress
    );
    assert!(observer.progress.contains(&("processing", 0, 1)));
}

#[test]
fn voice_run_emits_transcribe_then_processing() {
    let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
    backend.transcript = Some("Email the studio tomorrow".to_owned());
    let mut inp = input("");
    inp.audio_path = Some("/tmp/voice.wav".into());
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(&inp, &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert_eq!(
        observer.progress,
        vec![
            ("transcribe", 0, 1),
            ("transcribe", 1, 1),
            ("processing", 0, 1),
        ]
    );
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
    let mut backend = FakeBackend::new(vec![Ok("nope".to_owned()), Ok("still nope".to_owned())]);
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
    let coffee =
        r#"{"title":"Coffee run","summary":"Buy coffee beans.","tags":[],"extracted_tasks":[]}"#;
    let mut backend = FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(coffee.to_owned())]);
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
    let coffee =
        r#"{"title":"Coffee run","summary":"Buy coffee beans.","tags":[],"extracted_tasks":[]}"#;
    let mut backend = FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(coffee.to_owned())]);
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
    let _stage2_guard = lock_stage2_test();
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

/// Transcription honesty: a Tape whose whisper pass returns an empty
/// transcript (no speech) records the fixed "no_speech" class label and
/// still falls back deterministically with the raw assets kept. The
/// unique tuple (label + zero stage2 attempts + no tape classify) makes
/// the read provably this run's snapshot under parallel tests.
#[test]
fn pipeline_telemetry_records_no_speech_on_empty_transcript() {
    let _stage2_guard = lock_stage2_test();
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.is_meeting = true;
        let mut backend = FakeBackend::new(vec![]);
        backend.transcript = Some(String::new());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.transcribe_error.as_deref() == Some("no_speech")
            && telemetry.stage2_attempts == 0
            && telemetry.tape_kind.is_none()
        {
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
}

/// A missing speech model is its own class ("no_speech_model"), never
/// conflated with a silent recording: the Unavailable message carrying
/// "no speech model" must win the substring order inside the classifier.
#[test]
fn pipeline_telemetry_records_no_speech_model_class() {
    let _stage2_guard = lock_stage2_test();
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.is_meeting = true;
        let mut backend = FakeBackend::new(vec![]);
        backend.transcript_error = Some(InferenceError::Unavailable(
            "no speech model selected".to_owned(),
        ));
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.transcribe_error.as_deref() == Some("no_speech_model")
            && telemetry.stage2_attempts == 0
            && telemetry.tape_kind.is_none()
        {
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
}

/// An unreadable WAV file records the "wav_io" class label (fixed
/// vocabulary only — the error's own message never reaches telemetry).
#[test]
fn pipeline_telemetry_records_wav_io_class() {
    let _stage2_guard = lock_stage2_test();
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut inp = input("");
        inp.audio_path = Some("/tmp/voice.wav".into());
        inp.is_meeting = true;
        let mut backend = FakeBackend::new(vec![]);
        backend.transcript_error = Some(InferenceError::Io(
            "reading WAV file failed: /tmp/voice.wav".to_owned(),
        ));
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.transcribe_error.as_deref() == Some("wav_io")
            && telemetry.stage2_attempts == 0
            && telemetry.tape_kind.is_none()
        {
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
}

/// A successful transcription leaves the label at None: the unique 8-char
/// OCR marker (useful_content gate + fast-path stage2 = attempts 1) makes
/// the read provably this run's snapshot under parallel tests.
#[test]
fn pipeline_telemetry_leaves_transcribe_error_none_on_success() {
    let _stage2_guard = lock_stage2_test();
    let gate = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"ZZTT4ABC","scene":"A telemetry probe."}"#;
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut inp = input("email the studio");
        inp.image_path = Some("/tmp/shot.png".into());
        inp.audio_path = Some("/tmp/voice.wav".into());
        let mut backend = FakeBackend::new(vec![Ok(gate.to_owned()), Ok(GOOD_JSON.to_owned())]);
        backend.transcript = Some("email the studio tomorrow".into());
        let out = process_capture(&inp, &mut backend, fixed_now());
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.ocr_chars == Some(8)
            && telemetry.screen_type.as_deref() == Some("useful_content")
            && telemetry.stage2_attempts == 1
            && telemetry.ocr_seeded_whisper
        {
            assert_eq!(telemetry.transcribe_error, None);
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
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
    let mut backend = FakeBackend::new(vec![Ok(USEFUL_GATE.to_owned()), Ok(packing.to_owned())]);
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
    let coffee = r#"{"title":"Coffee run","summary":"Buy coffee.","tags":[],"extracted_tasks":[]}"#;
    let mut backend = FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(coffee.to_owned())]);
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
    let mut backend = FakeBackend::new(vec![Ok(LOCKSCREEN_GATE.to_owned()), Ok(widget.to_owned())]);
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
    let mut backend = FakeBackend::new(vec![Ok(USEFUL_GATE.to_owned()), Ok(GOOD_JSON.to_owned())]);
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

/// Observer that records every progress report and can flip cancelled,
/// so Meeting Mode tests assert both the stage order and the cancel gate.
struct RecordingObserver {
    progress: Vec<(&'static str, u64, u64)>,
    cancel_after: Option<usize>,
    checks: std::cell::Cell<usize>,
}

impl RecordingObserver {
    fn new() -> Self {
        Self {
            progress: Vec::new(),
            cancel_after: None,
            checks: std::cell::Cell::new(0),
        }
    }

    fn cancelling(mut self, after: usize) -> Self {
        self.cancel_after = Some(after);
        self
    }
}

impl PipelineObserver for RecordingObserver {
    fn on_progress(&mut self, stage: &'static str, completed: u64, total: u64) {
        self.progress.push((stage, completed, total));
    }

    fn is_cancelled(&self) -> bool {
        let count = self.checks.get() + 1;
        self.checks.set(count);
        self.cancel_after.is_some_and(|after| count > after)
    }
}

fn meeting_input(text: &str) -> CapturePipelineInput {
    let mut inp = input(text);
    inp.is_meeting = true;
    inp.audio_path = Some("/tmp/meeting.wav".into());
    inp
}

fn long_transcript(words: usize) -> String {
    (0..words)
        .map(|index| format!("word{index}"))
        .collect::<Vec<_>>()
        .join(" ")
}

const CLASSIFY_MEETING_REPLY: &str = r#"{"kind":"meeting"}"#;
const MAP_REPLY: &str =
    r#"{"summary":"Scoped Phase 1.","key_points":["Ship Friday"],"open_items":[],"tasks":[]}"#;
const REDUCE_REPLY: &str = r#"{"title":"Phase 1 planning","overview":"Scoped the first phase.","key_points":["Ship Friday"],"highlights":["Budget approved"],"open_items":["Ask legal"],"tags":["Planning"],"tasks":[{"title":"Kaiya: ship Phase 1","due_text":"Friday"}]}"#;

#[test]
fn meeting_mode_runs_map_then_reduce_and_keeps_markers() {
    // One classify pass, then one Map reply per chunk (the pipeline splits
    // on the engine's default budget), then exactly one Reduce.
    let chunk_count = split_transcript_chunks(&long_transcript(1400), 4500).len();
    assert!(chunk_count > 1, "test needs a multi-chunk transcript");
    let mut replies: Vec<Result<String, InferenceError>> =
        vec![Ok(CLASSIFY_MEETING_REPLY.to_owned())];
    replies.extend((0..chunk_count).map(|_| Ok(MAP_REPLY.to_owned())));
    replies.push(Ok(REDUCE_REPLY.to_owned()));
    let mut backend = FakeBackend::new(replies);
    backend.transcript = Some(long_transcript(1400));
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(
        &meeting_input("[00:12] kickoff\n[01:02] decision"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    // Classify ran first, then Map per chunk, then one Reduce.
    assert_eq!(
        backend.system_prompts.first().map(String::as_str),
        Some(crate::prompt::TAPE_CLASSIFY_PROMPT)
    );
    let map_calls = backend
        .system_prompts
        .iter()
        .filter(|prompt| prompt.starts_with(crate::prompt::MEETING_MAP_PROMPT))
        .count();
    assert_eq!(map_calls, chunk_count, "one Map call per chunk");
    assert_eq!(
        backend.system_prompts.last().map(String::as_str),
        Some(crate::prompt::MEETING_REDUCE_PROMPT)
    );
    // Body keeps the user's markers only; the transcript is never pasted over it.
    assert_eq!(out.body, "[00:12] kickoff\n[01:02] decision");
    assert!(out.transcript.is_some());
    // Tape Mode slice 1: the canonical `tape` tag leads; the legacy
    // spelling is never forced alongside it.
    assert_eq!(out.tags.first().map(String::as_str), Some("tape"));
    assert!(!out.tags.iter().any(|tag| tag == "meeting"));
    assert_eq!(out.title, "Phase 1 planning");
    assert_eq!(out.extracted_tasks.len(), 1);
    assert_eq!(out.extracted_tasks[0].title, "Kaiya: ship Phase 1");
    // Progress reports transcribe, classify, map per chunk, then reduce.
    assert!(
        observer
            .progress
            .iter()
            .any(|(stage, _, _)| *stage == "transcribe")
    );
    assert!(
        observer
            .progress
            .iter()
            .any(|(stage, _, _)| *stage == "classify")
    );
    assert!(
        observer
            .progress
            .iter()
            .any(|(stage, _, _)| *stage == "map")
    );
    assert_eq!(
        observer.progress.last().map(|(stage, _, _)| *stage),
        Some("reduce")
    );
    // Classify strictly precedes the first Map report.
    let classify_done = observer
        .progress
        .iter()
        .position(|(stage, completed, _)| *stage == "classify" && *completed == 1)
        .expect("classify completion report");
    let first_map = observer
        .progress
        .iter()
        .position(|(stage, _, _)| *stage == "map")
        .expect("map report");
    assert!(classify_done < first_map, "classify must finish before Map");
    // Per-stage generation caps: classify 24, Map 384, Reduce 768
    // (ADR-0111, Tape Mode slice 1).
    assert_eq!(
        backend.max_token_caps.first().copied().flatten(),
        Some(MEETING_CLASSIFY_MAX_TOKENS)
    );
    assert!(
        backend.max_token_caps.iter().all(|cap| {
            *cap == Some(MEETING_CLASSIFY_MAX_TOKENS)
                || *cap == Some(MEETING_MAP_MAX_TOKENS)
                || *cap == Some(MEETING_REDUCE_MAX_TOKENS)
        }),
        "every Meeting call must carry its per-stage cap"
    );
}

#[test]
fn meeting_mode_single_chunk_short_circuits_to_reduce() {
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok(
            r#"{"title":"Standup","overview":"Short sync.","key_points":[],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#
                .to_owned(),
        ),
    ]);
    backend.transcript = Some("quick standup, nothing blocked".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    // Classify + Reduce only: straight to Reduce, no Map pass.
    assert_eq!(backend.system_prompts.len(), 2);
    assert_eq!(
        backend.system_prompts[0],
        crate::prompt::TAPE_CLASSIFY_PROMPT
    );
    assert_eq!(
        backend.system_prompts[1],
        crate::prompt::MEETING_REDUCE_PROMPT
    );
    assert_eq!(out.body, "");
    assert_eq!(out.tags, vec!["tape".to_owned()]);
}

#[test]
fn long_transcript_without_the_flag_still_uses_meeting_mode() {
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok(
            r#"{"title":"Long review","overview":"Long.","key_points":[],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#
                .to_owned(),
        ),
    ]);
    backend.transcript = Some(long_transcript(1400));
    let mut inp = input("");
    inp.audio_path = Some("/tmp/meeting.wav".into());
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(&inp, &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.tags.first().map(String::as_str), Some("tape"));
    assert!(out.transcript.is_some());
}

#[test]
fn cancelled_meeting_run_falls_back_and_keeps_transcript() {
    let mut backend = FakeBackend::new(vec![Ok(
        r#"{"title":"x","overview":"y","key_points":[],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#
            .to_owned(),
    )]);
    backend.transcript = Some(long_transcript(1400));
    let transcript = backend.transcript.clone().unwrap();
    let mut observer = RecordingObserver::new().cancelling(0);
    let out = process_capture_with_hooks(
        &meeting_input("[00:12] kickoff"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    // Cancelled before any stage (not even the classifier): honest
    // fallback, nothing fabricated, canonical tape tag applied.
    assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
    assert!(backend.system_prompts.is_empty());
    assert_eq!(out.tags, vec!["tape".to_owned()]);
    assert_eq!(out.body, "[00:12] kickoff");
    assert_eq!(out.transcript.as_deref(), Some(transcript.as_str()));
}

/// Tape-path no-speech pin: whisper's bracket-only "[BLANK_AUDIO]"
/// marker (no body markers) must never reach `run_meeting_map_reduce` —
/// the map-reduce path narrates a fabricated meeting summary from it.
/// Zero LLM calls (only the transcription ran), the honest "no_speech"
/// telemetry class, and the deterministic tape fallback: canonical
/// `tape` tag, no transcript, and the marker never leaks into the title.
/// Serialized against the other snapshot-asserting telemetry tests
/// (they share the process-global snapshot field).
#[test]
fn tape_bracket_only_transcript_falls_back_without_llm() {
    let _stage2_guard = lock_stage2_test();
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(vec![]);
        backend.transcript = Some("[BLANK_AUDIO]".to_owned());
        let mut observer = RecordingObserver::new();
        let out = process_capture_with_hooks(
            &meeting_input(""),
            &mut backend,
            fixed_now(),
            &mut observer,
        );
        // Zero LLM calls: the transcript was the only backend activity.
        assert_eq!(backend.events, vec!["transcribe".to_owned()]);
        assert!(backend.system_prompts.is_empty());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert_eq!(out.transcript, None);
        assert_eq!(out.tags, vec!["tape".to_owned()]);
        assert!(
            !out.title.contains("BLANK_AUDIO"),
            "the bracket marker must never leak into the title"
        );
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.transcribe_error.as_deref() == Some("no_speech")
            && telemetry.stage2_attempts == 0
            && telemetry.tape_kind.is_none()
        {
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
}

/// Tape-path no-speech pin, marker variant: a timestamped "[00:00]
/// [BLANK_AUDIO]" transcript with the user's `[MM:SS]` body markers
/// keeps the markers verbatim in the body, the title stays the honest
/// "Tape" (never the bracket marker, and a bare stamp is never a title),
/// and zero LLM calls run. Serialized against the other snapshot-
/// asserting telemetry tests.
#[test]
fn tape_bracket_only_with_body_markers_keeps_markers_and_tape_title() {
    let _stage2_guard = lock_stage2_test();
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(vec![]);
        backend.transcript = Some("[00:00] [BLANK_AUDIO]".to_owned());
        let mut observer = RecordingObserver::new();
        let out = process_capture_with_hooks(
            &meeting_input("[00:14]\n[00:39]"),
            &mut backend,
            fixed_now(),
            &mut observer,
        );
        assert!(backend.system_prompts.is_empty());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        // Markers preserved verbatim in the body; the transcript never
        // overwrites them and the title never leaks the marker.
        assert_eq!(out.body, "[00:14]\n[00:39]");
        assert_eq!(out.title, "Tape");
        assert_eq!(out.tags, vec!["tape".to_owned()]);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.transcribe_error.as_deref() == Some("no_speech")
            && telemetry.stage2_attempts == 0
            && telemetry.tape_kind.is_none()
        {
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
}

/// The bracket-only gate must not swallow real speech: a transcript with
/// a bracket marker AND spoken words still runs the full map-reduce
/// pipeline (classify first, then Reduce), transcript intact.
#[test]
fn tape_spoken_words_after_marker_still_run_map_reduce() {
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok(REDUCE_REPLY.to_owned()),
    ]);
    backend.transcript = Some("[Music] actual spoken meeting words".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(
        backend.system_prompts.first().map(String::as_str),
        Some(crate::prompt::TAPE_CLASSIFY_PROMPT)
    );
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert_eq!(out.title, "Phase 1 planning");
    assert!(out.transcript.is_some());
}

#[test]
fn speaker_labeled_non_speech_gate_handles_timestamps_and_labels() {
    assert!(is_non_speech_transcript(
        "[00:00] Speaker 1: [Music]\n[00:12] Speaker 2: [Coughing]"
    ));
    assert!(is_non_speech_transcript(
        "[00:00] Speaker 1: [Music]\n\n[00:12] Speaker 2: [Coughing]\n"
    ));
    assert!(is_non_speech_transcript("[1:02:03] Alice: [BLANK_AUDIO]"));
    assert!(is_non_speech_transcript(
        "[00:00] Speaker 1: [Music] [Coughing]"
    ));
    assert!(!is_non_speech_transcript(
        "[00:00] Speaker 1: [Music] Let's start the meeting."
    ));
    assert!(!is_non_speech_transcript("Note: [draft]"));
    assert!(!is_non_speech_transcript("   \n  "));
    assert!(!is_non_speech_transcript("[00:00]"));
    assert!(!is_non_speech_transcript("[00:00] Speaker 1:"));
    assert!(!is_non_speech_transcript("[00:00]Speaker 1: [Music]"));
    assert!(!is_non_speech_transcript("[00:00] Speaker 1: [a [b]]"));
    assert!(!is_non_speech_transcript("[00:00] Speaker 1: [a [b]"));
    assert!(!is_non_speech_transcript("[00:00] Speaker 1: [unclosed"));
}

#[test]
fn tape_speaker_labeled_non_speech_falls_back_without_llm() {
    let _stage2_guard = lock_stage2_test();
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(vec![]);
        backend.transcript =
            Some("[00:00] Speaker 1: [Music]\n[00:12] Speaker 2: [Coughing]".to_owned());
        let mut observer = RecordingObserver::new();
        let out = process_capture_with_hooks(
            &meeting_input(""),
            &mut backend,
            fixed_now(),
            &mut observer,
        );
        assert_eq!(backend.events, vec!["transcribe".to_owned()]);
        assert!(backend.system_prompts.is_empty());
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        assert_eq!(out.transcript, None);
        assert_eq!(out.tags, vec!["tape".to_owned()]);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.transcribe_error.as_deref() == Some("no_speech")
            && telemetry.stage2_attempts == 0
            && telemetry.tape_kind.is_none()
        {
            return;
        }
    }
    panic!("transcribe_error snapshot never reflected this run under parallel tests");
}

#[test]
fn tape_speaker_labeled_speech_after_marker_runs_map_reduce() {
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok(REDUCE_REPLY.to_owned()),
    ]);
    backend.transcript = Some("[00:00] Speaker 1: [Music] Let's start the meeting.".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(
        backend.system_prompts.first().map(String::as_str),
        Some(crate::prompt::TAPE_CLASSIFY_PROMPT)
    );
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert_eq!(out.title, "Phase 1 planning");
    assert!(out.transcript.is_some());
}

#[test]
fn reduce_parse_failure_retries_once_with_grammar() {
    // Reduce is the one call whose parse failure sinks the run, so an
    // unparseable first reply earns exactly one grammar-enforced retry.
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok("not json at all".to_owned()),
        Ok(REDUCE_REPLY.to_owned()),
    ]);
    backend.transcript = Some("quick standup, nothing blocked".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.title, "Phase 1 planning");
    let reduce_calls = backend
        .system_prompts
        .iter()
        .filter(|prompt| prompt.starts_with(crate::prompt::MEETING_REDUCE_PROMPT))
        .count();
    assert_eq!(reduce_calls, 2, "one retry, never a ladder");
    assert!(
        backend
            .user_texts
            .last()
            .is_some_and(|t| t.contains("Return ONLY a single valid JSON object")),
        "retry should nudge greedy engines with a formatting instruction"
    );
    // Fast path first (the grammar scan is what blew the CPU decode
    // deadline), grammar on the retry only.
    assert_eq!(
        backend.grammar_flags,
        [false, false, true],
        "fast attempt then one grammar-enforced retry"
    );
    assert_eq!(
        backend.max_token_caps,
        vec![
            Some(MEETING_CLASSIFY_MAX_TOKENS),
            Some(MEETING_REDUCE_MAX_TOKENS),
            Some(MEETING_REDUCE_MAX_TOKENS),
        ]
    );
    // The canonical tag leads; the model's own tag follows.
    assert_eq!(out.tags, vec!["tape".to_owned(), "planning".to_owned()]);
    assert_eq!(out.body, "");
}

#[test]
fn meeting_fallback_strips_leading_timestamp_from_title() {
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok("not json at all".to_owned()),
        Ok("still not json".to_owned()),
    ]);
    backend.transcript = Some("[00:00] hello everyone. Second sentence.".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.title, "Hello everyone");
}

#[test]
fn meeting_fallback_titles_from_transcript_when_no_markers() {
    // A cancelled meeting with no markers must not fall back to the
    // empty-utterance voice label while a real transcript exists: the
    // title derives from the first transcript sentence instead.
    let mut backend = FakeBackend::new(vec![]);
    backend.transcript = Some(
        "Kaiya owns the rollout plan for the beta channel. Legal review is pending.".to_owned(),
    );
    let mut observer = RecordingObserver::new().cancelling(0);
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
    assert_eq!(
        out.title,
        "Kaiya owns the rollout plan for the beta channel"
    );
    assert_eq!(out.body, "");
    assert_eq!(out.tags, vec!["tape".to_owned()]);
    assert!(out.transcript.is_some());
}

#[test]
fn meeting_fallback_titles_from_transcript_over_bare_markers() {
    // A fallback Tape with bare `[MM:SS]` markers and a transcript: the
    // title derives from the first transcript sentence — a bare stamp
    // line is never the title.
    let mut backend = FakeBackend::new(vec![]);
    backend.transcript = Some("The roadmap was approved. Follow-ups remain.".to_owned());
    let mut observer = RecordingObserver::new().cancelling(0);
    let out = process_capture_with_hooks(
        &meeting_input("[00:14]\n[00:46]"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
    assert_eq!(out.title, "The roadmap was approved");
    assert_eq!(out.summary, out.title);
    assert_eq!(out.body, "[00:14]\n[00:46]");
    assert_eq!(out.tags, vec!["tape".to_owned()]);
}

#[test]
fn meeting_fallback_title_uses_plain_line_then_honest_label() {
    // No transcript: the first non-marker plain line titles the tape;
    // markers-only input falls to the honest "Tape" label.
    let mut backend = FakeBackend::new(vec![]);
    let mut observer = RecordingObserver::new().cancelling(0);
    let plain = process_capture_with_hooks(
        &meeting_input("[00:14]\nShip the beta draft"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    assert_eq!(plain.ai_status, AI_STATUS_FALLBACK);
    assert_eq!(plain.title, "Ship the beta draft");

    let mut bare_backend = FakeBackend::new(vec![]);
    let mut bare_observer = RecordingObserver::new().cancelling(0);
    let bare = process_capture_with_hooks(
        &meeting_input("[00:14]\n[00:46]"),
        &mut bare_backend,
        fixed_now(),
        &mut bare_observer,
    );
    assert_eq!(bare.ai_status, AI_STATUS_FALLBACK);
    assert_eq!(bare.title, "Tape");
    assert_eq!(bare.summary, "Tape");
}

#[test]
fn plain_process_capture_never_reports_progress() {
    let mut backend = FakeBackend::new(vec![Ok(GOOD_JSON.to_owned())]);
    backend.transcript = Some("call mom".to_owned());
    let mut inp = input("");
    inp.audio_path = Some("/tmp/voice.wav".into());
    let out = process_capture(&inp, &mut backend, fixed_now());
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert!(!out.tags.contains(&"meeting".to_owned()));
    assert!(!out.tags.contains(&"tape".to_owned()));
}

// ---------------------------------------------------------------------------
// Tape Mode slice 1: classifier, 4-way prompts, marker emphasis, tag compat.
// ---------------------------------------------------------------------------

#[test]
fn tape_classifier_runs_before_map_on_marker_stripped_text() {
    // A long transcript carries inline stamps; the classifier sees the
    // marker-agnostic excerpt and runs before any Map call.
    let transcript = format!(
        "[00:00] {} [01:15] {} [02:30] {}",
        long_transcript(500),
        long_transcript(500),
        long_transcript(500)
    );
    let chunk_count = split_transcript_chunks(&transcript, 4500).len();
    assert!(chunk_count > 1, "test needs a multi-chunk transcript");
    let mut replies: Vec<Result<String, InferenceError>> =
        vec![Ok(CLASSIFY_MEETING_REPLY.to_owned())];
    replies.extend((0..chunk_count).map(|_| Ok(MAP_REPLY.to_owned())));
    replies.push(Ok(REDUCE_REPLY.to_owned()));
    let mut backend = FakeBackend::new(replies);
    backend.transcript = Some(transcript);
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(
        &meeting_input("[00:12] kickoff\n[01:02] decision"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    // Classify is the first extract call, over marker-free text.
    assert_eq!(
        backend.system_prompts.first().map(String::as_str),
        Some(crate::prompt::TAPE_CLASSIFY_PROMPT)
    );
    let classify_input = backend.user_texts.first().cloned().unwrap_or_default();
    assert!(
        !classify_input.contains("[00:00]"),
        "stamp leaked to classifier"
    );
    assert!(
        !classify_input.contains("[01:15]"),
        "stamp leaked to classifier"
    );
    assert!(
        !classify_input.contains("[02:30]"),
        "stamp leaked to classifier"
    );
    // Classify progress brackets the call: (0,1) then (1,1), before Map.
    let classify_reports: Vec<&(&'static str, u64, u64)> = observer
        .progress
        .iter()
        .filter(|(stage, _, _)| *stage == "classify")
        .collect();
    assert_eq!(
        classify_reports
            .iter()
            .map(|(_, completed, total)| (*completed, *total))
            .collect::<Vec<_>>(),
        vec![(0, 1), (1, 1)]
    );
}

/// Does the process-global snapshot describe this run (tape runs carry no
/// image, so `screen_type` stays `None`)? Other tests write the same field,
/// so callers reset before the run, hold [`lock_stage2_test`], and re-arm.
fn tape_attempts_snapshot_matches(expected: u32) -> bool {
    last_pipeline_telemetry().is_some_and(|telemetry| {
        telemetry.stage2_attempts == expected && telemetry.screen_type.is_none()
    })
}

#[test]
fn tape_stages_run_the_fast_path_and_force_reasoning_off() {
    // Happy path: every tape stage (Classify, Map, Reduce) sends the Stage 2
    // fast-path shape — extended on, reasoning forced off, and the
    // 248k-vocabulary grammar scan OFF (that scan is what blew the CPU
    // decode deadline on-device). Reasoning stays off regardless of the
    // user's toggle, so the retry grammar can still attach. Matches Desktop
    // `llm.rs` (`chat_template_kwargs.enable_thinking = false`).
    let _stage2_guard = lock_stage2_test();
    let transcript = format!(
        "[00:00] {} [01:15] {} [02:30] {}",
        long_transcript(500),
        long_transcript(500),
        long_transcript(500)
    );
    let chunk_count = split_transcript_chunks(&transcript, 4500).len();
    assert!(chunk_count > 1, "test needs a multi-chunk transcript");
    let replies = || {
        let mut scripted: Vec<Result<String, InferenceError>> =
            vec![Ok(CLASSIFY_MEETING_REPLY.to_owned())];
        scripted.extend((0..chunk_count).map(|_| Ok(MAP_REPLY.to_owned())));
        scripted.push(Ok(REDUCE_REPLY.to_owned()));
        scripted
    };
    let mut attempts_seen = false;
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(replies());
        backend.transcript = Some(transcript.clone());
        let mut inp = meeting_input("[00:12] kickoff\n[01:02] decision");
        inp.enable_reasoning = true;
        let mut observer = RecordingObserver::new();
        let out = process_capture_with_hooks(&inp, &mut backend, fixed_now(), &mut observer);
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        // Classify (1) + Map (one per chunk) + Reduce (1).
        assert_eq!(
            backend.reasoning_flags.len(),
            chunk_count + 2,
            "expected classify + map + reduce, no retry on a clean reply"
        );
        assert!(
            backend.reasoning_flags.iter().all(|&flag| !flag),
            "tape stage leaked reasoning: {:?}",
            backend.reasoning_flags
        );
        assert!(
            backend.grammar_flags.iter().all(|&flag| !flag),
            "tape fast path ran the grammar scan: {:?}",
            backend.grammar_flags
        );
        assert!(
            backend.attempts.iter().all(|&(extended, _)| extended),
            "tape stage ran a non-extended attempt"
        );
        if tape_attempts_snapshot_matches(1) {
            attempts_seen = true;
            break;
        }
    }
    assert!(
        attempts_seen,
        "stage2_attempts snapshot never reflected this tape run"
    );
}

#[test]
fn tape_reduce_parse_failure_earns_one_grammar_retry() {
    // An unparseable Reduce reply (never a backend error) buys exactly one
    // grammar-enforced retry, and the run reports both attempts.
    let _stage2_guard = lock_stage2_test();
    let replies = || {
        vec![
            Ok(CLASSIFY_MEETING_REPLY.to_owned()),
            Ok("reduce {{{ not json".to_owned()),
            Ok(REDUCE_REPLY.to_owned()),
        ]
    };
    let mut attempts_seen = false;
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(replies());
        backend.transcript = Some("quick planning call, nothing blocked".to_owned());
        let mut observer = RecordingObserver::new();
        let out = process_capture_with_hooks(
            &meeting_input(""),
            &mut backend,
            fixed_now(),
            &mut observer,
        );
        assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
        // Classify (fast) + Reduce attempt 1 (fast) + Reduce attempt 2 (grammar).
        assert_eq!(backend.grammar_flags, [false, false, true]);
        assert!(
            backend.reasoning_flags.iter().all(|&flag| !flag),
            "tape retry leaked reasoning"
        );
        if tape_attempts_snapshot_matches(2) {
            attempts_seen = true;
            break;
        }
    }
    assert!(
        attempts_seen,
        "stage2_attempts snapshot never reflected the retry"
    );
}

#[test]
fn tape_backend_timeout_never_buys_a_retry() {
    // A decode timeout on Attempt 1 fails the classifier open to General at
    // once: no second call, no second deadline.
    let mut backend = FakeBackend::new(vec![
        Err(InferenceError::Timeout("decode deadline".to_owned())),
        Ok(MAP_REPLY.to_owned()),
        Ok(REDUCE_REPLY.to_owned()),
    ]);
    backend.transcript = Some("quick planning call, nothing blocked".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    let classify_calls = backend
        .system_prompts
        .iter()
        .filter(|prompt| prompt.as_str() == crate::prompt::TAPE_CLASSIFY_PROMPT)
        .count();
    assert_eq!(
        classify_calls, 1,
        "classifier retried after a backend timeout"
    );
    // Fail-open kind: the General Reduce variant, and the fast-path shape.
    assert!(
        backend.grammar_flags.iter().all(|&flag| !flag),
        "tape stage ran the grammar scan after a timeout"
    );
    assert_eq!(
        backend.system_prompts.last().map(String::as_str),
        Some(crate::prompt::tape_reduce_prompt(TapeKind::General).as_str())
    );
}

#[test]
fn tape_lecture_routing_uses_key_concepts_heading() {
    // A lecture-classified recording still routes through Map-Reduce
    // (the tape tag routing), and the summary heading follows the kind.
    let mut backend = FakeBackend::new(vec![
        Ok(r#"{"kind":"lecture"}"#.to_owned()),
        Ok(
            r#"{"title":"Photosynthesis lecture","overview":"The lecture covered plant cells.","key_points":["Chloroplasts capture light"],"highlights":[],"open_items":[],"tags":["Biology"],"tasks":[]}"#
                .to_owned(),
        ),
    ]);
    backend.transcript = Some("quick lecture, nothing blocked".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    // The Reduce call used the Lecture variant.
    assert_eq!(
        backend.system_prompts.last().map(String::as_str),
        Some(crate::prompt::tape_reduce_prompt(TapeKind::Lecture).as_str())
    );
    // Kind-aware heading, and the legacy tag is never forced on.
    assert!(
        out.summary.contains("Key concepts:"),
        "summary: {}",
        out.summary
    );
    assert!(!out.summary.contains("Key decisions:"));
    assert_eq!(out.tags, vec!["tape".to_owned(), "biology".to_owned()]);
}

#[test]
fn tape_kind_override_skips_classifier_and_routes_directly() {
    let mut backend = FakeBackend::new(vec![Ok(
        r#"{"title":"Photosynthesis lecture","overview":"Plant cells.","key_points":["Chloroplasts capture light"],"highlights":[],"open_items":[],"tags":["Biology"],"tasks":[]}"#
            .to_owned(),
    )]);
    backend.transcript = Some("quick lecture, nothing blocked".to_owned());
    let mut input = meeting_input("");
    input.tape_kind_override = Some(TapeKind::Lecture);
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(&input, &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert_eq!(
        backend.system_prompts.len(),
        1,
        "fixed tape_kind_override skips classifier call"
    );
    assert!(
        backend
            .system_prompts
            .iter()
            .all(|p| !p.contains("Classify one recording transcript")),
        "classifier prompt must not be sent when overridden"
    );
    assert_eq!(
        backend.system_prompts[0],
        crate::prompt::tape_reduce_prompt(TapeKind::Lecture)
    );
    assert!(out.summary.contains("Key concepts:"));
}

#[test]
fn tape_classifier_failure_degrades_to_general() {
    // An unparseable classifier reply earns the one grammar-enforced retry,
    // then still fails open to General: the run completes with the General
    // prompt variants.
    let mut backend = FakeBackend::new(vec![
        Ok("not json at all".to_owned()),
        Ok("still not json".to_owned()),
        Ok(
            r#"{"title":"Mixed recording","overview":"Mixed.","key_points":["Mixed topics covered"],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#
                .to_owned(),
        ),
    ]);
    backend.transcript = Some("quick recording, nothing blocked".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    let classify_calls = backend
        .system_prompts
        .iter()
        .filter(|prompt| prompt.as_str() == crate::prompt::TAPE_CLASSIFY_PROMPT)
        .count();
    assert_eq!(classify_calls, 2, "classifier fast path + grammar retry");
    assert_eq!(
        backend.system_prompts.last().map(String::as_str),
        Some(crate::prompt::tape_reduce_prompt(TapeKind::General).as_str())
    );
    assert!(
        out.summary.contains("Key points:"),
        "summary: {}",
        out.summary
    );
    assert_eq!(out.tags.first().map(String::as_str), Some("tape"));
}

#[test]
fn tape_marked_moments_inject_into_map_input_only() {
    // The user's markers ride the Map chunk inputs as a "Marked moments:"
    // header; they never reach the multi-chunk Reduce input, the summary,
    // or the body.
    let chunk_count = split_transcript_chunks(&long_transcript(1400), 4500).len();
    assert!(chunk_count > 1, "test needs a multi-chunk transcript");
    let mut replies: Vec<Result<String, InferenceError>> =
        vec![Ok(CLASSIFY_MEETING_REPLY.to_owned())];
    replies.extend((0..chunk_count).map(|_| Ok(MAP_REPLY.to_owned())));
    replies.push(Ok(REDUCE_REPLY.to_owned()));
    let mut backend = FakeBackend::new(replies);
    backend.transcript = Some(long_transcript(1400));
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(
        &meeting_input("[00:41] important decision\n[01:15] budget"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    // Calls: classify, Map×chunk_count, Reduce. The first Map input
    // carries both markers (the transcript has no stamps, so everything
    // lands in chunk 0) with the exact header shape, and the chunk body
    // follows the header untouched.
    let first_map_input = backend.user_texts.get(1).cloned().unwrap_or_default();
    assert!(
        first_map_input.starts_with("Marked moments: [00:41], [01:15]\n\nword0 "),
        "map input: {first_map_input}"
    );
    // Multi-chunk Reduce sees no markers at all.
    let reduce_input = backend.user_texts.last().cloned().unwrap_or_default();
    assert!(
        !reduce_input.contains("Marked moments:"),
        "reduce input: {reduce_input}"
    );
    assert!(
        !reduce_input.contains("[00:41]"),
        "reduce input: {reduce_input}"
    );
    // Summary stays clean prose; body keeps the markers verbatim.
    assert!(!out.summary.contains("[00:41]"), "summary: {}", out.summary);
    assert!(!out.summary.contains("[01:15]"), "summary: {}", out.summary);
    assert_eq!(out.body, "[00:41] important decision\n[01:15] budget");
}

#[test]
fn tape_tag_survives_normalization_in_pipeline() {
    // Model tags mixing the canonical and legacy spellings normalize to a
    // single canonical `tape` leading the list.
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok(
            r#"{"title":"Planning","overview":"Scoped.","key_points":[],"highlights":[],"open_items":[],"tags":["Planning","tape","MEETING"],"tasks":[]}"#
                .to_owned(),
        ),
    ]);
    backend.transcript = Some("quick standup, nothing blocked".to_owned());
    let mut observer = RecordingObserver::new();
    let out =
        process_capture_with_hooks(&meeting_input(""), &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.tags, vec!["tape".to_owned(), "planning".to_owned()]);
}

#[test]
fn tape_fallback_title_uses_first_sentence_not_marker() {
    // An empty Reduce title falls back to the transcript's first spoken
    // sentence — never the user's bare `[00:12]` marker line.
    let mut backend = FakeBackend::new(vec![
        Ok(CLASSIFY_MEETING_REPLY.to_owned()),
        Ok(
            r#"{"title":"","overview":"Scoped.","key_points":[],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#
                .to_owned(),
        ),
    ]);
    backend.transcript = Some("The roadmap was approved. Follow-ups remain.".to_owned());
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(
        &meeting_input("[00:12] kickoff"),
        &mut backend,
        fixed_now(),
        &mut observer,
    );
    assert_eq!(out.title, "The roadmap was approved");
    assert!(!out.title.contains("[00:12]"), "title: {}", out.title);
    assert_eq!(out.body, "[00:12] kickoff");
}

// ---------------------------------------------------------------------------
// Transcript-fed runs (debug harness tape bench): a stored transcript
// replaces the speech backend entirely.
// ---------------------------------------------------------------------------

#[test]
fn tape_run_reuses_stored_transcript_without_whisper() {
    // audio_path = None with a stored transcript: the harness tape bench
    // shape — Classify, one Map per chunk, then Reduce over the stored
    // text. The speech backend never runs.
    let transcript = format!(
        "[00:00] {} [02:15] {} [04:30] {}",
        long_transcript(500),
        long_transcript(500),
        long_transcript(500)
    );
    let chunk_count = split_transcript_chunks(&transcript, 4500).len();
    assert!(chunk_count > 1, "test needs a multi-chunk transcript");
    let mut replies: Vec<Result<String, InferenceError>> =
        vec![Ok(CLASSIFY_MEETING_REPLY.to_owned())];
    replies.extend((0..chunk_count).map(|_| Ok(MAP_REPLY.to_owned())));
    replies.push(Ok(REDUCE_REPLY.to_owned()));
    let mut backend = FakeBackend::new(replies);
    // A whisper call would return this canary instead — its presence in
    // the output proves the backend ran.
    backend.transcript = Some("fresh whisper output".to_owned());
    let mut inp = input("[00:14] kickoff\n[02:15] budget\n[04:30] wrap");
    inp.is_meeting = true;
    inp.existing_transcript = Some(transcript.clone());
    let mut observer = RecordingObserver::new();
    let out = process_capture_with_hooks(&inp, &mut backend, fixed_now(), &mut observer);
    assert_eq!(out.ai_status, AI_STATUS_COMPLETED);
    assert!(
        !backend.events.contains(&"transcribe".to_owned()),
        "whisper ran despite the stored transcript"
    );
    // Classify first, then one Map per chunk, then Reduce.
    assert_eq!(
        backend.system_prompts.first().map(String::as_str),
        Some(crate::prompt::TAPE_CLASSIFY_PROMPT)
    );
    let map_calls = backend
        .system_prompts
        .iter()
        .filter(|prompt| prompt.starts_with(crate::prompt::MEETING_MAP_PROMPT))
        .count();
    assert_eq!(map_calls, chunk_count, "one Map call per chunk");
    // The stored transcript rides the output verbatim; the canary never
    // appears, and the body keeps the user's markers only.
    assert_eq!(out.transcript.as_deref(), Some(transcript.as_str()));
    assert_eq!(out.body, "[00:14] kickoff\n[02:15] budget\n[04:30] wrap");
}

#[test]
fn stored_transcript_skips_whisper_even_with_audio() {
    let _stage2_guard = lock_stage2_test();
    // audio_path + a stored transcript: the speech backend never runs,
    // so the OCR hint seeds nothing (ocr_seeded_whisper stays false).
    // Unique OCR marker re-arms the process-global snapshot read.
    let gate = r#"{"screen_type":"useful_content","discard_reason":null,"ocr_text":"WWQQ11","scene":"A bench note."}"#;
    let transcript = "[00:00] quick standup, nothing blocked".to_owned();
    let mut inp = meeting_input("");
    inp.existing_transcript = Some(transcript.clone());
    inp.image_path = Some("/tmp/shot.png".into());
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(vec![
            Ok(gate.to_owned()),
            Ok(CLASSIFY_MEETING_REPLY.to_owned()),
            Ok(
                r#"{"title":"Standup","overview":"Short sync.","key_points":[],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#
                    .to_owned(),
            ),
        ]);
        // A whisper call would return this canary instead.
        backend.transcript = Some("fresh whisper output".to_owned());
        let out = process_capture_with_hooks(
            &inp,
            &mut backend,
            fixed_now(),
            &mut RecordingObserver::new(),
        );
        assert!(
            !backend.events.contains(&"transcribe".to_owned()),
            "whisper ran despite the stored transcript"
        );
        assert_eq!(out.transcript.as_deref(), Some(transcript.as_str()));
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.ocr_chars == Some(6)
        {
            assert!(
                !telemetry.ocr_seeded_whisper,
                "the OCR hint must not seed a whisper run that never happens"
            );
            return;
        }
    }
    panic!("telemetry snapshot never reflected this run under parallel tests");
}

#[test]
fn reduce_attempt2_parse_failure_records_attempt2_length() {
    let _stage2_guard = lock_stage2_test();
    let first_reply = "not json!!".to_owned(); // len = 10
    let second_reply = r#"{"title":"Truncated attempt two..."#.to_owned(); // len = 35
    let second_len = second_reply.len();
    let mut inp = meeting_input("");
    inp.existing_transcript = Some("[00:00] quick standup about release dates".to_owned());
    // The asserted label (attempt count + reply length) is part of the
    // re-arm match itself: a concurrent unlocked meeting run can also
    // land attempts==2 (grammar retry succeeded, no reduce error), and
    // matching on that weaker tuple alone read the wrong snapshot.
    let expected_error = format!("parse: missing closing brace (len={second_len})");
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(vec![
            Ok(CLASSIFY_MEETING_REPLY.to_owned()),
            Ok(first_reply.clone()),
            Ok(second_reply.clone()),
        ]);
        let out = process_capture_with_hooks(
            &inp,
            &mut backend,
            fixed_now(),
            &mut RecordingObserver::new(),
        );
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.stage2_attempts == 2
            && telemetry.tape_kind.as_deref() == Some("meeting")
            && telemetry.reduce_error.as_deref() == Some(expected_error.as_str())
        {
            return;
        }
    }
    panic!("telemetry snapshot never reflected this Attempt-2 parse failure under parallel tests");
}

#[test]
fn reduce_attempt1_timeout_records_backend_timeout() {
    let _stage2_guard = lock_stage2_test();
    let mut inp = meeting_input("");
    inp.existing_transcript = Some("[00:00] quick standup about release dates".to_owned());
    for _ in 0..64 {
        reset_pipeline_telemetry();
        let mut backend = FakeBackend::new(vec![
            Ok(CLASSIFY_MEETING_REPLY.to_owned()),
            Err(InferenceError::Timeout("deadline hit".to_owned())),
        ]);
        let out = process_capture_with_hooks(
            &inp,
            &mut backend,
            fixed_now(),
            &mut RecordingObserver::new(),
        );
        assert_eq!(out.ai_status, AI_STATUS_FALLBACK);
        if let Some(telemetry) = last_pipeline_telemetry()
            && telemetry.stage2_attempts == 1
            && telemetry.reduce_error.as_deref() == Some("backend: timeout")
        {
            return;
        }
    }
    panic!("telemetry snapshot never reflected this Attempt-1 timeout under parallel tests");
}
