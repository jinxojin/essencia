//! Grounded Ask Vault prompt/citation engine (ADR-0109 §5): the pure
//! prompt budgeter, inline-citation parser, and temporal-hint detector
//! behind the Search-tab Ask Vault. Always compiled (no feature gate):
//! both generation paths — llama.cpp streaming through the FFI bridge
//! and the shell-side LiteRT-LM streaming driver — consume the same
//! prompt contract, so phone and any desktop adoption stay identical.
//!
//! Honesty contract: the system prompt pins every claim to the numbered
//! vault items with inline `[n]` / `[Tn]` citations and forces an
//! explicit "couldn't find it in your vault" refusal — a grounded
//! answer is never fabricated, and an ungrounded question is refused.

use std::collections::BTreeSet;

/// Context budget for the Lite / Qwen 3.5 0.8B pack (ADR-0109 §5:
/// <= 900 context tokens at ~4 chars/token).
pub const ASK_CONTEXT_CHARS_LITE: usize = 3_600;

/// Context budget for the Standard / Gemma 4 E2B pack (ADR-0109 §5:
/// <= 1,600 context tokens at ~4 chars/token).
pub const ASK_CONTEXT_CHARS_STANDARD: usize = 6_400;

/// Hard cap on numbered capture blocks (`[1]`..`[5]`), ADR-0109 §5.
const MAX_ASK_CAPTURES: usize = 5;

/// Hard cap on task blocks (`[T1]`..`[T5]`), ADR-0109 §5.
const MAX_ASK_TASKS: usize = 5;

/// Conversation memory handed to the prompt: the last 2 prior turns
/// (the UI keeps 3; the oldest drops out of the prompt budget).
const MAX_PRIOR_TURNS: usize = 2;

/// Per-capture text cap (~300 tokens): one huge item can never eat the
/// whole vault budget, so every retrieved item keeps a voice.
const ASK_CAPTURE_TEXT_CHAR_CAP: usize = 1_200;

/// Per-item title cap (capture titles and task titles are short).
const ASK_TITLE_CHAR_CAP: usize = 160;

/// Per-turn answer cap in the prior-conversation block.
const ASK_PRIOR_ANSWER_CHAR_CAP: usize = 600;

/// Per-turn question cap in the prior-conversation block.
const ASK_PRIOR_QUESTION_CHAR_CAP: usize = 300;

/// A vault block smaller than this after budget truncation is noise,
/// not grounding — the block (and everything after it) is dropped.
const ASK_MIN_BLOCK_CHARS: usize = 40;

/// Strict grounding system prompt (ADR-0109 §5): answer only from the
/// provided vault items, cite inline as `[1]` / `[T1]`, and state
/// plainly when the vault does not contain the answer.
pub const ASK_SYSTEM_PROMPT: &str = r#"You are Essencia's vault assistant. Answer the user's question using ONLY the numbered vault items provided with it.

RULES:
- Answer only from the provided captures and tasks. Never invent facts, dates, names, or details that are not in them.
- Cite every claim inline with its item number: [1], [2], ... for captures and [T1], [T2], ... for tasks. Put each citation right after the sentence it supports.
- If the vault items do not contain the answer, say plainly that you couldn't find it in the vault. Never guess and never pad.
- Answer in the same language as the question.
- Be concise: one to three short sentences plus citations."#;

/// One prior question/answer pair of the ephemeral Ask Vault session
/// (local-only, never synced — ADR-0109 §5).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AskTurn {
    pub question: String,
    pub answer: String,
}

/// One retrieved capture as a grounded context block: `[n] Title
/// (date)` followed by its text. `date` is the capture's created-at
/// stamp when the caller has one (`None` omits the parenthetical).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AskCaptureContext {
    pub title: String,
    pub date: Option<String>,
    pub text: String,
}

/// One retrieved task as a grounded context block: `[Tn] Title
/// (due ...)` on a single line.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AskTaskContext {
    pub title: String,
    pub due: Option<String>,
}

/// The rendered grounded prompt: system grounding rules + the user
/// turn carrying the budgeted vault items, prior turns, and question.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AskPrompt {
    pub system_prompt: String,
    pub user_prompt: String,
    /// 0-based indices (into the caller's `captures` slice) of the
    /// captures actually rendered inside the char budget (T32) — a
    /// partially truncated block still counts as rendered; blocks the
    /// budget dropped whole, and captures past the
    /// [`MAX_ASK_CAPTURES`] cap, do not. Citation number = index + 1.
    /// Callers must filter their source lists / citation validation
    /// to these indices: a dropped tail item was never shown to the
    /// model and must never validate as cited.
    pub rendered_capture_indices: Vec<usize>,
    /// Same contract for tasks (citation `[T{index + 1}]`).
    pub rendered_task_indices: Vec<usize>,
}

