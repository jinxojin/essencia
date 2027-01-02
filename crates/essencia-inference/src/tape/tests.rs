use crate::extraction::{ExtractedTaskCandidate, InferenceError};

use super::*;

#[test]
fn timestamp_formats_minutes_and_hours() {
    assert_eq!(format_timestamp_ms(0), "[00:00]");
    assert_eq!(format_timestamp_ms(65_000), "[01:05]");
    assert_eq!(format_timestamp_ms(599_000), "[09:59]");
    assert_eq!(format_timestamp_ms(3_600_000), "[1:00:00]");
    assert_eq!(format_timestamp_ms(3_725_000), "[1:02:05]");
}

#[test]
fn stitch_dedupes_repeated_seam_words() {
    // The 2 s audio overlap makes whisper repeat "release notes today"
    // at the seam; the repeat is dropped, case/punctuation ignored.
    assert_eq!(
        stitch_chunk_overlap(
            "we will ship the release notes today",
            "Release notes, today! Kaiya owns it."
        ),
        "we will ship the release notes today Kaiya owns it."
    );
    // No overlap: both sides are kept.
    assert_eq!(
        stitch_chunk_overlap("buy tape and nails", "then email Sam"),
        "buy tape and nails then email Sam"
    );
    // A single shared word is coincidence, not a repeated phrase.
    assert_eq!(
        stitch_chunk_overlap("call mom tonight", "tomorrow we meet"),
        "call mom tonight tomorrow we meet"
    );
    // Empty sides degrade honestly.
    assert_eq!(stitch_chunk_overlap("", "next chunk"), "next chunk");
    assert_eq!(stitch_chunk_overlap("prev chunk", "   "), "prev chunk");
}

#[test]
fn stitch_dedupes_exact_seam_regression() {
    // Real recording seam: "It might be good if we did something like" repeated.
    assert_eq!(
        strip_overlap_prefix(
            "It might be good if we did something like this.",
            "It might be good if we did something like a pancake breakfast to encourage them to come."
        ),
        "a pancake breakfast to encourage them to come."
    );
}

#[test]
fn stitch_dedupes_exact_seam_regression_2() {
    // Real recording seam: "It's a lot to deal with for" repeated.
    assert_eq!(
        strip_overlap_prefix(
            "It's a lot to deal with for him.",
            "It's a lot to deal with for middle schooler."
        ),
        "middle schooler."
    );
}

#[test]
fn transcript_blocks_stamp_every_fifty_seconds_and_after_silence() {
    let blocks = vec![
        TranscriptBlock {
            start_ms: 0,
            text: "opening".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 28_000,
            text: "still talking".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 52_000,
            text: "past fifty seconds".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 5_000_000,
            text: "after a long silent gap".to_owned(),
            after_silence: true,
        },
    ];
    // 28 s is inside the 50 s window (no stamp); 52 s and the silent
    // gap jump both stamp.
    assert_eq!(
        format_chunked_transcript(&blocks),
        "[00:00] opening\nstill talking\n[00:52] past fifty seconds\n[1:23:20] after a long silent gap"
    );
    // Empty blocks never contribute a line.
    assert_eq!(
        format_chunked_transcript(&[TranscriptBlock {
            start_ms: 0,
            text: "  ".to_owned(),
            after_silence: false,
        }]),
        ""
    );
}

#[test]
fn transcript_blocks_strip_repeated_seam_words() {
    // The 2 s audio overlap makes whisper repeat "release notes today"
    // at the seam: consecutive blocks (no silence between) drop the
    // repeat; a silence skip keeps both sides; a pure-repeat block is
    // skipped entirely.
    let blocks = vec![
        TranscriptBlock {
            start_ms: 0,
            text: "we will ship the release notes today".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 28_000,
            text: "Release notes, today! Kaiya owns it.".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 5_000_000,
            text: "release notes today again".to_owned(),
            after_silence: true,
        },
    ];
    assert_eq!(
        format_chunked_transcript(&blocks),
        "[00:00] we will ship the release notes today\nKaiya owns it.\n[1:23:20] release notes today again"
    );
    // The middle block is entirely seam repeat of the first, so it
    // contributes no line; the third block still continues cleanly.
    let blocks = vec![
        TranscriptBlock {
            start_ms: 0,
            text: "ship the release notes today".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 28_000,
            text: "release notes today".to_owned(),
            after_silence: false,
        },
        TranscriptBlock {
            start_ms: 56_000,
            text: "and Kaiya reviews it".to_owned(),
            after_silence: false,
        },
    ];
    assert_eq!(
        format_chunked_transcript(&blocks),
        "[00:00] ship the release notes today\n[00:56] and Kaiya reviews it"
    );
}

