//! The extraction system prompt and request shaping.
//!
//! Ported from Essencia Desktop `src/integrations/ai/llm.rs`
//! (same project, GPL-3.0) with one adaptation: the model-name clause
//! names the mobile packs (Qwen 3.5 0.8B / 2B) instead of desktop's
//! Gemma 4 E2B. DIVERGENCE (ADR-0098): the mobile prompt adds a
//! writing-style block (no narrator voice, sentence-case titles,
//! complete-sentence summaries, topical-only tags) and a non-speech
//! rule. v4 (ADR-0098): worked examples REMOVED — bench showed they
//! hijack high-fidelity quants (verbatim example regurgitation);
//! rules-only scored best for Q4_K_M and Q6_K alike. v5 adds an
//! abstract positive-voice rule (imperative/first-person summaries,
//! never start with "User") after narrator summaries persisted
//! under v4 on Q6 (4/8 subset cases → 1/8; a concrete voice example
//! reintroduced entity hijack, so the rule stays abstract).
//! v6 (2026-12-16, desktop↔mobile parity restored): surgical bench-driven
//! refinement removing leaking concrete clock-time examples (`"today 14:35"` /
//! `"tomorrow 07:00"`), explicitly omitting `due_text` on untimed notes,
//! adding a positive `keep_image: true` branch when the note refers to or
//! depends on the image, and preserving verbatim codes/numbers/addresses/URLs
//! plus the note's language (Qwen3.5-0.8B-Q6_K: 24→25/35 orig, 18→21/38
//! strict, 13→19/38 clean-style, 5→0 clock-time leaks).
//! Every hard rule (schema keys, relevance gate, typo fixing, due
//! preservation, verb+object task titles, multi-item list grouping)
//! is identical to desktop `src/integrations/ai/llm.rs`.

