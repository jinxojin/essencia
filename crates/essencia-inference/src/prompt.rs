//! The extraction system prompts, JSON schemas, and request shaping.
//!
//! Ported from Essencia Desktop `src/integrations/ai/llm.rs`
//! (same project, GPL-3.0). Prompt v9 (2026-12-19, desktop↔mobile parity):
//! concise rule-based extraction prompt with five worked examples and no
//! model persona / image-gate / non-speech prose (those moved out of the
//! text prompt: screen classification is a separate Stage 1 Vision Gate
//! prompt, and bracket-only audio is a deterministic pre-LLM gate).
//! Every hard rule and schema key is identical to desktop.

/// Extraction system prompt: Prompt v9, exact desktop↔mobile parity.
pub const SYSTEM_PROMPT: &str = r#"Extract structured JSON from a personal note. Output ONLY one JSON object with keys: "title", "summary", "tags", "extracted_tasks" (array of {"title", "due_text"}).

RULES:
- Language: Write all fields in the SAME language as the input. Never translate.
- Voice: Write directly as a short personal note or imperative. Never write in third person, never add assistant framing ("Here is..."), and never mention extraction or notes.
- Accuracy: Keep key nouns, codes, IDs, numbers, addresses, and URLs verbatim in "summary". Fix obvious spelling/ASR typos (including misspelled leading verbs) and drop spoken filler words ("um", "uh"). Never invent facts, times, or actions, and NEVER copy words, names, or times from the EXAMPLES into your output. Keep questions as questions ending with "?" without answering them. When "Image text:" is present, use its exact spelling for names, titles, and codes over phonetic ASR typos.
- When "Image text:" or "Image scene:" is present alongside a brief remark, extract the concrete subject, names, and key facts from the image into title, summary, and tags instead of only repeating the spoken remark. If the spoken note is clearly unrelated to "Image text:"/"Image scene:", focus title, summary, tags, and tasks on the spoken note.
- Title: Short sentence-case phrase (2-6 words, no dates/times, no ending period). For actions or reminders, start with the action verb. When the spoken note is a generic capture pointer ("save this", "keep this", "check this out"), title the note from the concrete subject in "Image text:" / "Image scene:".
- Summary: 1-2 concise complete sentences ending with punctuation. Condense long "Image text:" or articles into 1-2 brief sentences (never paste multi-sentence OCR verbatim, never echo "Image text:" or "Image scene:" labels, and never write subjectless fragments), while keeping exact short lists, booking/confirmation/reference codes, times, and URLs.
- Tags: 2-4 lowercase topical words (hyphenate multiword topics). No dates, weekdays, clock times, or generic words.
- Tasks: Extract EVERY concrete personal action, imperative, reminder, scheduled meeting/appointment, spoken plan ("I need to...", "we should..."), or request (including from emails/messages) into "extracted_tasks" as a verb + object phrase, even if undated or already stated in "title"/"summary".
  - Emit separate entries for distinct actions (e.g. an errand followed by a call or email).
  - For ONE multi-item list (shopping/packing list), combine ALL named items into ONE task naming each item (never replace items with a category word like "groceries" or "supplies").
  - Treat capture-intent phrases ("save this", "keep this", "check this out") as instructions to store the note—never create a task from them, and never create booking tasks from already-confirmed receipts or tickets.
  - Leave "extracted_tasks": [] ONLY for pure reference info (passwords, standalone codes, URLs with no action), news, articles, social posts, web pages, announcements, product/model listings, abstract ideas with no concrete action ("someday"), or factual questions. Never turn article statements, headlines, or page items into tasks.
  - "due_text": include ONLY an explicit date, day, or clock time stated in the input (keep exact day/time); omit if none is stated.

EXAMPLES:
Input: buy tape, nails, and glue, then emial Sam friday 10:00
Output: {"title":"Buy tape, nails, and glue","summary":"Buy tape, nails, and glue, then email Sam on Friday at 10:00.","tags":["hardware","email"],"extracted_tasks":[{"title":"Buy tape, nails, and glue"},{"title":"Email Sam","due_text":"Friday 10:00"}]}

Input: what hours is the library open, ref code ab91-4402
Output: {"title":"Library hours and ref code","summary":"What hours is the library open? Ref code is ab91-4402.","tags":["library","reference"],"extracted_tasks":[]}