/// Builds the grounded Ask Vault prompt (ADR-0109 §5): at most 5
/// captures (`[1]`..`[5]`) and 5 tasks (`[T1]`..`[T5]`) as numbered
/// context blocks budgeted to `max_context_chars`, the last 2 prior
/// turns, and the question. Truncation is UTF-8 safe (char-boundary
/// slices only); when the budget runs out, lower-ranked blocks are
/// dropped whole rather than half-rendered.
pub fn build_ask_prompt(
    question: &str,
    captures: &[AskCaptureContext],
    tasks: &[AskTaskContext],
    turns: &[AskTurn],
    max_context_chars: usize,
) -> AskPrompt {
    let captures = &captures[..captures.len().min(MAX_ASK_CAPTURES)];
    let tasks = &tasks[..tasks.len().min(MAX_ASK_TASKS)];
    // The most recent turns, oldest first.
    let turns = &turns[turns.len().saturating_sub(MAX_PRIOR_TURNS)..];

    let mut user_prompt = String::from("Vault items:\n");
    let (vault_blocks, rendered_capture_indices, rendered_task_indices) =
        budget_vault_blocks(captures, tasks, max_context_chars);
    user_prompt.push_str(&vault_blocks);
    if !turns.is_empty() {
        user_prompt.push_str("\nPrevious turns (oldest first):\n");
        for turn in turns {
            let question = truncate_chars(turn.question.trim(), ASK_PRIOR_QUESTION_CHAR_CAP);
            let answer = truncate_chars(turn.answer.trim(), ASK_PRIOR_ANSWER_CHAR_CAP);
            user_prompt.push_str(&format!("Q: {question}\nA: {answer}\n"));
        }
    }
    user_prompt.push_str(&format!("\nQuestion: {}\nAnswer:", question.trim()));
    AskPrompt {
        system_prompt: ASK_SYSTEM_PROMPT.to_owned(),
        user_prompt,
        rendered_capture_indices,
        rendered_task_indices,
    }
}

/// Which source family a budgeted block belongs to, with its 0-based
/// index in that family (T32 rendered-index reporting).
enum VaultBlockSource {
    Capture(usize),
    Task(usize),
}

/// The budgeter: numbered `[n]`/`[Tn]` blocks for captures then tasks,
/// rendered in rank order until `max_context_chars` is exhausted. Each
/// block is capped per item first (one huge item can never eat the
/// whole budget); the last block that only partially fits is truncated
/// at a char boundary, and anything below [`ASK_MIN_BLOCK_CHARS`]
/// remaining is dropped (noise, not grounding). Returns the rendered
/// text plus the exact capture/task indices that made it in (T32) —
/// prompt text and citation numbering are unchanged from the
/// pre-reporting budgeter.
fn budget_vault_blocks(
    captures: &[AskCaptureContext],
    tasks: &[AskTaskContext],
    max_context_chars: usize,
) -> (String, Vec<usize>, Vec<usize>) {
    let mut blocks: Vec<(VaultBlockSource, String)> =
        Vec::with_capacity(captures.len() + tasks.len());
    for (index, capture) in captures.iter().enumerate() {
        let title = truncate_chars(capture.title.trim(), ASK_TITLE_CHAR_CAP);
        let date = capture
            .date
            .as_deref()
            .map(str::trim)
            .filter(|date| !date.is_empty());
        let text = truncate_chars(capture.text.trim(), ASK_CAPTURE_TEXT_CHAR_CAP);
        let mut block = format!("[{}] {}", index + 1, title);
        if let Some(date) = date {
            block.push_str(&format!(" ({date})"));
        }
        block.push('\n');
        block.push_str(text);
        block.push('\n');
        blocks.push((VaultBlockSource::Capture(index), block));
    }
    for (index, task) in tasks.iter().enumerate() {
        let title = truncate_chars(task.title.trim(), ASK_TITLE_CHAR_CAP);
        let due = task
            .due
            .as_deref()
            .map(str::trim)
            .filter(|due| !due.is_empty());
        let mut block = format!("[T{}] {}", index + 1, title);
        if let Some(due) = due {
            block.push_str(&format!(" (due {due})"));
        }
        block.push('\n');
        blocks.push((VaultBlockSource::Task(index), block));
    }

    let mut rendered = String::new();
    let mut rendered_captures = Vec::new();
    let mut rendered_tasks = Vec::new();
    for (source, block) in blocks {
        let remaining = max_context_chars.saturating_sub(rendered.chars().count());
        if remaining < ASK_MIN_BLOCK_CHARS {
            break;
        }
        let take = block.chars().count().min(remaining);
        rendered.push_str(truncate_chars(&block, take));
        // Even a partially truncated block was shown to the model
        // under its citation number, so it counts as rendered (T32).
        match source {
            VaultBlockSource::Capture(index) => rendered_captures.push(index),
            VaultBlockSource::Task(index) => rendered_tasks.push(index),
        }
    }
    (rendered, rendered_captures, rendered_tasks)
}