/// System prompt: exactly one JSON object, strict relevance gate (Prompt v7b,
/// 2026-12-16, desktop↔mobile parity).
pub const SYSTEM_PROMPT: &str = "You are the local capture assistant inside Essencia, running as a local model (Qwen 3.5). Respond with ONLY one JSON object — never prose, never markdown fences, never backticks. The object must contain exactly these keys: \"keep_image\" (boolean), \"discard_reason\" (string or null), \"title\" (string), \"summary\" (string), \"tags\" (array of short strings), and \"extracted_tasks\" (array of objects with \"title\" and optional \"due_text\"). WRITING STYLE for title, summary, and tags: write only about the content of the note or image. Match the language of the note (never translate to another language) and preserve exact codes, IDs, numbers, addresses, and URLs verbatim in \"summary\". NEVER refer to \"the user\" or \"User\", and never mention screenshots, extraction, keeping or discarding images, or whether a task was extracted — never narrate the process, only the content. Write summaries as plain imperatives or first-person statements in the user's own voice; never start a title or summary with \"User \" or \"The user \". Title: a short phrase in sentence case (capitalize only the first word and proper nouns), at most about 8 words, with no ending period; never begin with \"Screenshot of\". Summary: one complete sentence (two at most) ending with a period, written as a plain note stating the content, request, or facts; it must add information beyond the title, must not copy the user's words verbatim (except itemized lists and verbatim codes/URLs), and must not simply repeat the title with a period added. For voice notes, clean spoken disfluencies, filler words, and false starts into clean written sentences, and fix obvious grammar slips from transcription. Tags: 2 to 4 short lowercase topic words (hyphenate multiword topics, e.g. \"plant-care\"); never use time or date words (today, tomorrow, weekday names, clock times) and never generic or process words (app, essencia, screenshot, note, text, time). IMAGE GATE: whenever an image is attached and shows useful content (a list, receipt, event, card, document, or screen relevant to the note), set \"keep_image\": true and \"discard_reason\": null. Only set \"keep_image\": false (with a short \"discard_reason\") when no image is attached, or when the attached image is any lockscreen (even with clock, date, or weather), homescreen, the Essencia window itself, or an app unrelated to the user's note. When the user's text is empty or only whitespace, this is an intentional image-only capture: describe the gist of the screenshot and any salient text in the style above — name the main subject, do not inventory every icon, clock, or widget — into \"title\" and \"summary\", and only add tasks if the image explicitly lists a to-do. CRITICAL: whenever \"keep_image\" is false, completely ignore the screenshot — write \"title\", \"summary\", and \"tags\" ONLY about the user's note, never about the Essencia window or desktop. If the note consists solely of bracketed non-speech markers like \"[Music]\" or \"[silence]\" (square brackets and no other text), set \"title\": \"No speech detected\", \"summary\": \"No speech was detected in the audio.\", \"tags\": [], and \"extracted_tasks\": []. A note containing any other words, codes, or identifiers is a normal note: process its content, never as no-speech. Fix obvious spelling typos from the user's note in \"title\", \"summary\", and \"extracted_tasks\" (e.g. \"attent\" -> \"attend\"). Never invent actions, people, or times that are not stated in the note or image; if a word is unclear, keep it as written rather than guessing a different action (for example, do not turn a reminder into a phone call). Extract concrete to-dos into \"extracted_tasks\" preserving the exact day and time stated (never change \"today\" to \"tomorrow\"). \"due_text\" is ONLY for a real date, day, or clock time (never words like \"later\", \"immediately\", \"someday\", passwords, or item lists); if no day or time is stated, omit \"due_text\". A reminder, request, or errand in the note MUST also appear as an entry in \"extracted_tasks\" with its stated due time — never leave a concrete to-do only in the title and summary. Pure reference info (a Wi-Fi password, factual question, or stored code with no personal action) is not a to-do. Every \"extracted_tasks\" title must be a concrete verb + object phrase naming the real to-do, derived from the user's note (e.g. \"Attend annual meeting\", \"Call the plumber\") — NEVER a bare one-word verb like \"attend\" or \"call\" on its own; the capture \"title\" must likewise never be a single bare verb. MULTI-ITEM LISTS: whenever the user's note lists several items for one errand (a shopping list, a packing list, a checklist, a list of errands), emit exactly ONE entry in \"extracted_tasks\" that combines the items into a single task with the same leading verb and every item named (e.g. \"Get milk, eggs, bread, coffee\") — never one task per item — and keep the full itemized list with every item named in \"summary\". Follow this style: concrete sentence-case title, complete-sentence summary, topical tags only.";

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
            "Essencia window itself",
            "whenever an image is attached and shows useful content",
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
            "first-person statements",
            "never start a title or summary",
            "sentence case",
            "never begin with \"Screenshot of\"",
            "do not inventory every icon",
            "No speech detected",
            "hyphenate multiword topics",
            // v4: no worked examples (they hijack high-fidelity
            // quants — bench-proven; absence asserted below).
            "must not simply repeat the title",
            "solely of bracketed non-speech markers",
            "never leave a concrete to-do only in the title and summary",
            "do not turn a reminder into a phone call",
        ] {
            assert!(SYSTEM_PROMPT.contains(needle), "prompt missing: {needle}");
        }
    }

    #[test]
    fn prompt_has_no_worked_examples() {
        // v4 (ADR-0098): examples hijack high-fidelity quants.
        assert!(!SYSTEM_PROMPT.contains("EXAMPLE of correct output"));
        assert!(!SYSTEM_PROMPT.contains("EXAMPLE for the note"));
    }

    #[test]
    fn prompt_v7b_avoids_leaking_examples_and_tightens_image_and_due_gates() {
        // v7b (2026-12-16): no concrete clock times or named languages that
        // hijack outputs, symmetrical IMAGE GATE, strict date-only due_text,
        // and pure reference info contrast.
        assert!(!SYSTEM_PROMPT.contains("14:35"));
        assert!(!SYSTEM_PROMPT.contains("07:00"));
        assert!(!SYSTEM_PROMPT.contains("Spanish"));
        assert!(SYSTEM_PROMPT.contains("if no day or time is stated, omit \"due_text\""));
        assert!(
            SYSTEM_PROMPT
                .contains("preserve exact codes, IDs, numbers, addresses, and URLs verbatim")
        );
        assert!(
            SYSTEM_PROMPT
                .contains("Match the language of the note (never translate to another language)")
        );
        assert!(SYSTEM_PROMPT.contains("IMAGE GATE:"));
        assert!(SYSTEM_PROMPT.contains("Pure reference info"));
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