Input: Save this release
Image text: Kestrel 2.0 launched today with a faster incremental compiler. It cuts full rebuilds by 40% and runs offline on laptops. The CLI package is available under MIT license.
Output: {"title":"Kestrel 2.0 release","summary":"Kestrel 2.0 launched with a faster incremental compiler that cuts full rebuilds by 40%, runs offline, and uses an MIT license.","tags":["kestrel","release","compiler"],"extracted_tasks":[]}

Input: From: Maya — confirming review Monday 15:00 in Hall C, bring laptop
Output: {"title":"Attend review and bring laptop","summary":"Maya confirmed the review on Monday at 15:00 in Hall C; bring the laptop.","tags":["review","schedule"],"extracted_tasks":[{"title":"Attend review and bring laptop","due_text":"Monday 15:00"}]}

Input: rappelle-moi d'envoyer le contrat mardi à 10h
Output: {"title":"Envoyer le contrat","summary":"Envoyer le contrat mardi à 10h.","tags":["contrat","travail"],"extracted_tasks":[{"title":"Envoyer le contrat","due_text":"mardi à 10h"}]}"#;

/// Stage 1 Vision Gate system prompt (thinking OFF), exact desktop↔mobile
/// parity. Produces a strict screen classification plus OCR/scene context;
/// the deterministic Rust gate turns it into the pipeline keep/discard
/// decision before Stage 2 extracts the note with [`SYSTEM_PROMPT`].
pub const VISION_GATE_PROMPT: &str = r#"Inspect the image and output ONLY one JSON object with keys: "screen_type", "discard_reason", "scene", "ocr_text".

RULES:
- "screen_type" must be one of: "lockscreen", "homescreen", "useful_content".
  - "lockscreen": phone/watch lock screen showing clock, date, weather widget, or lock icons (even with notification previews).
  - "homescreen": app launcher grid, empty desktop, or wallpaper.
  - "useful_content": receipt, event card, checklist, note, document, sign, photo, or app screen with real information.
- "discard_reason": null if "screen_type" is "useful_content"; otherwise a short phrase (e.g. "Phone lockscreen").
- "scene": one short plain sentence describing the main subject. Never start with "Screenshot of".
- "ocr_text": capture key visible text (headings, names, checklist items, codes, URLs, main points) rather than transcribing every comment or footer line verbatim. Prioritize the main headline and body text over navbars, sidebars, and related links. Skip UI buttons, menus, upvote counts, sort/filter controls, and status bars. Empty string if none.
- When in doubt, choose "useful_content". Only discard unambiguous lock screens or blank home screens."#;

/// User message sent alongside the Stage 1 Vision Gate image.
pub const VISION_GATE_USER_PROMPT: &str = "Inspect the image.";

/// JSON Schema for Prompt v8b extraction (enforced by llama.cpp grammar where
/// available and sent as `response_format` by the bench harness).
pub const EXTRACTION_JSON_SCHEMA: &str = r#"{"type":"object","additionalProperties":false,"required":["title","summary","tags","extracted_tasks"],"properties":{"title":{"type":"string"},"summary":{"type":"string"},"tags":{"type":"array","items":{"type":"string"},"maxItems":4},"extracted_tasks":{"type":"array","items":{"type":"object","additionalProperties":false,"required":["title"],"properties":{"title":{"type":"string"},"due_text":{"type":["string","null"]}}}}}}"#;

/// JSON Schema for the Stage 1 Vision Gate output.
pub const VISION_GATE_JSON_SCHEMA: &str = r#"{"type":"object","additionalProperties":false,"required":["screen_type","discard_reason","scene","ocr_text"],"properties":{"screen_type":{"type":"string","enum":["lockscreen","homescreen","useful_content"]},"discard_reason":{"type":["string","null"]},"scene":{"type":"string"},"ocr_text":{"type":"string"}}}"#;

/// Meeting Mode Map stage (ADR-0111 Phase 1): condense ONE transcript
/// chunk. Runs once per chunk, so it must stay cheap and never invent
/// facts outside its slice.
pub const MEETING_MAP_PROMPT: &str = r#"Summarize one chunk of a long meeting transcript. Output ONLY one JSON object with keys: "summary", "decisions", "open_items", "tasks" (array of {"title", "due_text"}).

