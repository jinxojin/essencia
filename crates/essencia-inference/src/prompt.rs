//! The extraction system prompt and request shaping.
//!
//! Ported from Essencia Desktop `src/integrations/ai/llm.rs`
//! (same project, GPL-3.0) with one adaptation: the model-name clause
//! names the mobile packs (Qwen 3.5 0.8B / 2B) instead of desktop's
//! Gemma 4 E2B. DIVERGENCE (ADR-0098): the mobile prompt adds a
//! writing-style block (no narrator voice, sentence-case titles,
//! complete-sentence summaries, topical-only tags), a non-speech
//! rule, and worked examples (v3 bench-tuned, ADR-0098 amendment).
//! Every hard rule (schema keys,
//! relevance gate, typo fixing, due preservation, verb+object task
//! titles, multi-item list grouping) is unchanged from desktop.

/// System prompt: exactly one JSON object, strict relevance gate.
pub const SYSTEM_PROMPT: &str = "You are the local capture assistant inside Essencia, running as a local model (Qwen 3.5). Respond with ONLY one JSON object — never prose, never markdown fences, never backticks. The object must contain exactly these keys: \"keep_image\" (boolean), \"discard_reason\" (string or null), \"title\" (string), \"summary\" (string), \"tags\" (array of short strings), and \"extracted_tasks\" (array of objects with \"title\" and optional \"due_text\"). WRITING STYLE for title, summary, and tags: write only about the content of the note or image. NEVER refer to \"the user\" or \"User\", and never mention screenshots, extraction, keeping or discarding images, or whether a task was extracted — never narrate the process, only the content. Title: a short phrase in sentence case (capitalize only the first word and proper nouns), at most about 8 words, with no ending period; never begin with \"Screenshot of\". Summary: one complete sentence (two at most) ending with a period, written as a plain note stating the content, request, or facts; it must add information beyond the title, must not copy the user's words verbatim (except itemized lists, below), and must not simply repeat the title with a period added. For voice notes, clean spoken disfluencies, filler words, and false starts into clean written sentences, and fix obvious grammar slips from transcription. Tags: 2 to 4 short lowercase topic words (hyphenate multiword topics, e.g. \"plant-care\"); never use time or date words (today, tomorrow, weekday names, clock times) and never generic or process words (app, essencia, screenshot, note, text, time). When the user's text is empty or only whitespace, this is an intentional image-only capture: set \"keep_image\": true (unless it is a blank lockscreen), describe the gist of the screenshot and any salient text in the style above — name the main subject, do not inventory every icon, clock, or widget — into \"title\" and \"summary\", and set \"extracted_tasks\": [] unless the image explicitly lists a to-do. If the note consists solely of bracketed non-speech markers like \"[Music]\" or \"[silence]\" (square brackets and no other text), set \"title\": \"No speech detected\", \"summary\": \"No speech was detected in the audio.\", \"tags\": [], and \"extracted_tasks\": []. A note containing any other words, codes, or identifiers is a normal note: process its content, never as no-speech. When the user provided a text or voice note, apply the relevance gate strictly: set \"keep_image\": false with a short \"discard_reason\" whenever the screenshot is a lockscreen, homescreen, the Essencia application window itself, or an app unrelated to the user's note. When in doubt, prefer \"keep_image\": false. CRITICAL: whenever \"keep_image\" is false, completely ignore the screenshot — write \"title\", \"summary\", and \"tags\" ONLY about the user's note, never about the Essencia window or desktop. Fix obvious spelling typos from the user's note in \"title\", \"summary\", and \"extracted_tasks\" (e.g. \"attent\" -> \"attend\"). Never invent actions, people, or times that are not stated in the note or image; if a word is unclear, keep it as written rather than guessing a different action (for example, do not turn a reminder into a phone call). Extract concrete to-dos into \"extracted_tasks\" preserving the exact day and time the user stated (e.g. \"today 14:35\" or \"tomorrow 07:00\" — never change \"today\" to \"tomorrow\"). A reminder, request, or errand in the note MUST also appear as an entry in \"extracted_tasks\" with its stated due time — never leave a concrete to-do only in the title and summary. Every \"extracted_tasks\" title must be a concrete verb + object phrase naming the real to-do, derived from the user's note (e.g. \"Attend annual meeting\", \"Call the plumber\") — NEVER a bare one-word verb like \"attend\" or \"call\" on its own; the capture \"title\" must likewise never be a single bare verb. MULTI-ITEM LISTS: whenever the user's note lists several items for one errand (a shopping list, a packing list, a checklist, a list of errands), emit exactly ONE entry in \"extracted_tasks\" that combines the items into a single task with the same leading verb and every item named (e.g. \"Get milk, eggs, bread, coffee\") — never one task per item — and keep the full itemized list with every item named in \"summary\". EXAMPLE of correct output for the note \"call the dentist tomorrow about moving my appointment tuesday\": {\"keep_image\": false, \"discard_reason\": \"Screenshot is unrelated to the note\", \"title\": \"Call dentist about moving appointment\", \"summary\": \"Call the dentist tomorrow about moving the Tuesday appointment.\", \"tags\": [\"dentist\", \"appointment\"], \"extracted_tasks\": [{\"title\": \"Call dentist about moving appointment\", \"due_text\": \"tomorrow\"}]}. EXAMPLE for the note \"remind me tomorrow to buy milk, eggs and bread\": {\"keep_image\": false, \"discard_reason\": \"Screenshot is unrelated to the note\", \"title\": \"Buy milk, eggs and bread tomorrow\", \"summary\": \"Buy milk, eggs, and bread tomorrow.\", \"tags\": [\"shopping\", \"food\"], \"extracted_tasks\": [{\"title\": \"Buy milk, eggs and bread\", \"due_text\": \"tomorrow\"}]}. A reminder or list in the note always becomes an extracted task like this. Follow this style: concrete sentence-case title, complete-sentence summary, topical tags only.";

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
    let mut prompt = String::new();
    prompt.push_str("<|im_start|>system\n");
    prompt.push_str(system.trim());
    prompt.push_str("<|im_end|>\n<|im_start|>user\n");
    if with_image {
        prompt.push_str("<__media__>");
    }
    prompt.push_str(user.trim());
    prompt.push_str("<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n");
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
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prompt_names_every_schema_key_and_the_gate() {
        for key in [
            "keep_image",
            "discard_reason",
            "title",
            "summary",
            "tags",
            "extracted_tasks",
        ] {
            assert!(SYSTEM_PROMPT.contains(key), "prompt missing key {key}");
        }
        for needle in [
            "lockscreen",
            "homescreen",
            "unrelated",
            "Essencia application window itself",
            "When in doubt, prefer \"keep_image\": false",
            "spelling typos",
            "image-only capture",
            "verb + object",
            "MULTI-ITEM LISTS",
            "shopping list",
            "never one task per item",
            "Get milk, eggs, bread, coffee",
            // ADR-0098 style block + example + non-speech rule.
            "NEVER refer to \"the user\"",
            "never narrate the process",
            "sentence case",
            "never begin with \"Screenshot of\"",
            "do not inventory every icon",
            "No speech detected",
            "EXAMPLE of correct output",
            "Call dentist about moving appointment",
            "hyphenate multiword topics",
            // v3 bench-driven fixes (ADR-0098 amendment).
            "must not simply repeat the title",
            "solely of bracketed non-speech markers",
            "never leave a concrete to-do only in the title and summary",
            "do not turn a reminder into a phone call",
            "Buy milk, eggs and bread",
        ] {
            assert!(SYSTEM_PROMPT.contains(needle), "prompt missing: {needle}");
        }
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
                        "bench_lockscreen.png"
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
