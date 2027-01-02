use super::*;
use crate::domain::{CaptureKind, CaptureLink, CollectionKind, SyncStamp, TaskStatus};

fn stamp() -> SyncStamp {
    SyncStamp::legacy()
}

fn fixture_capture() -> Capture {
    let mut capture = Capture::note("Team lunch tomorrow", "Kaiya Cafe at 12:30", stamp());
    capture.kind = CaptureKind::Voice;
    capture.summary = "Lunch with the team".to_string();
    capture.transcript = Some("hello world".to_string());
    capture.tags = vec!["food".to_string(), "team".to_string()];
    capture.links = vec![CaptureLink {
        url: "https://example.com/cafe".to_string(),
        title: "Kaiya Cafe".to_string(),
        domain: "example.com".to_string(),
    }];
    capture
}

fn fixture_task(capture_id: Option<EntityId>) -> Task {
    Task {
        id: EntityId::new(),
        source_id: "local".to_string(),
        title: "Book the table".to_string(),
        due_at: None,
        due_label: "tomorrow 12:30".to_string(),
        status: TaskStatus::Upcoming,
        capture_id,
        stamp: stamp(),
    }
}

#[test]
fn media_hashes_dedupes_valid_refs_across_active_and_trashed() {
    let img = "a".repeat(64);
    let audio = "b".repeat(64);
    let mut first = fixture_capture();
    first.image_asset = Some(img.clone());
    first.audio_asset = Some(audio.clone());
    let mut second = fixture_capture();
    // Duplicate of the first capture's image: counted once.
    second.image_asset = Some(img.clone());
    // Malformed refs are dropped, never offered to the shell.
    second.audio_asset = Some("../escape".to_string());
    let mut trashed = fixture_capture();
    trashed.image_asset = Some("c".repeat(64));

    let backup = WorkspaceBackup {
        captures: vec![first, second],
        events: Vec::new(),
        tasks: Vec::new(),
        collections: Vec::new(),
        trashed_captures: vec![trashed],
        speaker_profiles: Vec::new(),
    };

    assert_eq!(backup.media_hashes(), vec![img, audio, "c".repeat(64)],);
    let rendered = backup.files().expect("render backup files");
    assert_eq!(rendered.media_hashes.len(), 3);
}

#[test]
fn sanitize_filename_slugs_titles_safely() {
    assert_eq!(sanitize_filename("Team Lunch!"), "team-lunch");
    assert_eq!(sanitize_filename("../etc/passwd"), "etc-passwd");
    assert_eq!(sanitize_filename("  --A  B-- "), "a-b");
    assert_eq!(sanitize_filename("日本語"), FALLBACK_SLUG);
    assert_eq!(sanitize_filename(""), FALLBACK_SLUG);
    assert_eq!(sanitize_filename(&"x".repeat(100)).len(), MAX_SLUG_CHARS);
}

#[test]
fn unique_slug_never_reissues_a_suffixed_slug() {
    // A title that sanitizes to an already-issued suffixed slug must
    // not collide with it, in either order.
    let mut used = HashSet::new();
    assert_eq!(unique_slug(&mut used, "foo".into()), "foo");
    assert_eq!(unique_slug(&mut used, "foo".into()), "foo-2");
    assert_eq!(unique_slug(&mut used, "foo-2".into()), "foo-2-2");

    let mut used = HashSet::new();
    assert_eq!(unique_slug(&mut used, "foo-2".into()), "foo-2");
    assert_eq!(unique_slug(&mut used, "foo".into()), "foo");
    assert_eq!(unique_slug(&mut used, "foo".into()), "foo-3");

    // Fallback slug collisions behave the same.
    let mut used = HashSet::new();
    assert_eq!(unique_slug(&mut used, FALLBACK_SLUG.into()), "capture");
    assert_eq!(unique_slug(&mut used, FALLBACK_SLUG.into()), "capture-2");
    assert_eq!(unique_slug(&mut used, "capture-2".into()), "capture-2-2");
}

#[test]
fn unique_slug_suffix_stays_within_slug_cap() {
    let base = "x".repeat(MAX_SLUG_CHARS);
    let mut used = HashSet::new();
    assert_eq!(unique_slug(&mut used, base.clone()), base);
    let second = unique_slug(&mut used, base.clone());
    assert!(second.len() <= MAX_SLUG_CHARS, "{second}");
    assert!(second.ends_with("-2"), "{second}");
    let third = unique_slug(&mut used, base);
    assert!(third.len() <= MAX_SLUG_CHARS, "{third}");
    assert_ne!(second, third);
}