RULES:
- Language: Write every field in the SAME language as the chunk. Never translate.
- Accuracy: Keep names, numbers, codes, dates, and URLs exactly as spoken. Never invent facts, times, or actions.
- "summary": 1-2 sentences covering what this chunk decided or discussed. No preamble, no speaker labels.
- "decisions": concrete choices actually made ("Ship Phase 1 on Friday"), empty array when none.
- "open_items": unresolved questions, blockers, or follow-ups, empty array when none.
- "tasks": only explicit personal actions with an owner or a clear imperative. "due_text" only when a date/time is stated in this chunk.
- Ignore filler, small talk, and transcription noise."#;

/// JSON Schema for the Meeting Mode Map stage output.
pub const MEETING_MAP_JSON_SCHEMA: &str = r#"{"type":"object","additionalProperties":false,"required":["summary","decisions","open_items","tasks"],"properties":{"summary":{"type":"string"},"decisions":{"type":"array","items":{"type":"string"},"maxItems":6},"open_items":{"type":"array","items":{"type":"string"},"maxItems":6},"tasks":{"type":"array","items":{"type":"object","additionalProperties":false,"required":["title"],"properties":{"title":{"type":"string"},"due_text":{"type":["string","null"]}}},"maxItems":8}}"#;

/// Meeting Mode Reduce stage (ADR-0111 Phase 1): merge the per-chunk Map
/// notes into one meeting record. The Rust assembly owns the marker and
/// tag invariants; the model only writes prose.
pub const MEETING_REDUCE_PROMPT: &str = r#"Merge the per-chunk notes of one long meeting into a single record. Output ONLY one JSON object with keys: "title", "overview", "key_decisions", "highlights", "open_items", "tags", "tasks" (array of {"title", "due_text"}).

RULES:
- Language: Write every field in the SAME language as the notes. Never translate.
- Accuracy: Keep names, numbers, codes, dates, and URLs exactly as written. Never invent facts, times, or actions, and never merge two different decisions into one.
- "title": short sentence-case phrase (2-6 words, no ending period) naming the meeting's main subject.
- "overview": 2-3 sentences summarizing the whole meeting.
- "key_decisions": deduplicated concrete choices, most important first.
- "highlights": notable quotes, numbers, or outcomes worth keeping.
- "open_items": unresolved questions, blockers, and follow-ups.
- "tags": 2-4 lowercase topical words. No dates, weekday names, or clock times.
- "tasks": deduplicated explicit personal actions; keep a stated owner as a "Owner: action" prefix. "due_text" only when a date/time is stated."#;

/// JSON Schema for the Meeting Mode Reduce stage output.
pub const MEETING_REDUCE_JSON_SCHEMA: &str = r#"{"type":"object","additionalProperties":false,"required":["title","overview","key_decisions","highlights","open_items","tags","tasks"],"properties":{"title":{"type":"string"},"overview":{"type":"string"},"key_decisions":{"type":"array","items":{"type":"string"},"maxItems":8},"highlights":{"type":"array","items":{"type":"string"},"maxItems":8},"open_items":{"type":"array","items":{"type":"string"},"maxItems":8},"tags":{"type":"array","items":{"type":"string"},"maxItems":4},"tasks":{"type":"array","items":{"type":"object","additionalProperties":false,"required":["title"],"properties":{"title":{"type":"string"},"due_text":{"type":["string","null"]}}},"maxItems":12}}"#;

/// Select the JSON schema matching a known system prompt (used by the native
/// backend for llama.cpp grammar sampling). Custom prompts get no grammar.
pub fn json_schema_for_system_prompt(system_prompt: &str) -> Option<&'static str> {
    let trimmed = system_prompt.trim_start();
    if trimmed.starts_with(VISION_GATE_PROMPT) {
        Some(VISION_GATE_JSON_SCHEMA)
    } else if trimmed.starts_with(MEETING_MAP_PROMPT) {
        Some(MEETING_MAP_JSON_SCHEMA)
    } else if trimmed.starts_with(MEETING_REDUCE_PROMPT) {
        Some(MEETING_REDUCE_JSON_SCHEMA)
    } else if trimmed.starts_with(SYSTEM_PROMPT) {
        Some(EXTRACTION_JSON_SCHEMA)
    } else {
        None
    }
}

/// Sampling temperature for extraction (desktop parity: 0.1).
pub const EXTRACTION_TEMPERATURE: f32 = 0.1;

/// Cap on user-supplied extra instructions (ADR-0084). The built-in
/// prompt owns the strict JSON contract; extras are appended after
/// it and can never replace it.
pub const MAX_EXTRA_INSTRUCTIONS_CHARS: usize = 500;