#[test]
fn chunk_budget_scales_and_caps() {
    assert_eq!(map_chunk_char_budget(0), 4500);
    assert_eq!(map_chunk_char_budget(4096), 4500);
    assert_eq!(map_chunk_char_budget(2048), 4500);
    assert_eq!(map_chunk_char_budget(8192), 9000);
    assert_eq!(map_chunk_char_budget(16_384), 12_000);
    assert_eq!(map_chunk_char_budget(u32::MAX), 12_000);
}

#[test]
fn chunk_split_respects_budget_and_carry() {
    let text = "First sentence here. Second sentence here. Third sentence follows.";
    let chunks = split_transcript_chunks(text, 40);
    assert!(!chunks.is_empty());
    for chunk in &chunks {
        assert!(chunk.len() <= 40, "chunk over budget: {chunk:?}");
    }
    // Every source sentence survives somewhere across the chunks.
    let joined = chunks.join(" ");
    for word in ["First", "sentence", "Third", "follows."] {
        assert!(joined.contains(word), "lost {word}");
    }
    // A long single word is cut on a char boundary, never dropped.
    let long = "x".repeat(95);
    let cut = split_transcript_chunks(&long, 40);
    assert_eq!(cut.iter().map(|c| c.len()).sum::<usize>(), 95);
    assert!(cut.iter().all(|chunk| chunk.len() <= 40));
    // Empty input yields no chunks.
    assert!(split_transcript_chunks("   ", 100).is_empty());
}

#[test]
fn map_notes_parse_and_bad_reply_is_an_error() {
    let notes = parse_meeting_map_notes(
        r#"{"summary":"Shipped phase 1.","key_points":["Ship Friday"],"open_items":[],"tasks":[{"title":"Email Sam","due_text":"Friday"}]}"#,
    )
    .expect("parse");
    assert_eq!(notes.summary, "Shipped phase 1.");
    assert_eq!(notes.key_points, vec!["Ship Friday".to_owned()]);
    assert_eq!(notes.tasks.len(), 1);
    // Legacy alias: pre-slice replies spelling the field "decisions"
    // still parse into key_points.
    let legacy = parse_meeting_map_notes(
        r#"{"summary":"Shipped phase 1.","decisions":["Ship Friday"],"open_items":[],"tasks":[]}"#,
    )
    .expect("legacy alias parse");
    assert_eq!(legacy.key_points, vec!["Ship Friday".to_owned()]);
    assert!(matches!(
        parse_meeting_map_notes("no json here"),
        Err(InferenceError::Parse(_))
    ));
}

#[test]
fn reduce_notes_accept_key_points_and_legacy_alias() {
    let notes = parse_meeting_reduce_notes(
        r#"{"title":"Standup","overview":"Short sync.","key_points":["Ship Friday"],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#,
    )
    .expect("parse");
    assert_eq!(notes.key_points, vec!["Ship Friday".to_owned()]);
    let legacy = parse_meeting_reduce_notes(
        r#"{"title":"Standup","overview":"Short sync.","key_decisions":["Ship Friday"],"highlights":[],"open_items":[],"tags":[],"tasks":[]}"#,
    )
    .expect("legacy alias parse");
    assert_eq!(legacy.key_points, vec!["Ship Friday".to_owned()]);
}