/// UTF-8-safe truncation: never splits a multi-byte character.
fn truncate_chars(text: &str, max_chars: usize) -> &str {
    match text.char_indices().nth(max_chars) {
        Some((byte_index, _)) => &text[..byte_index],
        None => text,
    }
}

/// Inline `[n]` citations of a reply: unique, ascending, and only
/// numbers within `1..=max_index` — `[Tn]` task citations and any
/// out-of-range or non-numeric bracket never enter the list.
pub fn extract_cited_indices(reply: &str, max_index: usize) -> Vec<usize> {
    let bytes = reply.as_bytes();
    let mut indices = BTreeSet::new();
    let mut cursor = 0;
    while cursor < bytes.len() {
        if bytes[cursor] != b'[' {
            cursor += 1;
            continue;
        }
        let mut digit_cursor = cursor + 1;
        let mut value: u64 = 0;
        let mut digits = 0;
        while digit_cursor < bytes.len() && bytes[digit_cursor].is_ascii_digit() {
            if digits < 9 {
                // Digits beyond 9 cannot be a valid index here; stop
                // accumulating so a long digit run never overflows.
                value = value * 10 + u64::from(bytes[digit_cursor] - b'0');
                digits += 1;
            }
            digit_cursor += 1;
        }
        let parsed = usize::try_from(value).ok();
        if digits > 0
            && digit_cursor < bytes.len()
            && bytes[digit_cursor] == b']'
            && parsed.is_some_and(|index| (1..=max_index).contains(&index))
        {
            indices.insert(parsed.unwrap());
        }
        cursor = digit_cursor;
    }
    indices.into_iter().collect()
}

/// Temporal words that make "merge upcoming tasks into the retrieval"
/// worth it (ADR-0109 §5 temporal hint). Kept in sync with the Kotlin
/// mirror in `search/AskVaultController.kt` — change both together.
const TEMPORAL_HINTS: &[&str] = &[
    "today",
    "tonight",
    "tomorrow",
    "yesterday",
    "weekend",
    "week",
    "month",
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
    "due",
    "deadline",
    "scheduled",
    "upcoming",
    "overdue",
    "when",
    "date",
    "soon",
    "morning",
    "afternoon",
    "evening",
    "night",
    "reminder",
    "noon",
];

/// Whether the question asks about time/due dates (drives merging
/// upcoming tasks into the Ask retrieval). Word-boundary matched, so
/// "validate" never trips "date" and "update" never trips "date".
pub fn has_temporal_hint(question: &str) -> bool {
    let lowered = question.to_lowercase();
    TEMPORAL_HINTS
        .iter()
        .any(|hint| contains_word(&lowered, hint))
}