/// The extraction system prompt with optional user extra instructions
/// appended (ADR-0084). Blank extras return the built-in prompt
/// unchanged. Instructions are sanitized (control characters other
/// than newline/tab dropped) and capped, so a stored value can
/// never grow the prompt unboundedly.
pub fn system_prompt_with_extra_instructions(extra: &str) -> String {
    let cleaned: String = extra
        .chars()
        .filter(|c| *c == '\n' || *c == '\t' || !c.is_control())
        .collect();
    let cleaned = cleaned.trim();
    if cleaned.is_empty() {
        return SYSTEM_PROMPT.to_owned();
    }
    let capped: String = cleaned.chars().take(MAX_EXTRA_INSTRUCTIONS_CHARS).collect();
    format!(
        "{SYSTEM_PROMPT}\n\nAdditional user instructions (follow only where they do not conflict with the required JSON format and rules above):\n{capped}"
    )
}

/// One degraded-retry attempt (desktop ladder): `extended` asks the
/// runtime for thinking-disabled + strict-JSON mode; `vision` attaches
/// the image. Native runtimes map `extended` to llama.cpp chat-template
/// kwargs / JSON grammar where supported and ignore it elsewhere.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ExtractionAttempt {
    pub extended: bool,
    pub vision: bool,
}

/// The retry ladder for one extraction: extended → plain → (vision
/// only) text-only. Mirrors desktop `extract_capture` exactly.
pub fn attempt_ladder(had_image: bool) -> Vec<ExtractionAttempt> {
    let mut attempts = vec![
        ExtractionAttempt {
            extended: true,
            vision: had_image,
        },
        ExtractionAttempt {
            extended: false,
            vision: had_image,
        },
    ];
    if had_image {
        attempts.push(ExtractionAttempt {
            extended: false,
            vision: false,
        });
    }
    attempts
}

/// Hand-rendered Qwen3.5 ChatML prompt with thinking disabled via an
/// empty think prefill (format convention from the model's own chat
/// template; adopted from the X0D4N reference study, reimplemented
/// here). Native backends for Qwen3.5 GGUFs use this verbatim unless
/// the runtime's own template rendering disagrees (spike decides).
pub fn build_chat_prompt(system: &str, user: &str, with_image: bool) -> String {
    build_chat_prompt_with_reasoning(system, user, with_image, false)
}

/// Hand-rendered Qwen3.5 ChatML prompt with optional reasoning: when
/// `enable_reasoning` is `false` (default on mobile / always for Lite 0.8B),
/// appends the empty `<think>\n\n</think>\n\n` prefill; when `true`, leaves
/// the assistant turn open so Qwen 3.5 emits a `<think>...</think>` block
/// before JSON (stripped by `parse_llm_json`).
pub fn build_chat_prompt_with_reasoning(
    system: &str,
    user: &str,
    with_image: bool,
    enable_reasoning: bool,
) -> String {
    let mut prompt = String::new();
    prompt.push_str("<|im_start|>system\n");
    prompt.push_str(system.trim());
    prompt.push_str("<|im_end|>\n<|im_start|>user\n");
    if with_image {
        prompt.push_str("<__media__>");
    }
    prompt.push_str(user.trim());
    if enable_reasoning {
        prompt.push_str("<|im_end|>\n<|im_start|>assistant\n");
    } else {
        prompt.push_str("<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n");
    }
    prompt
}