#[test]
fn map_notes_tolerate_bare_strings_and_objects() {
    // Bare string in open_items
    let notes = parse_meeting_map_notes(
        r#"{"summary":"Test","key_points":[],"open_items":"Review budget","tasks":[]}"#,
    )
    .expect("bare string parse");
    assert_eq!(notes.open_items, vec!["Review budget".to_owned()]);

    // Object items in key_points
    let notes = parse_meeting_map_notes(
        r#"{"summary":"Test","key_points":[{"text":"Ship API"},{"point":"Update docs"}],"open_items":[],"tasks":[]}"#
    )
    .expect("object items parse");
    assert_eq!(notes.key_points.len(), 2);
    assert_eq!(notes.key_points[0], "Ship API");
    assert_eq!(notes.key_points[1], "Update docs");

    // Trailing commas
    let notes = parse_meeting_map_notes(
        r#"{"summary":"Test","key_points":["A","B",],"open_items":[],"tasks":[]}"#,
    )
    .expect("trailing comma parse");
    assert_eq!(notes.key_points, vec!["A".to_owned(), "B".to_owned()]);

    // Null and empty values
    let notes =
        parse_meeting_map_notes(r#"{"summary":null,"key_points":null,"open_items":[],"tasks":[]}"#)
            .expect("null values parse");
    assert_eq!(notes.summary, "");
    assert!(notes.key_points.is_empty());
}

#[test]
fn reduce_notes_tolerate_objects_and_bare_strings() {
    // Object items in highlights
    let notes = parse_meeting_reduce_notes(
        r#"{"title":"Standup","overview":"Sync","key_points":[],"highlights":[{"summary":"Budget approved"},{"item":"API shipped"}],"open_items":[],"tags":[],"tasks":[]}"#
    )
    .expect("object highlights parse");
    assert_eq!(notes.highlights.len(), 2);
    assert_eq!(notes.highlights[0], "Budget approved");
    assert_eq!(notes.highlights[1], "API shipped");

    // Bare string in tags
    let notes = parse_meeting_reduce_notes(
        r#"{"title":"Standup","overview":"Sync","key_points":[],"highlights":[],"open_items":[],"tags":"urgent","tasks":[]}"#
    )
    .expect("bare string tags parse");
    assert_eq!(notes.tags, vec!["urgent".to_owned()]);

    // Drop "none" and "n/a" case-insensitive
    let notes = parse_meeting_reduce_notes(
        r#"{"title":"Standup","overview":"Sync","key_points":[],"highlights":[],"open_items":[],"tags":["None","N/A","valid"],"tasks":[]}"#
    )
    .expect("none/na filter parse");
    assert_eq!(notes.tags, vec!["valid".to_owned()]);
}

#[test]
fn excerpt_fallback_keeps_chunk_text() {
    let notes = chunk_excerpt_fallback("  a long rambling chunk  ");
    assert_eq!(notes.summary, "a long rambling chunk");
    assert!(notes.tasks.is_empty());
}

#[test]
fn tape_tag_survives_normalization_and_leads() {
    let tags = tape_tags(&["Meeting".to_owned(), "roadmap".to_owned()]);
    assert_eq!(tags.first().map(String::as_str), Some("tape"));
    assert!(tags.contains(&"roadmap".to_owned()));
    // The legacy spelling is dropped as a duplicate, never forced.
    assert!(!tags.iter().any(|tag| is_tape_tag(tag) && tag != "tape"));
    // The model already asked for it: no duplicate, canonical leads.
    let again = tape_tags(&["roadmap".to_owned(), "tape".to_owned()]);
    assert_eq!(again, vec!["tape".to_owned(), "roadmap".to_owned()]);
    // A legacy-only model reply normalizes to the canonical tag.
    let legacy = tape_tags(&["MEETING".to_owned(), "roadmap".to_owned()]);
    assert_eq!(legacy.first().map(String::as_str), Some("tape"));
    assert_eq!(legacy, vec!["tape".to_owned(), "roadmap".to_owned()]);
    // The Phase 1 alias behaves identically.
    assert_eq!(
        meeting_tags(&["Planning".to_owned()]),
        tape_tags(&["Planning".to_owned()])
    );
    // A full topical list is trimmed at the tail, never at the tag.
    let crowded = tape_tags(&[
        "alpha".to_owned(),
        "beta".to_owned(),
        "gamma".to_owned(),
        "delta".to_owned(),
    ]);
    assert_eq!(crowded.len(), 4);
    assert_eq!(crowded.first().map(String::as_str), Some("tape"));
    assert!(!crowded.contains(&"delta".to_owned()));
}

#[test]
fn is_tape_tag_matches_both_spellings_case_insensitively() {
    assert!(is_tape_tag("tape"));
    assert!(is_tape_tag("TAPE"));
    assert!(is_tape_tag("meeting"));
    assert!(is_tape_tag("MEETING"));
    assert!(!is_tape_tag("lecture"));
    assert!(!is_tape_tag(""));
}

#[test]
fn parse_tape_kind_covers_all_labels_and_defaults() {
    assert_eq!(parse_tape_kind("meeting"), TapeKind::Meeting);
    assert_eq!(parse_tape_kind("LECTURE"), TapeKind::Lecture);
    assert_eq!(parse_tape_kind(" interview "), TapeKind::Interview);
    assert_eq!(parse_tape_kind("general"), TapeKind::General);
    // Fail-open: anything unknown is the honest default.
    assert_eq!(parse_tape_kind("podcast"), TapeKind::General);
    assert_eq!(parse_tape_kind(""), TapeKind::General);
    assert_eq!(TapeKind::default(), TapeKind::General);
    assert_eq!(TapeKind::Lecture.as_str(), "lecture");
    assert_eq!(TapeKind::Interview.as_str(), "interview");
    assert_eq!(TapeKind::Meeting.as_str(), "meeting");
    assert_eq!(TapeKind::General.as_str(), "general");
}

#[test]
fn parse_tape_kind_accepts_bare_word_replies() {
    assert_eq!(
        parse_tape_kind_reply("interview"),
        Some(TapeKind::Interview)
    );
    assert_eq!(
        parse_tape_kind_reply("  Meeting.\n"),
        Some(TapeKind::Meeting)
    );
    assert_eq!(parse_tape_kind_reply("`lecture`"), Some(TapeKind::Lecture));
    assert_eq!(
        parse_tape_kind_reply("kind: general"),
        Some(TapeKind::General)
    );
    assert_eq!(
        parse_tape_kind_reply("kind = interview"),
        Some(TapeKind::Interview)
    );
    assert_eq!(
        parse_tape_kind_reply("```text\nlecture\n```"),
        Some(TapeKind::Lecture)
    );
    assert_eq!(
        parse_tape_kind_reply(r#"{"kind":"meeting"}"#),
        Some(TapeKind::Meeting)
    );
    assert_eq!(parse_tape_kind_reply("unknown"), None);
    assert_eq!(parse_tape_kind_reply("I think it is a meeting"), None);
}

#[test]
fn parse_meeting_reduce_notes_repairs_unquoted_tags_array() {
    let raw = "```json\n{\n  \"title\": \"weekly student success meeting\",\n  \"overview\": \"Discussed attendance.\",\n  \"key_points\": [\"Check Friday absences\"],\n  \"open_items\": [],\n  \"highlights\": [],\n  \"tags\": [\n    attendance, health, student support, family issues\n  ],\n  \"tasks\": [\n    {\n      \"title\": \"Organize a pancake breakfast\",\n      \"due_text\": \"\"\n    }\n  ]\n}\n```";
    let notes = parse_meeting_reduce_notes(raw).expect("repairs unquoted tags array");
    assert_eq!(
        notes.tags,
        vec!["attendance", "health", "student support", "family issues"]
    );
    assert_eq!(notes.tasks.len(), 1);
    assert_eq!(notes.tasks[0].title, "Organize a pancake breakfast");
    assert_eq!(notes.tasks[0].due_text, None);
}

#[test]
fn markers_are_read_from_the_body() {
    let body = "[00:12] start\nnotes\n[1:02:03] decision\nnot a marker";
    assert_eq!(
        user_body_markers(body),
        vec!["[00:12] start".to_owned(), "[1:02:03] decision".to_owned()]
    );
}

#[test]
fn summary_omits_empty_sections() {
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Meeting,
            "Overview.",
            &["Ship Friday".to_owned()],
            &[],
            &[]
        ),
        "Overview.\n\nKey decisions:\n- Ship Friday"
    );
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Lecture,
            "",
            &["Photosynthesis".to_owned()],
            &[],
            &[]
        ),
        "Key concepts:\n- Photosynthesis"
    );
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Interview,
            "",
            &["Always ship".to_owned()],
            &[],
            &[]
        ),
        "Key answers:\n- Always ship"
    );
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::General,
            "",
            &["Mixed topics".to_owned()],
            &[],
            &[]
        ),
        "Key points:\n- Mixed topics"
    );
    assert_eq!(
        assemble_meeting_summary(TapeKind::Meeting, "", &[], &[], &[]),
        ""
    );
    assert_eq!(
        assemble_meeting_summary(TapeKind::Meeting, "", &[], &["Ask legal".to_owned()], &[]),
        "Open items:\n- Ask legal"
    );
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Meeting,
            "",
            &[],
            &[],
            &["budget approved".to_owned()]
        ),
        "Highlights:\n- budget approved"
    );
}

