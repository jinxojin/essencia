//! Shared bidirectional Tape marker math (ADR-0111 / ADR-0113).
//!
//! Pure, unconditional module (zero `rusqlite`/`uniffi`/`std::fs`) so
//! Desktop and Mobile share the exact same marker window, chunk-assignment,
//! and turn-snapped seek semantics without any user toggle.
//!
//! Raw marker honesty (ADR-0111 Invariant 1): stored `[MM:SS]` timestamps
//! in `capture.body` are never shifted or rewritten; only seek targets and
//! chunk/turn emphasis windows adapt bidirectionally.

use crate::diarization::AttributedSegment;

/// Lookback before a user marker tap (late human reaction: listen → tap).
pub const MARKER_WINDOW_BEFORE_MS: u64 = 12_000;
/// Lookahead after a user marker tap (proactive bookmark before a topic).
pub const MARKER_WINDOW_AFTER_MS: u64 = 10_000;
/// Maximum rewind when snapping a bare marker tap inside a long monologue.
pub const MARKER_SNAP_MAX_REWIND_MS: u64 = 10_000;
/// Post-turn silence gap where a bare tap still snaps back to the turn.
pub const MARKER_POST_TURN_GAP_MS: u64 = 4_000;
/// Pre-turn silence gap where a bare tap snaps forward to the next turn.
pub const MARKER_PRE_TURN_GAP_MS: u64 = 3_000;

/// Resolves the playback seek target for a marker pill tap.
///
/// Labeled bookmarks (`[00:29] Q3 Budget`) and non-diarized Tapes
/// (`segments.is_empty()`) return `marker_ms` verbatim. Bare quick-taps
/// on a diarized Tape snap to the opening of the active/just-ended turn
/// (capped at [`MARKER_SNAP_MAX_REWIND_MS`]) or the next imminent turn.
pub fn resolve_marker_seek_ms(
    marker_ms: u64,
    has_label: bool,
    segments: &[AttributedSegment],
) -> u64 {
    if has_label || segments.is_empty() {
        return marker_ms;
    }
    // 1. Inside a turn: rewind to turn start (capped at 10 s for monologues).
    if let Some(seg) = segments
        .iter()
        .find(|s| s.start_ms <= marker_ms && marker_ms <= s.end_ms)
    {
        return seg
            .start_ms
            .max(marker_ms.saturating_sub(MARKER_SNAP_MAX_REWIND_MS));
    }
    // 2. Post-turn silence gap: snap back to the just-ended turn.
    if let Some(prev) = segments.iter().rev().find(|s| s.end_ms < marker_ms)
        && marker_ms - prev.end_ms <= MARKER_POST_TURN_GAP_MS
    {
        return prev
            .start_ms
            .max(marker_ms.saturating_sub(MARKER_SNAP_MAX_REWIND_MS));
    }
    // 3. Pre-turn silence gap: snap forward to the imminent turn.
    if let Some(next) = segments.iter().find(|s| s.start_ms > marker_ms)
        && next.start_ms - marker_ms <= MARKER_PRE_TURN_GAP_MS
    {
        return next.start_ms;
    }
    marker_ms
}

/// Assigns each user marker timestamp bidirectionally to every chunk span
/// overlapping `[moment - MARKER_WINDOW_BEFORE_MS, moment + MARKER_WINDOW_AFTER_MS]`.
pub fn assign_markers_to_chunk_spans(
    marker_ms: &[u64],
    chunk_starts: &[Option<u64>],
) -> Vec<Vec<u64>> {
    let mut assigned: Vec<Vec<u64>> = vec![Vec::new(); chunk_starts.len()];
    if marker_ms.is_empty() || chunk_starts.is_empty() {
        return assigned;
    }
    if chunk_starts.len() == 1 {
        assigned[0] = marker_ms.to_vec();
        return assigned;
    }
    let stamped: Vec<(usize, u64)> = chunk_starts
        .iter()
        .enumerate()
        .filter_map(|(idx, start)| start.map(|ms| (idx, ms)))
        .collect();
    if stamped.is_empty() {
        assigned[0] = marker_ms.to_vec();
        return assigned;
    }
    let mut spans: Vec<(usize, u64, u64)> = Vec::with_capacity(stamped.len());
    for i in 0..stamped.len() {
        let (chunk_idx, start_ms) = stamped[i];
        let end_ms = stamped
            .get(i + 1)
            .map(|(_, next_start)| *next_start)
            .unwrap_or(u64::MAX);
        spans.push((chunk_idx, start_ms, end_ms));
    }
    let fallback_chunk = spans[0].0;
    for &moment in marker_ms {
        let win_start = moment.saturating_sub(MARKER_WINDOW_BEFORE_MS);
        let win_end = moment.saturating_add(MARKER_WINDOW_AFTER_MS);
        let mut matched = false;
        for &(chunk_idx, start_ms, end_ms) in &spans {
            if win_start <= end_ms && win_end >= start_ms {
                assigned[chunk_idx].push(moment);
                matched = true;
            }
        }
        if !matched {
            assigned[fallback_chunk].push(moment);
        }
    }
    assigned
}