/// A single backend extraction request (already mode-resolved).
#[derive(Debug, Clone, PartialEq)]
pub struct ExtractionRequest {
    pub system_prompt: String,
    pub user_text: String,
    /// Local path of the screenshot to attach, when `vision` is on.
    pub image_path: Option<String>,
    pub extended: bool,
    pub temperature: f32,
    pub enable_reasoning: bool,
    /// When `true`, attach the JSON schema grammar sampler (used only on
    /// self-correction retry so happy-path CPU decode avoids scanning the
    /// full 248k-token vocabulary on every token).
    pub enforce_grammar: bool,
    /// Optional per-stage generation cap applied as `min(max_tokens, cap)`.
    pub max_tokens_cap: Option<u32>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prompt_v8b_has_exact_schema_keys_and_rules() {
        for key in ["title", "summary", "tags", "extracted_tasks", "due_text"] {
            assert!(SYSTEM_PROMPT.contains(key), "prompt missing key {key}");
        }
        for removed in ["keep_image", "discard_reason", "IMAGE GATE"] {
            assert!(
                !SYSTEM_PROMPT.contains(removed),
                "v8b prompt must not contain {removed}"
            );
        }
        for needle in [
            "Extract structured JSON from a personal note.",
            "Output ONLY one JSON object with keys:",
            "Language: Write all fields in the SAME language as the input. Never translate.",
            "Never write in third person",
            "Keep key nouns, codes, IDs, numbers, addresses, and URLs verbatim",
            "Fix obvious spelling/ASR typos (including misspelled leading verbs)",
            "Keep questions as questions ending with \"?\" without answering them.",
            "Title: Short sentence-case phrase (2-6 words, no dates/times, no ending period). For actions or reminders, start with the action verb. When the spoken note is a generic capture pointer (\"save this\", \"keep this\", \"check this out\"), title the note from the concrete subject in \"Image text:\" / \"Image scene:\".",
            "Summary: 1-2 concise complete sentences ending with punctuation. Condense long \"Image text:\" or articles into 1-2 brief sentences (never paste multi-sentence OCR verbatim, never echo \"Image text:\" or \"Image scene:\" labels, and never write subjectless fragments), while keeping exact short lists, booking/confirmation/reference codes, times, and URLs.",
            "Tags: 2-4 lowercase topical words (hyphenate multiword topics).",
            "No dates, weekdays, clock times, or generic words.",
            "Never invent facts, times, or actions, and NEVER copy words, names, or times from the EXAMPLES into your output.",
            "spoken plan (\"I need to...\", \"we should...\")",
            "When \"Image text:\" or \"Image scene:\" is present alongside a brief remark, extract the concrete subject, names, and key facts from the image into title, summary, and tags instead of only repeating the spoken remark. If the spoken note is clearly unrelated to \"Image text:\"/\"Image scene:\", focus title, summary, tags, and tasks on the spoken note.",
            "Emit separate entries for distinct actions (e.g. an errand followed by a call or email).",
            "never replace items with a category word like \"groceries\" or \"supplies\"",
            "Treat capture-intent phrases (\"save this\", \"keep this\", \"check this out\") as instructions to store the note—never create a task from them, and never create booking tasks from already-confirmed receipts or tickets.",
            "Leave \"extracted_tasks\": [] ONLY for pure reference info",
            "news, articles, social posts, web pages, announcements, product/model listings",
            "Never turn article statements, headlines, or page items into tasks.",
            "keep exact day/time",
            "EXAMPLES:",
            "buy tape, nails, and glue, then emial Sam friday 10:00",
            "what hours is the library open, ref code ab91-4402",
            "From: Maya — confirming review Monday 15:00 in Hall C, bring laptop",
            "rappelle-moi d'envoyer le contrat mardi à 10h",
            "Input: Save this release",
            "Image text: Kestrel 2.0 launched today with a faster incremental compiler. It cuts full rebuilds by 40% and runs offline on laptops. The CLI package is available under MIT license.",
            "{\"title\":\"Kestrel 2.0 release\",\"summary\":\"Kestrel 2.0 launched with a faster incremental compiler that cuts full rebuilds by 40%, runs offline, and uses an MIT license.\",\"tags\":[\"kestrel\",\"release\",\"compiler\"],\"extracted_tasks\":[]}",
        ] {
            assert!(SYSTEM_PROMPT.contains(needle), "prompt missing: {needle}");
        }
        // v9 reordering: the image-text example sits third, before the
        // scheduled-meeting and French examples.
        assert!(
            SYSTEM_PROMPT.find("Input: Save this release")
                < SYSTEM_PROMPT.find("Input: From: Maya"),
            "Kestrel image example must precede the Maya example"
        );
        for removed in [
            "Short sentence-case topic phrase",
            "buy tape, nails, and glue tomorrow, gate pin is 73-19",
            "ONLY for real personal actions, reminders, or errands",
        ] {
            assert!(
                !SYSTEM_PROMPT.contains(removed),
                "old v8 prompt text still present: {removed}"
            );
        }
    }