#[test]
fn summary_cross_section_dedup() {
    // Bullet appears in both key_points and open_items: second is dropped
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Meeting,
            "",
            &["Ship API".to_owned()],
            &["Ship API".to_owned()],
            &[]
        ),
        "Key decisions:\n- Ship API"
    );

    // Bullet appears in all three sections: only first survives
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Meeting,
            "",
            &["Update docs".to_owned()],
            &["update docs".to_owned()],
            &["UPDATE DOCS".to_owned()]
        ),
        "Key decisions:\n- Update docs"
    );

    // Section entirely deduped away: header omitted
    assert_eq!(
        assemble_meeting_summary(
            TapeKind::Meeting,
            "Overview.",
            &["Budget approved".to_owned()],
            &["Budget approved".to_owned()],
            &[]
        ),
        "Overview.\n\nKey decisions:\n- Budget approved"
    );
}

#[test]
fn summary_scrubs_marked_moments_and_inline_timestamps() {
    let out = assemble_meeting_summary(
        TapeKind::Meeting,
        "Marked moments: [00:18], [00:54]. Budget passed ([00:50]).",
        &[
            "Marked moments: [00:18], [00:54]".to_owned(),
            "Ship API [00:50]".to_owned(),
            "[00:18], [00:54]".to_owned(),
        ],
        &["Check rollout [1:02:03]".to_owned()],
        &[],
    );
    assert_eq!(
        out,
        "Budget passed.\n\nKey decisions:\n- Ship API\n\nOpen items:\n- Check rollout"
    );
    assert!(!out.to_lowercase().contains("marked moments:"));
    assert!(!out.contains("[00:18]") && !out.contains("[00:50]") && !out.contains("[1:02:03]"));
}