#[test]
fn backup_files_paths_are_unique_under_slug_collisions() {
    let captures = ["foo", "foo", "foo-2", "foo"]
        .into_iter()
        .map(|title| Capture::note(title, "body", stamp()))
        .collect();
    let backup = WorkspaceBackup {
        captures,
        events: Vec::new(),
        tasks: Vec::new(),
        collections: Vec::new(),
        trashed_captures: Vec::new(),
        speaker_profiles: Vec::new(),
    };
    let rendered = backup.files().expect("render backup files");
    let mut paths: Vec<&str> = rendered
        .files
        .iter()
        .map(|(path, _)| path.as_str())
        .collect();
    let total = paths.len();
    paths.sort_unstable();
    paths.dedup();
    assert_eq!(paths.len(), total, "{paths:?}");
    assert_eq!(rendered.capture_count, 4);
}

#[test]
fn capture_markdown_carries_frontmatter_transcript_links_and_tasks() {
    let capture = fixture_capture();
    let task = fixture_task(Some(capture.id.clone()));
    let md = render_capture_markdown(&capture, std::slice::from_ref(&task));
    assert!(md.starts_with("---\n"), "{md}");
    assert!(md.contains("kind: voice"), "{md}");
    assert!(md.contains("title: \"Team lunch tomorrow\""), "{md}");
    assert!(md.contains("tags: [\"food\", \"team\"]"), "{md}");
    assert!(md.contains("> Lunch with the team"), "{md}");
    assert!(md.contains("## Transcript\n\nhello world"), "{md}");
    assert!(
        md.contains("- https://example.com/cafe — Kaiya Cafe (example.com)"),
        "{md}"
    );
    assert!(
        md.contains("- [upcoming] Book the table (due: tomorrow 12:30)"),
        "{md}"
    );
}

#[test]
fn capture_markdown_without_linked_tasks_says_so() {
    let capture = fixture_capture();
    let md = render_capture_markdown(&capture, &[]);
    assert!(md.contains("_No linked tasks._"), "{md}");
}

#[test]
fn tasks_markdown_lists_status_due_and_capture() {
    let capture = fixture_capture();
    let task = fixture_task(Some(capture.id.clone()));
    let md = render_tasks_markdown(&[task]);
    assert!(md.starts_with("# Tasks\n\n1 exported tasks."), "{md}");
    assert!(
        md.contains(&format!(
            "- [upcoming] Book the table — due tomorrow 12:30 (capture: {})",
            capture.id
        )),
        "{md}"
    );
}

#[test]
fn collections_markdown_derives_membership_from_captures() {
    let mut capture = fixture_capture();
    let collection = Collection {
        id: EntityId::new(),
        source_id: "local".to_string(),
        name: "Food".to_string(),
        kind: CollectionKind::Manual,
        rule: None,
        stamp: stamp(),
    };
    capture.collection_ids = vec![collection.id.clone()];
    let md = render_collections_markdown(
        std::slice::from_ref(&collection),
        std::slice::from_ref(&capture),
    );
    assert!(
        md.starts_with("# Collections\n\n1 exported collections."),
        "{md}"
    );
    assert!(md.contains("## Food (manual)"), "{md}");
    assert!(
        md.contains(&format!("- Team lunch tomorrow ({})", capture.id)),
        "{md}"
    );
}

#[test]
fn collection_markdown_renders_heading_rule_sections_and_tasks() {
    let mut capture = fixture_capture();
    capture.created_at = Some("2026-12-20T12:30:00".to_string());
    let task = fixture_task(Some(capture.id.clone()));
    let collection = Collection {
        id: EntityId::new(),
        source_id: "local".to_string(),
        name: "Food".to_string(),
        kind: CollectionKind::Smart,
        rule: Some("tag:food".to_string()),
        stamp: stamp(),
    };
    let md = render_collection_markdown(&collection, std::slice::from_ref(&capture), &[task]);
    assert!(
        md.starts_with("# Food\n\n1 item — smart: tag:food\n\n"),
        "{md}"
    );
    assert!(md.contains("## Team lunch tomorrow"), "{md}");
    assert!(md.contains("voice · 2026-12-20T12:30:00"), "{md}");
    assert!(md.contains("> Lunch with the team"), "{md}");
    assert!(md.contains("### Transcript\n\nhello world"), "{md}");
    assert!(
        md.contains("- https://example.com/cafe — Kaiya Cafe (example.com)"),
        "{md}"
    );
    assert!(
        md.contains("- [upcoming] Book the table (due: tomorrow 12:30)"),
        "{md}"
    );
}

