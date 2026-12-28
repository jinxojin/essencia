//! Shared wording for caught native-engine panics (ADR-0101 robustness
//! follow-up).
//!
//! llama.cpp / ggml can panic instead of returning `Err` — the Vulkan
//! spike recorded one such panic aborting the process across the UniFFI
//! boundary — so every native inference entry point runs under
//! `catch_unwind`. This module turns the caught payload into one short
//! secret-free line for an error or status string. Pure: no engine is
//! involved, so the UniFFI bridge and the calibration bench report a
//! panic the same way.

use std::any::Any;

/// Longest panic reason kept in a surfaced status string: native payloads
/// can carry a whole formatted buffer, and the cap keeps the status
/// readable without changing the failure itself.
const MAX_REASON_CHARS: usize = 200;

/// Wording for a caught panic whose payload is not plain text.
const FALLBACK: &str = "native panic";

/// Reports the text of a caught panic payload: a `&str` or `String`
/// payload becomes that text (whitespace collapsed, capped at
/// [`MAX_REASON_CHARS`]); every other payload reports
/// [`FALLBACK`] instead of a `Debug` dump, so no engine internals leak
/// into an error the user can copy.
pub fn panic_payload_message(payload: Box<dyn Any + Send>) -> String {
    let text = payload
        .downcast_ref::<&str>()
        .map(|payload| (*payload).to_owned())
        .or_else(|| payload.downcast_ref::<String>().cloned());
    match text {
        Some(text) => one_line(&text),
        None => FALLBACK.to_owned(),
    }
}

/// Collapses line breaks and repeated spaces, then caps the length so the
/// reason stays one readable line inside a multi-line status.
fn one_line(text: &str) -> String {
    let words = text.split_whitespace().collect::<Vec<_>>().join(" ");
    if words.is_empty() || words.chars().count() <= MAX_REASON_CHARS {
        return if words.is_empty() {
            FALLBACK.to_owned()
        } else {
            words
        };
    }
    let head: String = words.chars().take(MAX_REASON_CHARS).collect();
    format!("{head}...")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_payloads_report_their_text() {
        assert_eq!(
            panic_payload_message(Box::new("ggml shader link failed")),
            "ggml shader link failed"
        );
        assert_eq!(
            panic_payload_message(Box::new(String::from("ggml shader link failed"))),
            "ggml shader link failed"
        );
    }

    #[test]
    fn non_text_and_empty_payloads_report_the_fallback() {
        assert_eq!(panic_payload_message(Box::new(7u8)), FALLBACK);
        assert_eq!(panic_payload_message(Box::new(String::new())), FALLBACK);
        assert_eq!(panic_payload_message(Box::new("   ")), FALLBACK);
    }

    #[test]
    fn long_multi_line_payload_stays_one_capped_line() {
        let payload = String::from("first line\nsecond line\tthird ").repeat(30);
        let message = panic_payload_message(Box::new(payload));
        assert!(!message.contains('\n') && !message.contains('\t'));
        assert!(message.ends_with("..."));
        assert!(message.chars().count() <= MAX_REASON_CHARS + 3);
    }
}