#[test]
fn summary_suppresses_near_duplicate_bullets_across_sections() {
    let mut many_kp: Vec<String> = vec!["Finalize budget allocation with finance team".to_owned()];
    many_kp.extend((1..=9).map(|i| format!("Unique decision alpha{i} beta{i} gamma{i}")));
    let open = vec![
        "Finalize the budget allocation with finance team".to_owned(),
        "Confirm warehouse lease renewal terms".to_owned(),
        "Open item delta1".to_owned(),
        "Open item delta2".to_owned(),
        "Open item delta3".to_owned(),
        "Open item delta4".to_owned(),
        "Open item delta5".to_owned(),
    ];
    let highlights = vec![
        "Finalize budget allocation with the finance team".to_owned(),
        "Highlight epsilon1".to_owned(),
        "Highlight epsilon2".to_owned(),
        "Highlight epsilon3".to_owned(),
        "Highlight epsilon4".to_owned(),
        "Highlight epsilon5".to_owned(),
        "Highlight epsilon6".to_owned(),
    ];
    let out = assemble_meeting_summary(TapeKind::Meeting, "", &many_kp, &open, &highlights);
    assert!(out.contains("Confirm warehouse lease renewal terms"));
    assert!(!out.contains("Finalize the budget allocation"));
    assert!(!out.contains("Finalize budget allocation with the finance team"));
    let section_counts: Vec<usize> = out
        .split("\n\n")
        .map(|block| block.lines().skip(1).count())
        .collect();
    assert_eq!(section_counts, vec![8, 5, 5]);
}

#[test]
fn summary_strips_leaked_overview_field_labels() {
    let out = assemble_meeting_summary(
        TapeKind::General,
        "Short summary of the call. Tags: phone, lease Tasks: call back",
        &["Replace kitchen faucet".to_owned()],
        &[],
        &[],
    );
    assert_eq!(
        out,
        "Short summary of the call.\n\nKey points:\n- Replace kitchen faucet"
    );
}