    #[test]
    fn prompt_v8b_has_no_persona_or_legacy_v7_text() {
        assert!(!SYSTEM_PROMPT.contains("You are"));
        assert!(!SYSTEM_PROMPT.contains("local capture assistant"));
        assert!(!SYSTEM_PROMPT.contains("user"));
        assert!(!SYSTEM_PROMPT.contains("User"));
        assert!(!SYSTEM_PROMPT.contains("IMAGE GATE"));
        assert!(!SYSTEM_PROMPT.contains("[Music]"));
        assert!(!SYSTEM_PROMPT.contains("[silence]"));
        assert!(!SYSTEM_PROMPT.contains("14:35"));
        assert!(!SYSTEM_PROMPT.contains("07:00"));
        assert!(!SYSTEM_PROMPT.contains("Spanish"));
    }

    #[test]
    fn vision_gate_prompt_is_exact_and_strict() {
        for needle in [
            "Inspect the image and output ONLY one JSON object with keys: \"screen_type\", \"discard_reason\", \"scene\", \"ocr_text\".",
            "\"screen_type\" must be one of: \"lockscreen\", \"homescreen\", \"useful_content\".",
            "\"discard_reason\": null if \"screen_type\" is \"useful_content\"; otherwise a short phrase (e.g. \"Phone lockscreen\").",
            "\"scene\": one short plain sentence describing the main subject. Never start with \"Screenshot of\".",
            "\"ocr_text\": capture key visible text (headings, names, checklist items, codes, URLs, main points) rather than transcribing every comment or footer line verbatim. Prioritize the main headline and body text over navbars, sidebars, and related links. Skip UI buttons, menus, upvote counts, sort/filter controls, and status bars. Empty string if none.",
            "- When in doubt, choose \"useful_content\". Only discard unambiguous lock screens or blank home screens.",
        ] {
            assert!(
                VISION_GATE_PROMPT.contains(needle),
                "vision gate prompt missing: {needle}"
            );
        }
        assert!(!VISION_GATE_PROMPT.contains("[Music]"));
        // 3-class gate: the old app-UI class is gone from the vocabulary.
        assert!(!VISION_GATE_PROMPT.contains("essencia_ui"));
    }

    #[test]
    fn json_schemas_are_valid_and_select_by_prompt() {
        let extraction: serde_json::Value =
            serde_json::from_str(EXTRACTION_JSON_SCHEMA).expect("extraction schema JSON");
        assert_eq!(extraction["type"], "object");
        for key in ["title", "summary", "tags", "extracted_tasks"] {
            assert!(
                extraction["required"]
                    .as_array()
                    .expect("required")
                    .iter()
                    .any(|v| v == key),
                "schema missing required {key}"
            );
        }
        assert_eq!(extraction["additionalProperties"], false);
        assert_eq!(extraction["properties"]["tags"]["maxItems"], 4);
        assert!(
            extraction["properties"]["tags"].get("minItems").is_none(),
            "tags must allow fewer than two items"
        );
        let task_schema = &extraction["properties"]["extracted_tasks"]["items"];
        assert_eq!(task_schema["additionalProperties"], false);
        assert_eq!(
            task_schema["properties"]["due_text"]["type"],
            serde_json::json!(["string", "null"])
        );

        let vision: serde_json::Value =
            serde_json::from_str(VISION_GATE_JSON_SCHEMA).expect("vision schema JSON");
        let enums = vision["properties"]["screen_type"]["enum"]
            .as_array()
            .expect("enum");
        assert_eq!(
            enums,
            &vec![
                serde_json::json!("lockscreen"),
                serde_json::json!("homescreen"),
                serde_json::json!("useful_content"),
            ]
        );
        assert_eq!(
            vision["required"],
            serde_json::json!(["screen_type", "discard_reason", "scene", "ocr_text"])
        );

        assert_eq!(
            json_schema_for_system_prompt(SYSTEM_PROMPT),
            Some(EXTRACTION_JSON_SCHEMA)
        );
        let with_extra = system_prompt_with_extra_instructions("Prefer short titles.");
        assert_eq!(
            json_schema_for_system_prompt(&with_extra),
            Some(EXTRACTION_JSON_SCHEMA)
        );
        assert_eq!(
            json_schema_for_system_prompt(VISION_GATE_PROMPT),
            Some(VISION_GATE_JSON_SCHEMA)
        );
        assert_eq!(json_schema_for_system_prompt("custom"), None);
    }