/// Returns `true` when `[start_ms, end_ms]` overlaps any user marker's
/// bidirectional window (`[-12s, +10s]`).
pub fn turn_overlaps_marker_window(
    start_ms: u64,
    end_ms: u64,
    marker_timestamps_ms: &[u64],
) -> bool {
    marker_timestamps_ms.iter().any(|&m| {
        start_ms <= m.saturating_add(MARKER_WINDOW_AFTER_MS)
            && end_ms >= m.saturating_sub(MARKER_WINDOW_BEFORE_MS)
    })
}

/// Extracts unique line-head `[MM:SS]` / `[H:MM:SS]` marker timestamps
/// from `body` in first-appearance order.
pub fn parse_body_marker_timestamps_ms(body: &str) -> Vec<u64> {
    let mut out = Vec::new();
    for line in body.lines() {
        let trimmed = line.trim();
        let Some(rest) = trimmed.strip_prefix('[') else {
            continue;
        };
        let Some((stamp, _)) = rest.split_once(']') else {
            continue;
        };
        let Some(ms) = parse_marker_stamp(stamp) else {
            continue;
        };
        if !out.contains(&ms) {
            out.push(ms);
        }
    }
    out
}

fn parse_marker_stamp(stamp: &str) -> Option<u64> {
    if stamp.is_empty() || !stamp.bytes().all(|b| b.is_ascii_digit() || b == b':') {
        return None;
    }
    let parts: Vec<&str> = stamp.split(':').collect();
    match parts.as_slice() {
        [minutes, seconds] => {
            if !matches!(minutes.len(), 1..=2) || seconds.len() != 2 {
                return None;
            }
            let m: u64 = minutes.parse().ok()?;
            let s: u64 = seconds.parse().ok()?;
            if m >= 60 || s >= 60 {
                return None;
            }
            Some((m * 60 + s) * 1_000)
        }
        [hours, minutes, seconds] => {
            if !matches!(hours.len(), 1..=3) || minutes.len() != 2 || seconds.len() != 2 {
                return None;
            }
            let h: u64 = hours.parse().ok()?;
            let m: u64 = minutes.parse().ok()?;
            let s: u64 = seconds.parse().ok()?;
            if m >= 60 || s >= 60 {
                return None;
            }
            Some(((h * 60 + m) * 60 + s) * 1_000)
        }
        _ => None,
    }
}

/// Rewrites the label of the first marker line whose stamp parses to
/// `marker_ms` (ADR-0111 Invariant 1, raw marker honesty): the exact
/// original `[MM:SS]` / `[H:MM:SS]` stamp token, every other line, and
/// all line endings are preserved verbatim — only the text after the
/// stamp on the matched line changes. A blank `new_label` reduces the
/// line to the bare stamp. Returns `body` unchanged when no line
/// matches (never fabricates a marker line).
pub fn update_marker_label_in_body(body: &str, marker_ms: u64, new_label: &str) -> String {
    let trimmed_label = new_label.trim();
    let mut out = String::with_capacity(body.len());
    let mut replaced = false;
    for line in body.split_inclusive('\n') {
        let (core, newline) = match line.strip_suffix('\n') {
            Some(rest) => (rest, "\n"),
            None => (line, ""),
        };
        let (content, carriage) = match core.strip_suffix('\r') {
            Some(rest) => (rest, "\r"),
            None => (core, ""),
        };
        let trimmed = content.trim();
        if !replaced
            && let Some(stamp) = marker_line_stamp(trimmed)
            && parse_marker_stamp(stamp).is_some_and(|ms| ms == marker_ms)
        {
            let rewritten = if trimmed_label.is_empty() {
                format!("[{stamp}]")
            } else {
                format!("[{stamp}] {trimmed_label}")
            };
            out.push_str(&rewritten);
            out.push_str(carriage);
            out.push_str(newline);
            replaced = true;
            continue;
        }
        out.push_str(line);
    }
    out
}