#[test]
fn collection_markdown_empty_state_and_no_due_sentinel() {
    let collection = Collection {
        id: EntityId::new(),
        source_id: "local".to_string(),
        name: "Empty".to_string(),
        kind: CollectionKind::Manual,
        rule: None,
        stamp: stamp(),
    };
    let md = render_collection_markdown(&collection, &[], &[]);
    assert!(md.starts_with("# Empty\n\n0 items\n\n"), "{md}");
    assert!(md.contains("_No members._"), "{md}");

    let mut capture = fixture_capture();
    capture.summary = String::new();
    capture.body = String::new();
    capture.transcript = None;
    capture.links = Vec::new();
    let mut task = fixture_task(Some(capture.id.clone()));
    task.due_label = "No due date".to_string();
    let md = render_collection_markdown(
        &collection,
        std::slice::from_ref(&capture),
        std::slice::from_ref(&task),
    );
    assert!(md.contains("- [upcoming] Book the table\n"), "{md}");
    assert!(!md.contains("(due:"), "{md}");
    // A blank label renders no suffix either.
    task.due_label = "  ".to_string();
    let md = render_collection_markdown(
        &collection,
        std::slice::from_ref(&capture),
        std::slice::from_ref(&task),
    );
    assert!(!md.contains("(due:"), "{md}");
}

#[test]
fn backup_files_layout_and_slug_collisions() {
    let mut first = fixture_capture();
    first.title = "Same Name".to_string();
    let mut second = fixture_capture();
    second.title = "Same Name!".to_string();
    let backup = WorkspaceBackup {
        captures: vec![first, second],
        events: Vec::new(),
        tasks: Vec::new(),
        collections: Vec::new(),
        trashed_captures: Vec::new(),
        speaker_profiles: Vec::new(),
    };
    let files = backup.files().expect("render backup files");
    let paths: Vec<&str> = files.files.iter().map(|(p, _)| p.as_str()).collect();
    assert_eq!(
        paths,
        [
            BACKUP_JSON_FILENAME,
            TASKS_FILENAME,
            COLLECTIONS_FILENAME,
            "captures/same-name.md",
            "captures/same-name-2.md",
        ]
    );
    assert_eq!(files.capture_count, 2);
    assert_eq!(files.event_count, 0);
}

#[test]
fn backup_json_round_trips_through_snapshot_envelope() {
    let backup = WorkspaceBackup {
        captures: vec![fixture_capture()],
        events: Vec::new(),
        tasks: vec![fixture_task(None)],
        collections: Vec::new(),
        trashed_captures: Vec::new(),
        speaker_profiles: Vec::new(),
    };
    let json = backup.to_json().expect("serialize backup");
    assert!(json.contains("\"version\": 1"), "{json}");
    let restored = BackupSnapshot::from_json(&json).expect("parse backup");
    assert_eq!(restored.version, BACKUP_SNAPSHOT_VERSION);
    assert_eq!(restored.data, backup);
}