/// Substring `needle` present in `haystack` at a non-alphanumeric
/// boundary (byte indices from `match_indices` are always char
/// boundaries, so the slicing below is UTF-8 safe).
fn contains_word(haystack: &str, needle: &str) -> bool {
    haystack.match_indices(needle).any(|(index, matched)| {
        let before_ok = index == 0
            || !haystack[..index]
                .chars()
                .last()
                .is_some_and(|c| c.is_alphanumeric());
        let end = index + matched.len();
        let after_ok = end >= haystack.len()
            || !haystack[end..]
                .chars()
                .next()
                .is_some_and(|c| c.is_alphanumeric());
        before_ok && after_ok
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn capture(title: &str, text: &str) -> AskCaptureContext {
        AskCaptureContext {
            title: title.to_owned(),
            date: Some("2026-12-20".to_owned()),
            text: text.to_owned(),
        }
    }

    #[test]
    fn context_budget_constants_match_the_adr() {
        assert_eq!(ASK_CONTEXT_CHARS_LITE, 3_600);
        assert_eq!(ASK_CONTEXT_CHARS_STANDARD, 6_400);
    }

    #[test]
    fn system_prompt_pins_grounding_citations_and_refusal() {
        assert!(ASK_SYSTEM_PROMPT.contains("ONLY the numbered vault items"));
        assert!(ASK_SYSTEM_PROMPT.contains("[1]"));
        assert!(ASK_SYSTEM_PROMPT.contains("[T1]"));
        assert!(ASK_SYSTEM_PROMPT.contains("couldn't find it in the vault"));
    }

    #[test]
    fn prompt_numbers_captures_tasks_and_prior_turns() {
        let captures: Vec<AskCaptureContext> = (1..=6)
            .map(|index| capture(&format!("Cap {index}"), &format!("body {index}")))
            .collect();
        let tasks: Vec<AskTaskContext> = (1..=6)
            .map(|index| AskTaskContext {
                title: format!("Task {index}"),
                due: Some("Friday 10:00".to_owned()),
            })
            .collect();
        let turns: Vec<AskTurn> = (1..=3)
            .map(|index| AskTurn {
                question: format!("q{index}"),
                answer: format!("a{index}"),
            })
            .collect();
        let prompt = build_ask_prompt(
            "what did I note?",
            &captures,
            &tasks,
            &turns,
            ASK_CONTEXT_CHARS_STANDARD,
        );
        // Only the first 5 captures and 5 tasks survive the caps.
        assert!(prompt.user_prompt.contains("[1] Cap 1"));
        assert!(prompt.user_prompt.contains("[5] Cap 5"));
        assert!(!prompt.user_prompt.contains("[6]"));
        assert!(
            prompt
                .user_prompt
                .contains("[T1] Task 1 (due Friday 10:00)")
        );
        assert!(prompt.user_prompt.contains("[T5] Task 5"));
        assert!(!prompt.user_prompt.contains("[T6]"));
        // Only the last 2 turns, oldest first.
        assert!(prompt.user_prompt.contains("Q: q2\nA: a2"));
        assert!(prompt.user_prompt.contains("Q: q3\nA: a3"));
        assert!(!prompt.user_prompt.contains("q1"));
        assert!(prompt.user_prompt.contains("Question: what did I note?"));
        assert_eq!(prompt.system_prompt, ASK_SYSTEM_PROMPT);
    }

    #[test]
    fn date_and_due_parentheticals_omit_empty_values() {
        let prompt = build_ask_prompt(
            "q",
            &[AskCaptureContext {
                title: "No date".to_owned(),
                date: None,
                text: "text".to_owned(),
            }],
            &[AskTaskContext {
                title: "Undue".to_owned(),
                due: Some("  ".to_owned()),
            }],
            &[],
            ASK_CONTEXT_CHARS_LITE,
        );
        assert!(prompt.user_prompt.contains("[1] No date\n"));
        assert!(prompt.user_prompt.contains("[T1] Undue\n"));
    }

    #[test]
    fn budget_truncates_without_splitting_utf8() {
        // Multi-byte-heavy texts far over the Lite budget: every block
        // boundary stays a char boundary and the vault section stays
        // within the budget.
        let captures: Vec<AskCaptureContext> = (0..5)
            .map(|index| AskCaptureContext {
                title: format!("Capé {}", index),
                date: None,
                text: "日本語のメモ🔒 repeated ".repeat(200),
            })
            .collect();
        let prompt = build_ask_prompt("q", &captures, &[], &[], ASK_CONTEXT_CHARS_LITE);
        let vault_section = prompt
            .user_prompt
            .strip_prefix("Vault items:\n")
            .and_then(|rest| rest.split("\nQuestion:").next())
            .expect("vault section marker");
        assert!(vault_section.chars().count() <= ASK_CONTEXT_CHARS_LITE);
        // The render is valid String by construction; prove the CJK
        // and emoji survived intact inside the budget.
        assert!(vault_section.contains('日'));
        assert!(vault_section.contains('🔒'));
    }

    #[test]
    fn tiny_remaining_budget_drops_blocks_whole() {
        // Budget exhausted after one partial block: the next block has
        // zero budget left and is dropped, never half-rendered.
        let prompt = build_ask_prompt(
            "q",
            &[
                capture("First", &"a".repeat(2_000)),
                capture("Second", &"b".repeat(2_000)),
            ],
            &[],
            &[],
            60,
        );
        let section = prompt.user_prompt.split("\nQuestion:").next().unwrap();
        assert!(section.contains("[1] First"));
        assert!(!section.contains("[2]"));
    }

    #[test]
    fn cited_indices_dedupe_sort_and_bound() {
        assert_eq!(
            extract_cited_indices("see [2] and [1] again [2]", 5),
            vec![1, 2]
        );
        // Out-of-range and task citations never enter the list.
        assert_eq!(
            extract_cited_indices("[6] [T1] [0] [] [x]", 5),
            Vec::<usize>::new()
        );
        // A long digit run cannot overflow.
        assert_eq!(
            extract_cited_indices(&format!("[{}]", "9".repeat(30)), 5),
            Vec::<usize>::new()
        );
        assert_eq!(extract_cited_indices("[1][2][3]", 3), vec![1, 2, 3]);
    }

    #[test]
    fn rendered_indices_report_exactly_the_budgeted_blocks() {
        // T32: the budget fits the first capture (partially) and drops
        // the tail capture and every task — the reported indices must
        // say exactly that, so callers can exclude the dropped tail
        // from sources and citation validation.
        let prompt = build_ask_prompt(
            "q",
            &[
                capture("First", &"a".repeat(2_000)),
                capture("Second", &"b".repeat(2_000)),
            ],
            &[AskTaskContext {
                title: "Task one".to_owned(),
                due: None,
            }],
            &[],
            60,
        );
        assert_eq!(prompt.rendered_capture_indices, vec![0]);
        assert_eq!(prompt.rendered_task_indices, Vec::<usize>::new());
        // Prompt text / numbering preserved: [1] rendered, [2]/[T1] absent.
        assert!(prompt.user_prompt.contains("[1] First"));
        assert!(!prompt.user_prompt.contains("[2]"));
        assert!(!prompt.user_prompt.contains("[T1]"));
        // A citation to the dropped tail can never validate against
        // the rendered count.
        assert_eq!(
            extract_cited_indices(
                "see [1] and [2] and [T1]",
                prompt.rendered_capture_indices.len()
            ),
            vec![1]
        );
    }

    #[test]
    fn rendered_indices_cover_caps_and_partial_tail_block() {
        // T32: items past the 5/5 caps are not rendered; a partially
        // truncated last block still counts as rendered.
        let captures: Vec<AskCaptureContext> = (1..=6)
            .map(|index| capture(&format!("Cap {index}"), &format!("body {index}")))
            .collect();
        let tasks: Vec<AskTaskContext> = (1..=6)
            .map(|index| AskTaskContext {
                title: format!("Task {index}"),
                due: None,
            })
            .collect();
        let prompt = build_ask_prompt("q", &captures, &tasks, &[], ASK_CONTEXT_CHARS_STANDARD);
        assert_eq!(prompt.rendered_capture_indices, vec![0, 1, 2, 3, 4]);
        assert_eq!(prompt.rendered_task_indices, vec![0, 1, 2, 3, 4]);

        // Budget for one full block plus a >= ASK_MIN_BLOCK_CHARS slice
        // of the second: both count as rendered.
        let first = capture("First", &"a".repeat(100));
        let second = capture("Second", &"b".repeat(100));
        // "[1] First (2026-12-20)\n" + 100 + "\n" = 124 chars; +50 more.
        let prompt = build_ask_prompt("q", &[first, second], &[], &[], 174);
        assert_eq!(prompt.rendered_capture_indices, vec![0, 1]);
        assert!(prompt.user_prompt.contains("[2] Second"));

        // A budget below the minimum block size renders nothing.
        let prompt = build_ask_prompt("q", &[capture("First", "body")], &[], &[], 10);
        assert!(prompt.rendered_capture_indices.is_empty());
        assert!(prompt.rendered_task_indices.is_empty());
    }

    #[test]
    fn temporal_hint_matches_words_not_substrings() {
        assert!(has_temporal_hint("What is due tomorrow?"));
        assert!(has_temporal_hint("anything due this week"));
        assert!(has_temporal_hint("REMINDER: call mom friday"));
        // Word-boundary discipline: no false positives from compounds.
        assert!(!has_temporal_hint("validate the form"));
        assert!(!has_temporal_hint("update the schedule doc"));
        assert!(!has_temporal_hint("what did I note about bridges"));
    }
}
