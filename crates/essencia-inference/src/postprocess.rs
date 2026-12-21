//! Deterministic post-processing of model-extracted fields (Pass 3
//! structural split out of `pipeline`, behavior-preserving): tag
//! normalization, narrator-voice stripping, repeated list-task
//! collapsing, and due-text sanitization / date validation. The
//! pipeline module keeps the two-stage flow and telemetry and
//! re-exports the public entry points below.

use chrono::{Datelike, NaiveDate, NaiveDateTime, NaiveTime};
use essencia_core::domain::normalize_tags;

use crate::datetime::parse_due_input;
use crate::pipeline::{ExtractedTaskSpec, capitalize_first, truncate_label};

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

/// Drop filler or invalid-date due hints to `None`; keep valid parsed hints
/// and unresolved-but-plausible natural phrases (e.g. "Dec 20 at 5pm").
pub(crate) fn sanitize_due_text(raw: &str, now: NaiveDateTime) -> Option<String> {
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
pub(crate) fn strip_narrator_prefix(text: &str) -> String {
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

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::{NaiveDate, NaiveDateTime, NaiveTime};

    fn fixed_now() -> NaiveDateTime {
        // Monday, 2026-12-07, 11:00:00 local (desktop fixture clock).
        NaiveDateTime::new(
            NaiveDate::from_ymd_opt(2026, 12, 7).expect("fixture date"),
            NaiveTime::from_hms_opt(11, 0, 0).expect("fixture time"),
        )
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
}