#[test]
fn desktop_workspace_snapshot_parses_and_normalizes() {
    let hash = "9fe7d1add97cbf8fddb4c58585678837ec17e45c965e3f2a16d7b9dccc51f097";
    let desktop_json = format!(
        r#"{{
          "version": 1,
          "data": {{
            "captures": [
              {{
                "id": "3fa14600-341d-40c6-8908-a66c0cffcc21",
                "kind": "Note",
                "title": "Pay electricity bill",
                "summary": "Pay bill by tomorrow",
                "body": "Pay electricity bill by tomorrow 5pm",
                "audio_duration": null,
                "image_caption": null,
                "image_asset": null,
                "audio_path": null,
                "transcript": null,
                "ai_status": "completed",
                "ai_discarded_image": false,
                "tags": ["bills"],
                "links": [],
                "collection_ids": [],
                "related_ids": [],
                "created_label": "just now",
                "created_at": "2026-12-26T13:06:53",
                "deleted_at": null
              }},
              {{
                "id": "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee",
                "kind": "Screenshot",
                "title": "Coffee receipt",
                "summary": "Total $14.25",
                "body": "Save receipt",
                "image_caption": "Receipt",
                "image_asset": "/tmp/essencia-qa/blobs/{hash}",
                "audio_path": "/tmp/essencia-qa/blobs/{hash}",
                "ai_status": "completed",
                "ai_discarded_image": false,
                "tags": ["coffee"],
                "links": [],
                "collection_ids": ["ee96c0b6-a48e-4752-b02d-78125a9c988e"],
                "deleted_at": "2026-12-26T13:10:00"
              }}
            ],
            "events": [],
            "tasks": [
              {{
                "id": "13e15239-702d-40a4-bcbc-3eb01b7f6fd8",
                "title": "Pay electricity bill",
                "due_label": "Tomorrow 17:00",
                "status": "Upcoming",
                "capture_id": "3fa14600-341d-40c6-8908-a66c0cffcc21",
                "priority": null,
                "updated_at": null,
                "due_at": "2026-12-27T17:00:00"
              }}
            ],
            "collections": [
              {{
                "id": "ee96c0b6-a48e-4752-b02d-78125a9c988e",
                "name": "December Finance",
                "smart": false,
                "rule": null,
                "capture_ids": [
                  "3fa14600-341d-40c6-8908-a66c0cffcc21",
                  "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee"
                ]
              }},
              {{
                "id": "00000000-0000-7000-8000-000000000001",
                "name": "Auto",
                "smart": true,
                "rule": "tag:coffee",
                "capture_ids": []
              }}
            ],
            "clipboard": null,
            "trashed_captures": [
              {{
                "id": "00000000-0000-7000-8000-000000000002",
                "kind": "Voice",
                "title": "Old memo",
                "body": "",
                "audio_path": "/tmp/essencia-qa/blobs/{hash}",
                "created_at": "2026-12-25T10:00:00",
                "deleted_at": null
              }}
            ],
            "preferences": {{ "theme": "light" }}
          }}
        }}"#
    );

    let parsed = BackupSnapshot::from_json(&desktop_json).expect("parse desktop backup");
    parsed.data.validate_ids().expect("valid ids");
    assert_eq!(parsed.version, BACKUP_SNAPSHOT_VERSION);
    assert_eq!(parsed.data.captures.len(), 2);
    assert_eq!(parsed.data.captures[0].kind, CaptureKind::Note);
    assert_eq!(parsed.data.captures[0].source_id, "local");
    assert_eq!(parsed.data.captures[0].stamp, SyncStamp::legacy());
    assert_eq!(parsed.data.captures[0].ai_stamp, AiStamp::legacy());
    assert_eq!(
        parsed.data.captures[0].collection_ids,
        vec![EntityId::parse("ee96c0b6-a48e-4752-b02d-78125a9c988e").unwrap()]
    );
    assert_eq!(parsed.data.captures[1].kind, CaptureKind::Screenshot);
    assert_eq!(parsed.data.captures[1].image_asset.as_deref(), Some(hash));
    assert_eq!(parsed.data.captures[1].audio_asset.as_deref(), Some(hash));
    assert_eq!(
        parsed.data.captures[1].trashed_at.as_deref(),
        Some("2026-12-26T13:10:00")
    );
    assert_eq!(parsed.data.captures[1].collection_ids.len(), 1);
    assert_eq!(parsed.data.captures[1].audio_path, None);
    assert_eq!(parsed.data.trashed_captures.len(), 1);
    assert_eq!(parsed.data.trashed_captures[0].kind, CaptureKind::Voice);
    assert_eq!(
        parsed.data.trashed_captures[0].audio_asset.as_deref(),
        Some(hash)
    );
    assert_eq!(parsed.data.trashed_captures[0].audio_path, None);
    assert_eq!(
        parsed.data.trashed_captures[0].trashed_at.as_deref(),
        Some("2026-12-25T10:00:00")
    );
    assert_eq!(parsed.data.tasks[0].status, TaskStatus::Upcoming);
    assert_eq!(parsed.data.collections[0].kind, CollectionKind::Manual);
    assert_eq!(parsed.data.collections[1].kind, CollectionKind::Smart);
    assert_eq!(parsed.data.media_hashes(), vec![hash.to_string()]);
}