    #[test]
    fn extra_instructions_append_after_builtin_prompt() {
        // Blank/whitespace-only extras change nothing.
        assert_eq!(system_prompt_with_extra_instructions(""), SYSTEM_PROMPT);
        assert_eq!(
            system_prompt_with_extra_instructions("  \n "),
            SYSTEM_PROMPT
        );
        let with_extra = system_prompt_with_extra_instructions("Prefer short titles.");
        assert!(with_extra.starts_with(SYSTEM_PROMPT));
        assert!(with_extra.contains("Prefer short titles."));
        assert!(with_extra.contains("do not conflict"));
        // Capped and control-sanitized.
        let long = format!("{}\u{0007}", "x".repeat(600));
        let capped = system_prompt_with_extra_instructions(&long);
        assert!(!capped.contains('\u{0007}'));
        assert!(capped.chars().count() <= SYSTEM_PROMPT.chars().count() + 700);
    }

    #[test]
    fn chat_prompt_renders_qwen_template_with_thinking_prefill() {
        let text = build_chat_prompt("SYS", "hello", false);
        assert_eq!(
            text,
            "<|im_start|>system\nSYS<|im_end|>\n<|im_start|>user\nhello<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
        );
        let vision = build_chat_prompt("SYS", "look", true);
        assert!(vision.contains("<|im_start|>user\n<__media__>look"));
    }

    #[test]
    fn chat_prompt_can_leave_reasoning_open() {
        let off = build_chat_prompt_with_reasoning("SYS", "hello", false, false);
        assert!(off.ends_with("<|im_start|>assistant\n<think>\n\n</think>\n\n"));
        let on = build_chat_prompt_with_reasoning("SYS", "hello", false, true);
        assert!(on.ends_with("<|im_start|>assistant\n"));
        assert!(!on.contains("</think>"));
    }

    #[test]
    fn ladder_matches_desktop_degraded_retry() {
        assert_eq!(
            attempt_ladder(false),
            [
                ExtractionAttempt {
                    extended: true,
                    vision: false
                },
                ExtractionAttempt {
                    extended: false,
                    vision: false
                },
            ]
        );
        assert_eq!(
            attempt_ladder(true),
            [
                ExtractionAttempt {
                    extended: true,
                    vision: true
                },
                ExtractionAttempt {
                    extended: false,
                    vision: true
                },
                ExtractionAttempt {
                    extended: false,
                    vision: false
                },
            ]
        );
    }
    #[test]
    fn bench_dataset_is_wellformed_and_covers_categories() {
        // scripts/prompt_bench_cases.json is the committed bench corpus
        // (scripts/prompt-bench.py runs it against a local server). Keep
        // it parseable and category-complete; model quality itself is
        // benched on-device/desktop, not in CI.
        let raw = include_str!("../../../scripts/prompt_bench_cases.json");
        let cases: Vec<serde_json::Value> =
            serde_json::from_str(raw).expect("bench dataset must be valid JSON");
        assert!(
            cases.len() >= 30,
            "dataset shrank below 30 cases: {}",
            cases.len()
        );
        let mut ids = std::collections::HashSet::new();
        let mut kinds = std::collections::HashSet::new();
        let mut vision_cases = 0;
        for case in &cases {
            let id = case["id"].as_str().expect("case id");
            assert!(ids.insert(id.to_string()), "duplicate case id {id}");
            let kind = case["kind"].as_str().expect("case kind");
            kinds.insert(kind.to_string());
            assert!(case["utterance"].is_string(), "case {id} utterance");
            if let Some(image) = case["image"].as_str() {
                vision_cases += 1;
                assert!(
                    [
                        "bench_cafe.png",
                        "bench_todo_list.png",
                        "bench_lockscreen.png",
                        "bench_reddit_dense.png",
                        "bench_news_headline.png",
                        "bench_model_listing.png",
                        "bench_dark_checklist_essencia.png",
                        "bench_receipt_code.png",
                        "bench_homescreen_widgets.png",
                        "bench_lockscreen_notifs.png",
                        "bench_chat_thread.png",
                        "bench_desktop_reddit_dense.png",
                        "bench_desktop_news_headline.png",
                        "bench_desktop_model_listing.png",
                        "bench_desktop_dark_checklist_essencia.png",
                    ]
                    .contains(&image),
                    "case {id} references unknown fixture {image}"
                );
            }
        }
        for required in ["note", "voice", "image", "note_image"] {
            assert!(kinds.contains(required), "missing kind {required}");
        }
        assert!(vision_cases >= 5, "vision coverage shrank: {vision_cases}");
    }
}