/// The original stamp text (no brackets) of a trimmed `[MM:SS] label` /
/// `[H:MM:SS] label` line, when the line starts with a valid bracketed
/// stamp.
fn marker_line_stamp(trimmed_line: &str) -> Option<&str> {
    let rest = trimmed_line.strip_prefix('[')?;
    let (stamp, _) = rest.split_once(']')?;
    parse_marker_stamp(stamp).is_some().then_some(stamp)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn seg(start_ms: u64, end_ms: u64, speaker: &str) -> AttributedSegment {
        AttributedSegment {
            seq: 0,
            start_ms,
            end_ms,
            cluster_id: 0,
            speaker_profile_id: None,
            speaker_label: speaker.to_owned(),
            text: "turn".to_owned(),
        }
    }

    #[test]
    fn resolve_marker_seek_covers_all_habits() {
        let segments = vec![
            seg(10_000, 18_000, "Speaker 1"),
            seg(30_000, 75_000, "Speaker 2"),
            seg(90_000, 95_000, "Speaker 1"),
        ];
        // Labeled bookmark & empty segments return exact marker_ms.
        assert_eq!(resolve_marker_seek_ms(15_000, true, &segments), 15_000);
        assert_eq!(resolve_marker_seek_ms(15_000, false, &[]), 15_000);
        // Mid-turn snaps to turn start.
        assert_eq!(resolve_marker_seek_ms(15_000, false, &segments), 10_000);
        // Long 45s monologue caps rewind at 10s.
        assert_eq!(resolve_marker_seek_ms(60_000, false, &segments), 50_000);
        // Post-turn silence gap (2s after 18s) snaps back to prev start (10s).
        assert_eq!(resolve_marker_seek_ms(20_000, false, &segments), 10_000);
        // Pre-turn silence gap (2s before 90s, far from 75s) snaps forward to 90s.
        assert_eq!(resolve_marker_seek_ms(88_000, false, &segments), 90_000);
        // Far from any turn returns exact marker_ms.
        assert_eq!(resolve_marker_seek_ms(82_000, false, &segments), 82_000);
    }

    #[test]
    fn assign_markers_to_chunk_spans_handles_bidirectional_seams() {
        let starts = [Some(0), Some(60_000), Some(120_000)];
        // Mid-chunk stays in chunk 0 only.
        assert_eq!(
            assign_markers_to_chunk_spans(&[30_000], &starts),
            vec![vec![30_000], vec![], vec![]]
        );
        // Late-reaction seam tap (01:04) attaches to both chunk 0 and chunk 1.
        assert_eq!(
            assign_markers_to_chunk_spans(&[64_000], &starts),
            vec![vec![64_000], vec![64_000], vec![]]
        );
        // Proactive bookmark seam tap (00:56) attaches to both chunk 0 and chunk 1.
        assert_eq!(
            assign_markers_to_chunk_spans(&[56_000], &starts),
            vec![vec![56_000], vec![56_000], vec![]]
        );
        // Single chunk or unstamped chunks all land in chunk 0.
        assert_eq!(
            assign_markers_to_chunk_spans(&[10_000, 90_000], &[Some(0)]),
            vec![vec![10_000, 90_000]]
        );
        assert_eq!(
            assign_markers_to_chunk_spans(&[10_000], &[None, None]),
            vec![vec![10_000], vec![]]
        );
    }

    #[test]
    fn parse_body_markers_extracts_unique_valid_stamps() {
        let body = "[00:12]\nPlain note\n[00:12] dup\n[1:02:03] chapter\n[16:9] bad\n";
        assert_eq!(
            parse_body_marker_timestamps_ms(body),
            vec![12_000, 3_723_000]
        );
    }

    #[test]
    fn update_label_adds_updates_and_clears_verbatim() {
        // Add: a blank [00:28] line gains a trimmed label.
        assert_eq!(
            update_marker_label_in_body("[00:28]\nplain prose\n", 28_000, "  Callback  "),
            "[00:28] Callback\nplain prose\n"
        );
        // Update: H:MM:SS stamp kept verbatim; surrounding prose and the
        // other marker line untouched.
        assert_eq!(
            update_marker_label_in_body(
                "intro line\n[1:02:03] old label\n[00:28] keep me\noutro\n",
                3_723_000,
                "new label"
            ),
            "intro line\n[1:02:03] new label\n[00:28] keep me\noutro\n"
        );
        // Clear: a blank label reduces the line to the bare stamp.
        assert_eq!(
            update_marker_label_in_body("[00:28] Callback\n", 28_000, "   "),
            "[00:28]\n"
        );
        // First match wins when the same stamp appears twice.
        assert_eq!(
            update_marker_label_in_body("[00:28] first\n[00:28] second\n", 28_000, "one"),
            "[00:28] one\n[00:28] second\n"
        );
    }

    #[test]
    fn update_label_no_match_and_no_trailing_newline_stay_verbatim() {
        let body = "prose only\n[00:28] stamp\nlast line no newline";
        assert_eq!(update_marker_label_in_body(body, 99_000, "x"), body);
        // Unmatched rewrite keeps the missing final newline exactly.
        let updated = update_marker_label_in_body(body, 28_000, "renamed");
        assert_eq!(updated, "prose only\n[00:28] renamed\nlast line no newline");
        // CRLF endings survive on untouched lines.
        assert_eq!(
            update_marker_label_in_body("[00:28] old\r\nnext\r\n", 28_000, ""),
            "[00:28]\r\nnext\r\n"
        );
    }
}