#[cfg(feature = "store")]
#[test]
fn desktop_snapshot_imports_idempotently_through_engine() {
    let mut db = crate::store::Database::open_in_memory().expect("open memory db");
    let device = crate::ids::DeviceId::parse("0123456789abcdef").unwrap();
    let vault = crate::crypto::VaultKey::from_bytes([7u8; 32]);
    let mut engine = crate::engine::SyncEngine::load(&mut db, device, vault).expect("load engine");
    let hash = "9fe7d1add97cbf8fddb4c58585678837ec17e45c965e3f2a16d7b9dccc51f097";
    let json = format!(
        r#"{{
          "version": 1,
          "data": {{
            "captures": [{{
              "id": "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee",
              "kind": "Screenshot",
              "title": "Receipt",
              "summary": "Total $14.25",
              "body": "Coffee",
              "image_asset": "/tmp/host/blobs/{hash}",
              "ai_status": "completed",
              "tags": ["coffee"],
              "collection_ids": ["ee96c0b6-a48e-4752-b02d-78125a9c988e"],
              "deleted_at": null
            }}],
            "events": [],
            "tasks": [{{
              "id": "13e15239-702d-40a4-bcbc-3eb01b7f6fd8",
              "title": "Pay bill",
              "due_label": "Tomorrow 17:00",
              "status": "Upcoming",
              "capture_id": "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee",
              "due_at": "2026-12-27T17:00:00"
            }}],
            "collections": [{{
              "id": "ee96c0b6-a48e-4752-b02d-78125a9c988e",
              "name": "December Finance",
              "smart": false,
              "rule": null,
              "capture_ids": ["9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee"]
            }}],
            "trashed_captures": []
          }}
        }}"#
    );
    let snapshot = BackupSnapshot::from_json(&json).expect("parse desktop json");
    snapshot.data.validate_ids().expect("valid ids");
    let first = engine
        .import_backup(&mut db, &snapshot)
        .expect("first import");
    assert_eq!(first.captures, 1);
    assert_eq!(first.tasks, 1);
    assert_eq!(first.collections, 1);
    let second = engine
        .import_backup(&mut db, &snapshot)
        .expect("second import");
    assert_eq!(second.captures, 0);
    assert_eq!(second.tasks, 0);
    assert_eq!(second.collections, 0);
}