#[test]
fn sanitize_tape_tasks_drops_marker_stamps_prose_and_hallucinated_years() {
    let transcript = "[00:44] Let us ship the update on 2027-02-06.";
    let candidates = vec![
        ExtractedTaskCandidate {
            title: "Task 1".to_owned(),
            due_text: Some("00:15".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 2".to_owned(),
            due_text: Some("[00:44]".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 3".to_owned(),
            due_text: Some("Due: 2024-01-15".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 4".to_owned(),
            due_text: Some(
                "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen"
                    .to_owned(),
            ),
        },
        ExtractedTaskCandidate {
            title: "Task 5".to_owned(),
            due_text: Some("Due: Friday".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 6".to_owned(),
            due_text: Some("2027-02-06".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 7".to_owned(),
            due_text: Some("00:44".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 8".to_owned(),
            due_text: Some("1:20".to_owned()),
        },
        ExtractedTaskCandidate {
            title: "Task 9".to_owned(),
            due_text: Some("tomorrow".to_owned()),
        },
    ];
    let out = sanitize_tape_tasks(&candidates, transcript, &[44_000, 80_000]);
    assert_eq!(out.len(), MAX_TAPE_TASKS);
    assert_eq!(out[0].due_text, None, "00:15 dropped");
    assert_eq!(out[1].due_text, None, "[00:44] dropped");
    assert_eq!(out[2].due_text, None, "hallucinated 2024 dropped");
    assert_eq!(out[3].due_text, None, "15-word prose dropped");
    assert_eq!(out[4].due_text.as_deref(), Some("Friday"));
    assert_eq!(out[5].due_text.as_deref(), Some("2027-02-06"));
    assert_eq!(out[6].due_text, None, "marker 00:44 dropped");
    assert_eq!(out[7].due_text, None, "marker 1:20 dropped");
}

#[test]
fn sanitize_tape_tasks_drops_placeholders_and_strips_owner_and_timestamps() {
    let candidates = vec![
        ExtractedTaskCandidate {
            title: "None".to_owned(),
            due_text: None,
        },
        ExtractedTaskCandidate {
            title: "N/A".to_owned(),
            due_text: None,
        },
        ExtractedTaskCandidate {
            title: "No action items.".to_owned(),
            due_text: None,
        },
        ExtractedTaskCandidate {
            title: "No tasks were assigned.".to_owned(),
            due_text: None,
        },
        ExtractedTaskCandidate {
            title: "Owner: [00:15] - Confirm timeline".to_owned(),
            due_text: None,
        },
        ExtractedTaskCandidate {
            title: "Owner: [00:44]".to_owned(),
            due_text: None,
        },
        ExtractedTaskCandidate {
            title: "Maya: lower statement timeout".to_owned(),
            due_text: Some("tomorrow".to_owned()),
        },
    ];
    let out = sanitize_tape_tasks(&candidates, "", &[]);
    let titles: Vec<&str> = out.iter().map(|t| t.title.as_str()).collect();
    assert_eq!(
        titles,
        vec!["Confirm timeline", "Maya: lower statement timeout"]
    );
}

#[test]
fn dedupe_highlights_never_prepends_raw_markers() {
    let highlights = dedupe_highlights(&[
        "Budget approved".to_owned(),
        " budget approved ".to_owned(),
        String::new(),
        "  ".to_owned(),
        "Legal signed".to_owned(),
    ]);
    assert_eq!(
        highlights,
        vec!["Budget approved".to_owned(), "Legal signed".to_owned()]
    );
    // Empty input stays empty: no fabricated marker lines.
    assert!(dedupe_highlights(&[]).is_empty());
}

#[test]
fn timestamps_parse_with_and_without_brackets() {
    assert_eq!(parse_timestamp_ms("[00:41]"), Some(41_000));
    assert_eq!(parse_timestamp_ms("00:41"), Some(41_000));
    assert_eq!(parse_timestamp_ms("[1:02:03]"), Some(3_723_000));
    assert_eq!(parse_timestamp_ms("[00:00]"), Some(0));
    assert_eq!(parse_timestamp_ms("not a stamp"), None);
    assert_eq!(parse_timestamp_ms("[BLANK_AUDIO]"), None);
    assert_eq!(parse_timestamp_ms("[12:]"), None);
    assert_eq!(parse_timestamp_ms(":41"), None);
    assert_eq!(parse_timestamp_ms("[00:41:02:03]"), None);
    assert_eq!(parse_timestamp_ms("[99999999999999999999:00]"), None);
}

#[test]
fn marker_timestamps_come_from_body_markers() {
    let body = "[00:12] kickoff\nnotes\n[1:02:03] decision\nnot a marker\n[00:12] dup";
    assert_eq!(user_marker_timestamps_ms(body), vec![12_000, 3_723_000]);
    assert!(user_marker_timestamps_ms("").is_empty());
}

#[test]
fn markers_map_to_chunks_with_tolerance_and_defaults() {
    // Single chunk: everything lands in chunk 0.
    let single = vec!["only chunk".to_owned()];
    assert_eq!(
        markers_for_chunks(&[41_000, 75_000], &single),
        vec![vec![41_000, 75_000]]
    );
    // No stamps anywhere: everything lands in chunk 0.
    let unstamped = vec!["chunk a".to_owned(), "chunk b".to_owned()];
    assert_eq!(
        markers_for_chunks(&[41_000], &unstamped),
        vec![vec![41_000], Vec::new()]
    );
    // Stamped chunks: bidirectional [-12s, +10s] window attaches seam
    // taps (01:04 late, 00:56 proactive) to both adjacent chunks while
    // mid-chunk taps stay in their single chunk.
    let chunks = vec![
        "[00:00] opening words".to_owned(),
        "[01:00] middle words".to_owned(),
        "[02:00] closing words".to_owned(),
    ];
    assert_eq!(
        markers_for_chunks(&[30_000, 56_000, 64_000, 100_000, 121_000], &chunks),
        vec![
            vec![30_000, 56_000, 64_000],
            vec![56_000, 64_000, 100_000, 121_000],
            vec![121_000],
        ]
    );
    // A marker before the first stamp defaults to chunk 0.
    assert_eq!(
        markers_for_chunks(&[1_000], &chunks),
        vec![vec![1_000], Vec::new(), Vec::new()]
    );
    // No markers: one empty entry per chunk.
    assert_eq!(
        markers_for_chunks(&[], &chunks),
        vec![Vec::<u64>::new(), Vec::<u64>::new(), Vec::<u64>::new()]
    );
}

#[test]
fn chunk_marker_header_is_exact_and_body_untouched() {
    let chunk = "the team discussed the roadmap";
    assert_eq!(
        format_chunk_with_markers(chunk, &["[00:41]".to_owned(), "[01:15]".to_owned()]),
        "Marked moments: [00:41], [01:15]\n\nthe team discussed the roadmap"
    );
    // Empty/blank markers leave the chunk byte-identical.
    assert_eq!(format_chunk_with_markers(chunk, &[]), chunk);
    assert_eq!(format_chunk_with_markers(chunk, &["  ".to_owned()]), chunk);
    // Duplicates drop, first spelling wins.
    assert_eq!(
        format_chunk_with_markers(chunk, &["[00:41]".to_owned(), "[00:41]".to_owned()]),
        "Marked moments: [00:41]\n\nthe team discussed the roadmap"
    );
}

#[test]
fn classifier_excerpt_strips_markers_and_shapes_long_text() {
    // Short text: stamps stripped, whitespace normalized, verbatim.
    assert_eq!(
        classifier_transcript_excerpt("[00:41] we shipped [1:02:03] the roadmap."),
        "we shipped the roadmap."
    );
    // Non-timestamp brackets are kept.
    assert_eq!(
        classifier_transcript_excerpt("[BLANK_AUDIO] okay"),
        "[BLANK_AUDIO] okay"
    );
    // Over budget: head + ellipsis + midpoint tail, no stamps, no
    // partial words at either cut.
    let words: Vec<String> = (0..600).map(|i| format!("word{i}")).collect();
    let transcript = format!("{} {}", words.join(" "), "[05:00] marked moment here");
    let excerpt = classifier_transcript_excerpt(&transcript);
    assert!(excerpt.contains("\n...\n"), "missing ellipsis seam");
    assert!(!excerpt.contains("[05:00]"), "stamp leaked into excerpt");
    let parts: Vec<&str> = excerpt.split("\n...\n").collect();
    assert_eq!(parts.len(), 2);
    assert_eq!(parts[0], parts[0].trim_end());
    assert!(!parts[0].ends_with('-'));
    // Every emitted fragment is a whole word (the ellipsis seam is
    // the only non-word token).
    for fragment in excerpt.split_whitespace().filter(|f| *f != "...") {
        assert!(
            words.contains(&fragment.to_owned()),
            "partial word {fragment}"
        );
    }
    // Empty transcript stays empty.
    assert!(classifier_transcript_excerpt("   ").is_empty());
}

#[test]
fn merged_notes_dedupe_and_drop_meta_tasks() {
    let notes = vec![
        MeetingMapNotes {
            summary: "Phase 1 scoped.".to_owned(),
            key_points: vec!["Ship Friday".to_owned()],
            open_items: vec!["Ask legal".to_owned()],
            tasks: vec![
                ExtractedTaskCandidate {
                    title: "Kaiya: ship Phase 1".to_owned(),
                    due_text: Some("Friday".to_owned()),
                },
                ExtractedTaskCandidate {
                    title: "save this note".to_owned(),
                    due_text: None,
                },
            ],
        },
        MeetingMapNotes {
            summary: "Phase 1 scoped.".to_owned(),
            key_points: vec!["ship friday".to_owned()],
            open_items: Vec::new(),
            tasks: vec![ExtractedTaskCandidate {
                title: "kaiya: ship phase 1".to_owned(),
                due_text: None,
            }],
        },
    ];
    let merged = merge_map_notes(&notes);
    assert_eq!(merged.overview, "Phase 1 scoped.");
    assert_eq!(merged.key_points, vec!["Ship Friday".to_owned()]);
    assert_eq!(merged.open_items, vec!["Ask legal".to_owned()]);
    // Owner prefix kept verbatim, case-duplicate dropped, meta-task gone.
    assert_eq!(merged.tasks.len(), 1);
    assert_eq!(merged.tasks[0].title, "Kaiya: ship Phase 1");
    assert_eq!(merged.tasks[0].due_text.as_deref(), Some("Friday"));
}

#[test]
fn reduce_notes_tolerate_nulls_extra_task_keys_and_string_tasks() {
    let raw = r#"{
        "title": "Clinic sync",
        "overview": null,
        "key_points": ["Move flu shots to Tuesday", null],
        "highlights": null,
        "open_items": null,
        "tags": null,
        "tasks": [
            {"title": "Refer John Smith to counselor", "owner": "Counselor", "assignee": "counselor", "priority": "high", "due": "Friday"},
            {"task": "Counselor: Follow up with clinic", "owner": "Counselor"},
            "Put up flu posters",
            {"action": "Order supplies", "due_text": "Monday"},
            {"owner": "Nobody"},
            42
        ]
    }"#;
    let parsed = parse_meeting_reduce_notes(raw).expect("tolerant reduce parse");
    assert_eq!(parsed.title, "Clinic sync");
    assert_eq!(parsed.overview, "");
    assert_eq!(parsed.key_points, vec!["Move flu shots to Tuesday"]);
    assert!(parsed.highlights.is_empty());
    assert!(parsed.open_items.is_empty());
    assert!(parsed.tags.is_empty());
    assert_eq!(
        parsed.tasks,
        vec![
            ExtractedTaskCandidate {
                title: "Counselor: Refer John Smith to counselor".to_owned(),
                due_text: Some("Friday".to_owned()),
            },
            ExtractedTaskCandidate {
                title: "Counselor: Follow up with clinic".to_owned(),
                due_text: None,
            },
            ExtractedTaskCandidate {
                title: "Put up flu posters".to_owned(),
                due_text: None,
            },
            ExtractedTaskCandidate {
                title: "Order supplies".to_owned(),
                due_text: Some("Monday".to_owned()),
            },
        ]
    );
}

#[test]
fn map_notes_tolerate_nulls_extra_task_keys_and_string_tasks() {
    let raw = r#"{
        "summary": null,
        "decisions": ["Ship Friday"],
        "open_items": null,
        "tasks": [
            {"title": "Send slides", "owner": "Alex", "priority": "low"},
            "Book room"
        ]
    }"#;
    let parsed = parse_meeting_map_notes(raw).expect("tolerant map parse");
    assert_eq!(parsed.summary, "");
    assert_eq!(parsed.key_points, vec!["Ship Friday"]);
    assert!(parsed.open_items.is_empty());
    assert_eq!(
        parsed.tasks,
        vec![
            ExtractedTaskCandidate {
                title: "Alex: Send slides".to_owned(),
                due_text: None,
            },
            ExtractedTaskCandidate {
                title: "Book room".to_owned(),
                due_text: None,
            },
        ]
    );
}

#[test]
fn wave_a_drops_placeholders_meetings_tag_dedupes_tasks_and_normalizes_title() {
    let summary = assemble_meeting_summary(
        TapeKind::Meeting,
        "Overview line.",
        &["Ship checkout config".to_owned()],
        &[
            "No open items identified.".to_owned(),
            "No other unresolved questions were raised".to_owned(),
            "None explicitly stated.".to_owned(),
        ],
        &[],
    );
    assert!(!summary.contains("Open items:"), "{summary}");

    let tags = tape_tags(&["Meetings".to_owned(), "backend".to_owned()]);
    assert_eq!(tags, vec!["tape", "backend"]);

    let deduped = sanitize_tape_tasks(
        &[
            ExtractedTaskCandidate {
                title: "Ship CI explain check".to_owned(),
                due_text: None,
            },
            ExtractedTaskCandidate {
                title: "Ship CI explain check runner".to_owned(),
                due_text: Some("next Wednesday".to_owned()),
            },
        ],
        "Ship CI explain check next Wednesday.",
        &[],
    );
    assert_eq!(deduped.len(), 1);
    assert_eq!(deduped[0].due_text.as_deref(), Some("next Wednesday"));

    assert_eq!(
        normalize_tape_title("weekly student success meeting"),
        "Weekly student success meeting"
    );
    assert_eq!(normalize_tape_title("iOS sync check"), "iOS sync check");
}

#[test]
fn dedupe_window_segments_strips_seam_words_and_preserves_timestamps() {
    use essencia_core::diarization::TimedTranscriptSegment;
    let segs = vec![
        TimedTranscriptSegment {
            start_ms: 28_000,
            end_ms: 29_500,
            text: "one two three".to_owned(),
        },
        TimedTranscriptSegment {
            start_ms: 29_500,
            end_ms: 32_000,
            text: "four five six".to_owned(),
        },
    ];
    let deduped = dedupe_window_segments("alpha one two three four", segs);
    assert_eq!(deduped.len(), 1);
    assert_eq!(deduped[0].start_ms, 29_500);
    assert_eq!(deduped[0].end_ms, 32_000);
    assert_eq!(deduped[0].text, "five six");
    assert_eq!(format_plain_timed_segments(&deduped), "[00:29] five six");
}