#[test]
fn desktop_snapshot_rejects_invalid_json_and_unknown_enum() {
    assert!(BackupSnapshot::from_json(r#"{"foo":"bar"}"#).is_err());
    assert!(BackupSnapshot::from_json(r#"{"version":1,"data":{}}"#).is_err());
    let bad_kind = r#"{"version":1,"data":{"captures":[{"id":"3fa14600-341d-40c6-8908-a66c0cffcc21","kind":"Hologram"}]}}"#;
    assert!(BackupSnapshot::from_json(bad_kind).is_err());
    let bad_status = r#"{"version":1,"data":{"captures":[],"tasks":[{"id":"13e15239-702d-40a4-bcbc-3eb01b7f6fd8","title":"X","status":"Someday"}]}}"#;
    assert!(BackupSnapshot::from_json(bad_status).is_err());
}

#[test]
fn from_json_rejects_unsupported_backup_version() {
    // Mobile shape: a valid v1 snapshot bumped to a future version
    // must be rejected by the core, not by each shell.
    let json = WorkspaceBackup::default().to_json().expect("render v1");
    assert!(BackupSnapshot::from_json(&json).is_ok());
    for version in [0, BACKUP_SNAPSHOT_VERSION + 1, 999] {
        let bumped = json.replacen(
            &format!("\"version\": {BACKUP_SNAPSHOT_VERSION}"),
            &format!("\"version\": {version}"),
            1,
        );
        let err = BackupSnapshot::from_json(&bumped).expect_err("unsupported version");
        assert!(
            err.to_string().contains("unsupported backup version"),
            "version {version}: {err}"
        );
    }
    // Desktop shape: same gate after the adapter conversion.
    let desktop = r#"{"version":2,"data":{"captures":[],"events":[],"tasks":[],"collections":[],"trashed_captures":[]}}"#;
    let err = BackupSnapshot::from_json(desktop).expect_err("desktop v2");
    assert!(err.to_string().contains("unsupported backup version"));
}

#[cfg(feature = "store")]
#[test]
fn engine_import_backup_rejects_unsupported_version() {
    // A directly-constructed snapshot bypasses `from_json`; the
    // engine gate must still refuse it before applying anything.
    let mut db = crate::store::Database::open_in_memory().expect("open memory db");
    let device = crate::ids::DeviceId::parse("0123456789abcdef").unwrap();
    let vault = crate::crypto::VaultKey::from_bytes([7u8; 32]);
    let mut engine = crate::engine::SyncEngine::load(&mut db, device, vault).expect("load engine");
    let snapshot = BackupSnapshot {
        version: BACKUP_SNAPSHOT_VERSION + 1,
        data: WorkspaceBackup::default(),
    };
    let err = engine
        .import_backup(&mut db, &snapshot)
        .expect_err("unsupported version");
    assert!(matches!(
        err,
        crate::engine::EngineError::UnsupportedBackupVersion(v)
            if v == BACKUP_SNAPSHOT_VERSION + 1
    ));
}

#[cfg(feature = "store")]
fn sample_embedding_bytes(seed: f32) -> Vec<u8> {
    let raw: Vec<f32> = (0..crate::diarization::EMBEDDING_DIM)
        .map(|i| ((i as f32 + seed) * 0.01).sin() + 0.05)
        .collect();
    let norm = crate::diarization::l2_normalize(&raw).expect("non-zero embedding");
    crate::diarization::encode_embedding(&norm).expect("encode embedding")
}

#[cfg(feature = "store")]
fn sample_speaker_profile(
    id: EntityId,
    name: &str,
    is_self: bool,
    seed: f32,
    hlc: Hlc,
    device: DeviceId,
) -> SyncedSpeakerProfile {
    let bytes = sample_embedding_bytes(seed);
    SyncedSpeakerProfile {
        id,
        display_name: name.to_string(),
        is_self,
        embedding_b64: SyncedSpeakerProfile::encode_embedding_b64(&bytes),
        sample_count: 3,
        updated_at: "2027-01-02T10:00:00".to_string(),
        stamp: SyncStamp {
            hlc,
            device,
            deleted: false,
        },
    }
}

#[cfg(feature = "store")]
#[test]
fn voice_id_and_tape_segments_round_trip_and_preserve_fks() {
    let device = DeviceId::parse("0123456789abcdef").unwrap();
    let vault = crate::crypto::VaultKey::from_bytes([9u8; 32]);
    let self_id = EntityId::new();
    let alice_id = EntityId::new();
    let self_profile = sample_speaker_profile(
        self_id.clone(),
        "You",
        true,
        1.0,
        Hlc {
            wall_ms: 1_700_000_000_000,
            counter: 1,
        },
        device.clone(),
    );
    let alice_profile = sample_speaker_profile(
        alice_id.clone(),
        "Alice",
        false,
        2.0,
        Hlc {
            wall_ms: 1_700_000_000_000,
            counter: 2,
        },
        device.clone(),
    );
    let mut tape = fixture_capture();
    tape.tags = vec!["tape".to_string()];
    tape.transcript = Some("[00:00] Alice: Hello there.".to_string());
    tape.stamp = SyncStamp {
        hlc: Hlc {
            wall_ms: 1_700_000_000_000,
            counter: 3,
        },
        device: device.clone(),
        deleted: false,
    };
    tape.ai_stamp = AiStamp {
        hlc: Hlc {
            wall_ms: 1_700_000_000_000,
            counter: 4,
        },
        device: device.clone(),
    };
    tape.tape_segments = Some(vec![AttributedSegment {
        seq: 0,
        start_ms: 0,
        end_ms: 2_500,
        cluster_id: 0,
        speaker_profile_id: Some(alice_id.to_string()),
        speaker_label: "Alice".to_string(),
        text: "Hello there.".to_string(),
    }]);

    let backup = WorkspaceBackup {
        captures: vec![tape.clone()],
        events: Vec::new(),
        tasks: Vec::new(),
        collections: Vec::new(),
        trashed_captures: Vec::new(),
        speaker_profiles: vec![self_profile.clone(), alice_profile.clone()],
    };
    let rendered = backup.files().expect("render backup");
    assert_eq!(rendered.speaker_profile_count, 2);
    let md = rendered
        .files
        .iter()
        .find(|(p, _)| p.starts_with("captures/"))
        .map(|(_, c)| c.as_str())
        .expect("capture markdown");
    assert!(md.contains("## Transcript"), "{md}");
    assert!(!md.contains(&alice_profile.embedding_b64), "{md}");
    assert!(!md.contains("speaker_profile_id"), "{md}");
    assert!(!md.contains("cluster_id"), "{md}");

    let json = rendered
        .files
        .iter()
        .find(|(p, _)| p == BACKUP_JSON_FILENAME)
        .map(|(_, c)| c.as_str())
        .expect("backup.json");
    let snapshot = BackupSnapshot::from_json(json).expect("parse backup");
    snapshot.data.validate_ids().expect("validate backup");

    let mut db = crate::store::Database::open_in_memory().expect("open memory db");
    let target_device = DeviceId::parse("fedcba9876543210").unwrap();
    let mut engine =
        crate::engine::SyncEngine::load(&mut db, target_device, vault).expect("load engine");
    let first = engine
        .import_backup(&mut db, &snapshot)
        .expect("first import");
    assert_eq!(first.speaker_profiles, 2);
    assert_eq!(first.captures, 1);

    let profiles = db.list_speaker_profiles().expect("list profiles");
    assert_eq!(profiles.len(), 2);
    let restored_self = profiles.iter().find(|p| p.id == self_id.as_str()).unwrap();
    assert!(restored_self.is_self);
    assert_eq!(restored_self.sample_count, 3);
    assert_eq!(restored_self.embedding_blob, sample_embedding_bytes(1.0));
    let restored_alice = profiles.iter().find(|p| p.id == alice_id.as_str()).unwrap();
    assert!(!restored_alice.is_self);
    assert_eq!(restored_alice.display_name, "Alice");
    assert_eq!(restored_alice.embedding_blob, sample_embedding_bytes(2.0));

    let restored_cap = db.list_captures(10).expect("list captures");
    let segs = restored_cap[0]
        .tape_segments
        .as_ref()
        .expect("tape segments restored");
    assert_eq!(segs.len(), 1);
    assert_eq!(
        segs[0].speaker_profile_id.as_deref(),
        Some(alice_id.as_str())
    );

    let second = engine.import_backup(&mut db, &snapshot).expect("re-import");
    assert_eq!(second.speaker_profiles, 0);
    assert_eq!(second.captures, 0);
}

#[cfg(feature = "store")]
#[test]
fn desktop_speaker_profile_blob_and_b64_import_and_reject_corrupt_embedding() {
    let profile_id = EntityId::new();
    let b64_id = EntityId::new();
    let cap_id = EntityId::new();
    let raw_bytes = sample_embedding_bytes(3.0);
    let b64_bytes = sample_embedding_bytes(4.0);
    let b64 = SyncedSpeakerProfile::encode_embedding_b64(&b64_bytes);
    let raw_array = raw_bytes
        .iter()
        .map(u8::to_string)
        .collect::<Vec<_>>()
        .join(",");
    let json = format!(
        r#"{{
          "version": 1,
          "data": {{
            "captures": [{{
              "id": "{cap_id}",
              "kind": "Voice",
              "title": "Standup",
              "body": "",
              "tags": ["tape"],
              "tape_segments": [{{
                "seq": 0,
                "start_ms": 0,
                "end_ms": 1500,
                "cluster_id": 0,
                "speaker_profile_id": "{profile_id}",
                "speaker_label": "Sam",
                "text": "Morning."
              }}]
            }}],
            "events": [],
            "tasks": [],
            "collections": [],
            "trashed_captures": [],
            "speaker_profiles": [
              {{
                "id": "{profile_id}",
                "display_name": "Sam",
                "is_self": false,
                "embedding_blob": [{raw_array}],
                "sample_count": 2,
                "hlc": "",
                "device_id": "",
                "deleted": false,
                "updated_at": "2027-01-02T09:00:00"
              }},
              {{
                "id": "{b64_id}",
                "display_name": "You",
                "is_self": true,
                "embedding_b64": "{b64}",
                "sample_count": 4,
                "hlc": "",
                "device_id": "",
                "deleted": false,
                "updated_at": "2027-01-02T09:01:00"
              }}
            ]
          }}
        }}"#
    );
    let snapshot = BackupSnapshot::from_json(&json).expect("parse desktop voice backup");
    snapshot.data.validate_ids().expect("valid voice backup");
    let mut db = crate::store::Database::open_in_memory().expect("open memory db");
    let vault = crate::crypto::VaultKey::from_bytes([5u8; 32]);
    let mut engine = crate::engine::SyncEngine::load(
        &mut db,
        DeviceId::parse("0123456789abcdef").unwrap(),
        vault,
    )
    .expect("load engine");
    let outcome = engine.import_backup(&mut db, &snapshot).expect("import");
    assert_eq!(outcome.speaker_profiles, 2);
    assert_eq!(outcome.captures, 1);
    let restored = db.list_captures(10).unwrap();
    assert_eq!(
        restored[0].tape_segments.as_ref().unwrap()[0]
            .speaker_profile_id
            .as_deref(),
        Some(profile_id.as_str())
    );

    // Corrupt embedding (wrong length) must fail before any write.
    let bad_id = EntityId::new();
    let bad_json = format!(
        r#"{{
          "version": 1,
          "data": {{
            "captures": [],
            "events": [],
            "tasks": [],
            "collections": [],
            "trashed_captures": [],
            "speaker_profiles": [{{
              "id": "{bad_id}",
              "display_name": "Bad",
              "is_self": false,
              "embedding_blob": [1, 2, 3],
              "sample_count": 1
            }}]
          }}
        }}"#
    );
    let bad_snapshot = BackupSnapshot::from_json(&bad_json).expect("parse shape");
    assert!(bad_snapshot.data.validate_ids().is_err());

    // Non-finite float embedding must also fail validation.
    let mut nan_bytes = vec![0u8; crate::diarization::EMBEDDING_BYTES];
    nan_bytes[0..4].copy_from_slice(&f32::NAN.to_le_bytes());
    let nan_b64 = SyncedSpeakerProfile::encode_embedding_b64(&nan_bytes);
    let nan_json = format!(
        r#"{{
          "version": 1,
          "data": {{
            "captures": [],
            "events": [],
            "tasks": [],
            "collections": [],
            "trashed_captures": [],
            "speaker_profiles": [{{
              "id": "{bad_id}",
              "display_name": "NaN",
              "is_self": false,
              "embedding_b64": "{nan_b64}",
              "sample_count": 1
            }}]
          }}
        }}"#
    );
    let nan_snapshot = BackupSnapshot::from_json(&nan_json).expect("parse nan shape");
    assert!(nan_snapshot.data.validate_ids().is_err());
}

#[cfg(feature = "store")]
#[test]
fn legacy_backup_without_segments_preserves_local_tape_segments() {
    let mut db = crate::store::Database::open_in_memory().expect("open memory db");
    let device = DeviceId::parse("0123456789abcdef").unwrap();
    let vault = crate::crypto::VaultKey::from_bytes([3u8; 32]);
    let mut engine = crate::engine::SyncEngine::load(&mut db, device, vault).expect("load engine");

    let mut tape = fixture_capture();
    tape.tags = vec!["tape".to_string()];
    tape.transcript = Some("[00:00] Speaker 1: Keep me.".to_string());
    engine.save_capture(&mut db, &mut tape).expect("save tape");
    let segs = vec![AttributedSegment {
        seq: 0,
        start_ms: 0,
        end_ms: 1_000,
        cluster_id: 0,
        speaker_profile_id: None,
        speaker_label: "Speaker 1".to_string(),
        text: "Keep me.".to_string(),
    }];
    engine
        .replace_tape_segments_synced(&mut db, &tape.id, &segs)
        .expect("store segments");
    let stored_before = db.list_captures(10).unwrap();
    assert_eq!(stored_before[0].tape_segments.as_ref(), Some(&segs));

    // Legacy backup omits `speaker_profiles` and `tape_segments` while carrying
    // a newer winning AI stamp.
    let newer_ai_wall = stored_before[0].ai_stamp.hlc.wall_ms + 1_000;
    let legacy_json = format!(
        r#"{{
          "version": 1,
          "data": {{
            "captures": [{{
              "id": "{id}",
              "source_id": "local",
              "kind": "voice",
              "title": "Team lunch tomorrow",
              "summary": "Newer summary",
              "body": "Kaiya Cafe at 12:30",
              "ai_status": "completed",
              "ai_discarded_image": false,
              "tags": ["tape"],
              "links": [],
              "collection_ids": [],
              "ai_stamp": {{
                "hlc": {{ "wall_ms": {newer_ai_wall}, "counter": 1 }},
                "device": "fedcba9876543210"
              }},
              "stamp": {{
                "hlc": {{ "wall_ms": {newer_ai_wall}, "counter": 0 }},
                "device": "fedcba9876543210",
                "deleted": false
              }}
            }}],
            "events": [],
            "tasks": [],
            "collections": []
          }}
        }}"#,
        id = tape.id
    );
    let snapshot = BackupSnapshot::from_json(&legacy_json).expect("parse legacy backup");
    snapshot.data.validate_ids().expect("valid legacy backup");
    let outcome = engine.import_backup(&mut db, &snapshot).expect("import");
    assert_eq!(outcome.captures, 1);
    let stored_after = db.list_captures(10).unwrap();
    assert_eq!(stored_after[0].summary, "Newer summary");
    assert_eq!(
        stored_after[0].tape_segments.as_ref(),
        Some(&segs),
        "legacy backup must not wipe local tape_segments"
    );
}
