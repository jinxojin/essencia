use std::sync::Arc;

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::ids::EntityId;

use super::*;

/// ADR-0038: typed text and recorded audio attach to an existing
/// (screenshot) capture through the new FFI setters.
#[test]
fn ffi_set_capture_text_and_attach_audio() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let handle = CoreHandle::open_in_memory(device.device_id.clone(), vault.clone()).unwrap();
    let saved = handle
        .save_note("Screenshot".to_string(), String::new(), None)
        .unwrap();

    let updated = handle
        .set_capture_text(
            saved.id.clone(),
            "Team lunch".to_string(),
            "Kaiya Cafe at 12:30".to_string(),
        )
        .unwrap();
    assert_eq!(updated.title, "Team lunch");
    assert_eq!(updated.body, "Kaiya Cafe at 12:30");

    // Blank title keeps the existing one.
    let updated = handle
        .set_capture_text(saved.id.clone(), String::new(), "more detail".to_string())
        .unwrap();
    assert_eq!(updated.title, "Team lunch");
    assert_eq!(updated.body, "more detail");

    let attached = handle
        .attach_audio_to_capture(
            saved.id.clone(),
            "/tmp/voice-1.wav".to_string(),
            90_000,
            String::new(),
        )
        .unwrap();
    assert_eq!(attached.audio_path.as_deref(), Some("/tmp/voice-1.wav"));
    assert_eq!(attached.audio_duration.as_deref(), Some("01:30"));

    // Unknown ids fail honestly rather than fabricating a capture.
    let missing = EntityId::new().to_string();
    assert!(
        handle
            .set_capture_text(missing.clone(), "x".to_string(), "y".to_string())
            .is_err()
    );
    assert!(
        handle
            .attach_audio_to_capture(missing, "/tmp/v.wav".to_string(), 1, String::new())
            .is_err()
    );
}

/// ADR-0049: replacing a capture's image swaps the blob, removes
/// the unreferenced old blob file, and keeps a shared blob.
#[test]
fn ffi_replace_capture_image_swaps_blob_and_collects_stale() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let handle = CoreHandle::open_in_memory(device.device_id.clone(), vault.clone()).unwrap();
    let dir = std::env::temp_dir().join(format!(
        "essencia-replace-image-test-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    let blobs = dir.join("blobs");
    let full = dir.join("full.jpg");
    let cropped = dir.join("cropped.jpg");
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(&full, b"full-frame-bytes").unwrap();
    std::fs::write(&cropped, b"cropped-bytes").unwrap();

    let saved = handle
        .save_image_capture(
            full.to_string_lossy().into_owned(),
            "Screenshot".to_string(),
            blobs.to_string_lossy().into_owned(),
        )
        .unwrap();
    let old_hash = saved.image_asset.clone().expect("asset after save");
    let shared = handle
        .save_image_capture(
            full.to_string_lossy().into_owned(),
            "Screenshot again".to_string(),
            blobs.to_string_lossy().into_owned(),
        )
        .unwrap();
    assert_eq!(shared.image_asset.as_deref(), Some(old_hash.as_str()));

    let replaced = handle
        .replace_capture_image(
            saved.id.clone(),
            cropped.to_string_lossy().into_owned(),
            blobs.to_string_lossy().into_owned(),
        )
        .unwrap();
    let new_hash = replaced.image_asset.clone().expect("asset after replace");
    assert_ne!(new_hash, old_hash);
    assert!(blobs.join(&new_hash).is_file());
    // Still referenced by the second capture: old blob survives.
    assert!(blobs.join(&old_hash).is_file());

    // Replacing the last reference collects the old blob.
    let _ = handle
        .replace_capture_image(
            shared.id.clone(),
            cropped.to_string_lossy().into_owned(),
            blobs.to_string_lossy().into_owned(),
        )
        .unwrap();
    assert!(!blobs.join(&old_hash).exists());

    // Unknown id and missing file fail honestly.
    let missing = EntityId::new().to_string();
    assert!(
        handle
            .replace_capture_image(
                missing,
                cropped.to_string_lossy().into_owned(),
                blobs.to_string_lossy().into_owned(),
            )
            .is_err()
    );
    assert!(
        handle
            .replace_capture_image(
                saved.id.clone(),
                dir.join("does-not-exist.jpg")
                    .to_string_lossy()
                    .into_owned(),
                blobs.to_string_lossy().into_owned(),
            )
            .is_err()
    );
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn ffi_pairing_flow_round_trips() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let code = encode_pairing_payload(
        "Pixel 8".to_string(),
        device.device_id.clone(),
        device.secret_key_base64.clone(),
        vault.clone(),
        Some("node-id".to_string()),
        None,
    )
    .unwrap();

    let decoded = decode_pairing_payload(code).unwrap();
    assert_eq!(decoded.label, "Pixel 8");
    assert_eq!(decoded.device_id, device.device_id);
    assert_eq!(decoded.public_key_base64, device.public_key_base64);
    assert_eq!(decoded.vault_key_base64, vault);
    assert_eq!(decoded.fingerprint.len(), 9);
}

#[test]
fn ffi_rejects_bad_codes_and_secrets() {
    assert!(decode_pairing_payload("nope".to_string()).is_err());
    let device = generate_device_identity();
    assert!(
        encode_pairing_payload(
            "x".to_string(),
            device.device_id,
            URL_SAFE_NO_PAD.encode([0u8; 8]),
            generate_vault_key(),
            None,
            None,
        )
        .is_err()
    );
}

#[test]
fn ffi_blob_hash_matches_core() {
    assert_eq!(
        blob_hash(b"hello".to_vec()),
        crate::crypto::content_hash(b"hello")
    );
}

#[test]
fn ffi_blob_hash_file_streams_and_matches_core() {
    let path = std::env::temp_dir().join(format!(
        "essencia-blob-hash-file-test-{}",
        std::process::id()
    ));
    std::fs::write(&path, b"hello").unwrap();
    let streamed = blob_hash_file(path.to_string_lossy().into_owned()).unwrap();
    let _ = std::fs::remove_file(&path);
    assert_eq!(streamed, crate::crypto::content_hash(b"hello"));
    // Missing file is a secret-free error, never a panic.
    assert!(blob_hash_file("/nonexistent/essencia-blob".to_string()).is_err());
}

#[test]
fn ffi_render_capture_markdown_matches_backup_file() {
    let (handle, _device_id, _vault) = handle();
    let saved = handle
        .save_note("Team lunch".to_string(), "Kaiya Cafe".to_string(), None)
        .unwrap();
    let markdown = handle.render_capture_markdown(saved.id.clone()).unwrap();
    assert!(markdown.contains("kind: note"), "{markdown}");
    assert!(markdown.contains("# Team lunch"), "{markdown}");
    assert!(markdown.contains("Kaiya Cafe"), "{markdown}");
    assert!(handle.render_capture_markdown("nope".to_string()).is_err());
}

#[test]
fn ffi_render_collection_markdown_manual_excludes_trashed_and_links_tasks() {
    let (handle, _device_id, _vault) = handle();
    let collection = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Trip".into(),
            kind: "manual".into(),
            rule: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let keep = handle
        .save_note("Oslo plans".to_string(), "hotel booked".to_string(), None)
        .unwrap();
    let gone = handle
        .save_note("Rome plans".to_string(), String::new(), None)
        .unwrap();
    handle
        .set_capture_collections(keep.id.clone(), vec![collection.id.clone()])
        .unwrap();
    handle
        .set_capture_collections(gone.id.clone(), vec![collection.id.clone()])
        .unwrap();
    handle.delete_capture(gone.id.clone()).unwrap();
    handle
        .save_task(TaskFfi {
            id: String::new(),
            source_id: "local".into(),
            title: "Buy tickets".to_string(),
            due_at: None,
            due_label: "No due date".to_string(),
            status: "upcoming".to_string(),
            capture_id: Some(keep.id.clone()),
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();

    let markdown = handle
        .render_collection_markdown(collection.id.clone())
        .unwrap();
    assert!(markdown.starts_with("# Trip\n\n1 item\n\n"), "{markdown}");
    assert!(markdown.contains("Oslo plans"), "{markdown}");
    // Trashed members never join the share.
    assert!(!markdown.contains("Rome plans"), "{markdown}");
    // Linked tasks join their capture's section; the "No due date"
    // sentinel renders no due suffix.
    assert!(markdown.contains("Buy tickets"), "{markdown}");
    assert!(!markdown.contains("(due:"), "{markdown}");
    // Unknown and tombstoned collections reject.
    assert!(
        handle
            .render_collection_markdown("nope".to_string())
            .is_err()
    );
    handle.delete_collection(collection.id.clone()).unwrap();
    assert!(
        handle
            .render_collection_markdown(collection.id.clone())
            .is_err()
    );
}

#[test]
fn ffi_render_collection_markdown_smart_rule_resolves_members() {
    let (handle, _device_id, _vault) = handle();
    let collection = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Voice".into(),
            kind: "smart".into(),
            rule: Some("voice".into()),
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let voice = handle
        .save_voice_note(
            "Spoken idea".into(),
            "/data/audio/voice-2.wav".into(),
            42_000,
            String::new(),
        )
        .unwrap();
    let typed = handle
        .save_note("Written idea".to_string(), String::new(), None)
        .unwrap();

    let markdown = handle
        .render_collection_markdown(collection.id.clone())
        .unwrap();
    assert!(
        markdown.starts_with("# Voice\n\n1 item — smart: voice\n\n"),
        "{markdown}"
    );
    assert!(markdown.contains("Spoken idea"), "{markdown}");
    assert!(!markdown.contains("Written idea"), "{markdown}");
    assert_eq!(voice.kind, "voice");
    assert_eq!(typed.kind, "note");
}

fn handle() -> (Arc<CoreHandle>, String, String) {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let handle = CoreHandle::open_in_memory(device.device_id.clone(), vault.clone()).unwrap();
    (handle, device.device_id, vault)
}

#[test]
fn handle_sealed_event_count_grows_with_the_log() {
    let (handle, _device_id, _) = handle();
    assert_eq!(handle.sealed_event_count().unwrap(), 0);
    handle.save_note("a".into(), "b".into(), None).unwrap();
    assert_eq!(handle.sealed_event_count().unwrap(), 1);
}

#[test]
fn handle_saves_voice_note_with_desktop_duration_format() {
    let (handle, _device_id, _) = handle();
    let saved = handle
        .save_voice_note(
            "Voice note".into(),
            "/data/audio/voice-1.wav".into(),
            65_000,
            String::new(),
        )
        .unwrap();
    assert_eq!(saved.kind, "voice");
    assert_eq!(saved.audio_path.as_deref(), Some("/data/audio/voice-1.wav"));
    assert_eq!(saved.audio_duration.as_deref(), Some("01:05"));
    assert!(saved.audio_asset.is_none());
    let listed = handle.list_captures(10).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].kind, "voice");
    // Hours roll over like desktop format_duration_ms.
    let long = handle
        .save_voice_note(
            "Long".into(),
            "/data/audio/long.wav".into(),
            3_909_000,
            String::new(),
        )
        .unwrap();
    assert_eq!(long.audio_duration.as_deref(), Some("1:05:09"));
    assert!(
        handle
            .save_voice_note("Bad".into(), String::new(), 1000, String::new())
            .is_err()
    );
}

#[test]
fn handle_saves_meeting_note_atomically_with_invariant_tag() {
    let (handle, _device_id, _) = handle();
    // A real (if fake) recording file so the blob ingest runs.
    let dir = std::env::temp_dir().join(format!("essencia-meeting-test-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let audio = dir.join("meeting.wav");
    let bytes = b"RIFFmeeting-payload-bytes".to_vec();
    std::fs::write(&audio, &bytes).unwrap();
    let blobs = dir.join("blobs");
    let saved = handle
        .save_meeting_note(
            "Phase 1 review".into(),
            "[00:12] kickoff\n[01:02] decision".into(),
            audio.to_string_lossy().into_owned(),
            90_000,
            blobs.to_string_lossy().into_owned(),
        )
        .unwrap();
    assert_eq!(saved.kind, "voice");
    // Body markers survive verbatim; the transcript is NOT in the body.
    assert_eq!(saved.body, "[00:12] kickoff\n[01:02] decision");
    // Tape Mode slice 1: the canonical `tape` tag leads the invariant tag.
    assert_eq!(saved.tags, vec!["tape".to_string()]);
    assert_eq!(saved.audio_duration.as_deref(), Some("01:30"));
    assert_eq!(saved.ai_status, "idle");
    // Streaming ingest: content address matches the buffered hash and the
    // blob file exists under it.
    let hash = crate::crypto::content_hash(&bytes);
    assert_eq!(saved.audio_asset.as_deref(), Some(hash.as_str()));
    assert!(blobs.join(&hash).is_file());
    // Empty blob dir keeps the capture local-only; missing/unreadable
    // audio fails the save honestly (nothing half-saved).
    let local = handle
        .save_meeting_note(
            "Local".into(),
            String::new(),
            audio.to_string_lossy().into_owned(),
            1000,
            String::new(),
        )
        .unwrap();
    assert!(local.audio_asset.is_none());
    // Workspace-wide meeting count (ADR-0111 §3): the two successful
    // saves count; the failed saves below add nothing.
    assert_eq!(handle.meeting_capture_count().unwrap(), 2);
    // Read-compat (slice 1): a legacy `meeting`-tagged capture counts too.
    let legacy = handle.save_note("legacy".into(), "b".into(), None).unwrap();
    let mut legacy = legacy.clone();
    legacy.tags = vec!["meeting".to_string()];
    handle.save_capture(legacy).unwrap();
    assert_eq!(handle.meeting_capture_count().unwrap(), 3);
    assert!(
        handle
            .save_meeting_note(
                "Bad".into(),
                String::new(),
                String::new(),
                1000,
                blobs.to_string_lossy().into_owned()
            )
            .is_err()
    );
    assert!(
        handle
            .save_meeting_note(
                "Missing".into(),
                String::new(),
                "/nonexistent/essencia-meeting.wav".into(),
                1000,
                blobs.to_string_lossy().into_owned()
            )
            .is_err()
    );
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn handle_trash_restore_and_purge_round_trip() {
    let (handle, _device_id, _) = handle();
    let saved = handle
        .save_note("Draft".into(), "throwaway zebra text".into(), None)
        .unwrap();
    let trashed = handle.trash_capture(saved.id.clone()).unwrap();
    assert!(trashed.trashed_at.is_some());
    assert!(handle.list_captures(10).unwrap().is_empty());
    assert!(
        handle
            .search_captures("zebra".into(), 10)
            .unwrap()
            .is_empty()
    );
    let trash_list = handle.list_trashed_captures(10).unwrap();
    assert_eq!(trash_list.len(), 1);
    assert_eq!(trash_list[0].id, saved.id);
    // Idempotent trash/restore.
    assert!(handle.trash_capture(saved.id.clone()).is_ok());
    let restored = handle.restore_capture(saved.id.clone()).unwrap();
    assert!(restored.trashed_at.is_none());
    assert_eq!(handle.list_captures(10).unwrap().len(), 1);
    assert!(handle.restore_capture(saved.id.clone()).is_ok());
    // Purge from trash via tombstone delete.
    handle.trash_capture(saved.id.clone()).unwrap();
    let purged = handle.delete_capture(saved.id.clone()).unwrap();
    assert!(purged.deleted);
    assert!(handle.list_trashed_captures(10).unwrap().is_empty());
}

#[test]
fn backup_import_merges_and_is_idempotent() {
    let (source, _, _) = handle();
    let note = source
        .save_note("Import me".into(), "zebra backup body".into(), None)
        .unwrap();
    let task = TaskFfi {
        id: String::new(),
        source_id: "local".into(),
        title: "Book it".into(),
        due_at: None,
        due_label: "tomorrow".into(),
        status: "upcoming".into(),
        capture_id: Some(note.id.clone()),
        hlc: String::new(),
        origin_device: String::new(),
        deleted: false,
    };
    source.save_task(task).unwrap();
    let files = source.render_workspace_backup().unwrap();
    let json = files
        .files
        .iter()
        .find(|f| f.relative_path == crate::backup::BACKUP_JSON_FILENAME)
        .unwrap()
        .contents
        .clone();

    // A fresh workspace (different device + vault) merges it in.
    let (target, _, _) = handle();
    let outcome = target.import_workspace_backup(json.clone()).unwrap();
    assert_eq!(outcome.captures, 1);
    assert_eq!(outcome.tasks, 1);
    let listed = target.list_captures(10).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].id, note.id);
    assert_eq!(listed[0].body, "zebra backup body");
    assert_eq!(target.list_tasks(10).unwrap().len(), 1);

    // Re-import is a no-op: every record is stale under its stamp.
    let again = target.import_workspace_backup(json.clone()).unwrap();
    assert_eq!(again.captures, 0);
    assert_eq!(again.tasks, 0);
    assert_eq!(target.list_captures(10).unwrap().len(), 1);

    // Garbage, wrong versions, and malformed ids rejected whole.
    assert!(target.import_workspace_backup("nope".into()).is_err());
    let malformed = json.replace(&note.id, "01a26c03-f471-76ec-895a-");
    assert!(target.import_workspace_backup(malformed).is_err());
    assert_eq!(target.list_captures(10).unwrap().len(), 1);
    let wrong_version = json.replace("\"version\": 1", "\"version\": 99");
    assert!(target.import_workspace_backup(wrong_version).is_err());
}

#[test]
fn workspace_backup_ffi_round_trips_speaker_profiles_and_tape_segments() {
    let (source, _, _) = handle();
    let profile_id = crate::ids::EntityId::new().to_string();
    let raw: Vec<f32> = (0..crate::diarization::EMBEDDING_DIM)
        .map(|i| (i as f32 * 0.02).cos() + 0.1)
        .collect();
    let norm = crate::diarization::l2_normalize(&raw).unwrap();
    let embedding_bytes = crate::diarization::encode_embedding(&norm).unwrap();
    source
        .upsert_speaker_profile(
            profile_id.clone(),
            "Elena".into(),
            false,
            embedding_bytes.clone(),
            2,
            "2027-01-02T12:00:00".into(),
        )
        .unwrap();
    let tape = source
        .save_note("Tape test".into(), "body".into(), None)
        .unwrap();
    source
        .replace_tape_segments(
            tape.id.clone(),
            vec![TapeSegmentFfi {
                seq: 0,
                start_ms: 0,
                end_ms: 1_200,
                cluster_id: 0,
                speaker_profile_id: Some(profile_id.clone()),
                speaker_label: "Elena".into(),
                text: "Hello world.".into(),
            }],
        )
        .unwrap();

    let files = source.render_workspace_backup().unwrap();
    assert_eq!(files.speaker_profile_count, 1);
    let json = files
        .files
        .iter()
        .find(|f| f.relative_path == crate::backup::BACKUP_JSON_FILENAME)
        .unwrap()
        .contents
        .clone();

    let (target, _, _) = handle();
    let outcome = target.import_workspace_backup(json.clone()).unwrap();
    assert_eq!(outcome.speaker_profiles, 1);
    assert_eq!(outcome.captures, 1);
    let profiles = target.list_speaker_profiles().unwrap();
    assert_eq!(profiles.len(), 1);
    assert_eq!(profiles[0].id, profile_id);
    assert_eq!(profiles[0].display_name, "Elena");
    assert!(!profiles[0].is_self);
    assert_eq!(profiles[0].sample_count, 2);
    let stored = target
        .workspace()
        .lock()
        .unwrap()
        .db
        .list_speaker_profiles()
        .unwrap();
    assert_eq!(stored[0].embedding_blob, embedding_bytes);
    let segs = target.list_tape_segments(tape.id).unwrap();
    assert_eq!(segs.len(), 1);
    assert_eq!(
        segs[0].speaker_profile_id.as_deref(),
        Some(profile_id.as_str())
    );

    let again = target.import_workspace_backup(json).unwrap();
    assert_eq!(again.speaker_profiles, 0);
    assert_eq!(again.captures, 0);
}

#[test]
fn trash_expired_purge_and_empty_trash() {
    let (handle, _, _) = handle();
    let old = handle.save_note("Old".into(), "x".into(), None).unwrap();
    let fresh = handle.save_note("Fresh".into(), "y".into(), None).unwrap();
    handle.trash_capture(old.id.clone()).unwrap();
    handle.trash_capture(fresh.id.clone()).unwrap();
    // Backdate the old one's trashed_at past the 30-day window by
    // trashing fresh later is not possible here; instead purge
    // with a `now` 31 days after both trashes (both expire), then
    // check the boundary with a second pair.
    let purged = handle
        .purge_expired_trash("2999-01-01T00:00:00".into())
        .unwrap();
    assert_eq!(purged, 2);
    assert!(handle.list_trashed_captures(10).unwrap().is_empty());

    let a = handle.save_note("A".into(), "x".into(), None).unwrap();
    let b = handle.save_note("B".into(), "y".into(), None).unwrap();
    handle.trash_capture(a.id.clone()).unwrap();
    handle.trash_capture(b.id.clone()).unwrap();
    let trashed_at = handle.list_trashed_captures(10).unwrap()[0]
        .trashed_at
        .clone()
        .unwrap();
    // `now` == trashed_at + 29 days: nothing expires yet.
    let t = chrono::NaiveDateTime::parse_from_str(&trashed_at, "%Y-%m-%dT%H:%M:%S").unwrap();
    let plus29 = (t + chrono::Duration::days(29))
        .format("%Y-%m-%dT%H:%M:%S")
        .to_string();
    assert_eq!(handle.purge_expired_trash(plus29).unwrap(), 0);
    assert_eq!(handle.empty_trash().unwrap(), 2);
    assert!(handle.list_trashed_captures(10).unwrap().is_empty());
    assert_eq!(handle.empty_trash().unwrap(), 0);
    assert!(handle.purge_expired_trash("not a date".into()).is_err());
}

#[test]
fn handle_saves_lists_searches_and_deletes_captures() {
    let (handle, device_id, _) = handle();
    let saved = handle
        .save_note("Idea".into(), "body with zebra stripes".into(), None)
        .unwrap();
    assert!(!saved.id.is_empty());
    assert_eq!(saved.origin_device, device_id);
    assert!(!saved.hlc.is_empty());
    assert!(!saved.deleted);

    let listed = handle.list_captures(10).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].title, "Idea");
    assert_eq!(
        handle.get_capture(saved.id.clone()).unwrap().unwrap().body,
        "body with zebra stripes"
    );
    assert_eq!(handle.search_captures("zebra".into(), 10).unwrap().len(), 1);
    assert_eq!(
        handle.search_captures("absent".into(), 10).unwrap().len(),
        0
    );

    let tombstoned = handle.delete_capture(saved.id.clone()).unwrap();
    assert!(tombstoned.deleted);
    assert!(handle.list_captures(10).unwrap().is_empty());
    assert!(handle.get_capture(saved.id).unwrap().is_none());
}

#[test]
fn handle_tasks_round_trip_status_changes() {
    let (handle, _, _) = handle();
    let task = handle
        .save_task(TaskFfi {
            id: String::new(),
            source_id: "local".into(),
            title: "develop film".into(),
            due_at: None,
            due_label: String::new(),
            status: "upcoming".into(),
            capture_id: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    assert_eq!(handle.list_tasks(10).unwrap().len(), 1);
    let done = handle
        .set_task_status(task.id.clone(), "completed".into())
        .unwrap();
    assert_eq!(done.status, "completed");
    assert!(handle.set_task_status(task.id, "bogus".into()).is_err());
}

#[test]
fn two_handles_converge_through_batch_json() {
    let vault = generate_vault_key();
    let dev_a = generate_device_identity();
    let dev_b = generate_device_identity();
    let a = CoreHandle::open_in_memory(dev_a.device_id.clone(), vault.clone()).unwrap();
    let b = CoreHandle::open_in_memory(dev_b.device_id.clone(), vault.clone()).unwrap();

    let saved = a
        .save_note("Phone note".into(), "from the phone".into(), None)
        .unwrap();
    let batch = a
        .outbound_batch_json(dev_b.device_id.clone(), 0, 256)
        .unwrap();
    let outcome = b.apply_batch_json(batch).unwrap();
    assert_eq!(outcome.applied, 1);
    assert!(outcome.failed.is_empty());
    assert_eq!(
        b.get_capture(saved.id.clone()).unwrap().unwrap().title,
        "Phone note"
    );

    // Replay is a duplicate, not a rewind.
    let batch = a
        .outbound_batch_json(dev_b.device_id.clone(), 0, 256)
        .unwrap();
    let replay = b.apply_batch_json(batch).unwrap();
    assert_eq!(replay.duplicate, 1);
}

#[test]
fn handle_pairs_and_unpairs_devices() {
    let (handle, _, _) = handle();
    let peer = generate_device_identity();
    handle
        .upsert_paired_device(
            peer.device_id.clone(),
            "Peer".into(),
            peer.public_key_base64.clone(),
            Some("node-1".into()),
            None,
        )
        .unwrap();
    assert_eq!(handle.paired_devices().unwrap().len(), 1);
    assert!(handle.remove_paired_device(peer.device_id.clone()).unwrap());
    assert!(handle.paired_devices().unwrap().is_empty());
    // Second removal reports not-paired instead of failing.
    assert!(!handle.remove_paired_device(peer.device_id).unwrap());
    assert!(handle.remove_paired_device("not-hex".into()).is_err());
}

#[test]
fn handle_enriches_ai_fields_without_touching_user_fields() {
    let (handle, device_id, _) = handle();
    let saved = handle
        .save_note("Original title".into(), "body".into(), None)
        .unwrap();
    let enriched = handle
        .enrich_capture_ai(
            saved.id.clone(),
            Some("A tender summary".into()),
            Some("transcript text".into()),
            None,
            "completed".into(),
            true,
        )
        .unwrap();
    assert_eq!(enriched.summary, "A tender summary");
    assert_eq!(enriched.transcript.as_deref(), Some("transcript text"));
    assert_eq!(enriched.ai_status, "completed");
    assert!(enriched.ai_discarded_image);
    assert_eq!(enriched.title, "Original title"); // user field untouched
    assert_eq!(enriched.body, "body");
    assert_eq!(enriched.ai_origin_device, device_id);
    assert_ne!(enriched.ai_hlc, "000000000000000000000000");
    // Unknown capture is an honest error, not a panic.
    let missing = crate::ids::EntityId::new().to_string();
    assert!(
        handle
            .enrich_capture_ai(
                missing,
                Some("x".into()),
                None,
                None,
                "completed".into(),
                false
            )
            .is_err()
    );
}

#[test]
fn set_capture_collections_and_delete_collection() {
    let (handle, _device_id, _) = handle();
    let collection = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Ideas".into(),
            kind: "manual".into(),
            rule: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let note = handle.save_note("t".into(), "b".into(), None).unwrap();

    // Unknown (but well-formed) collection ids and captures reject.
    assert!(
        handle
            .set_capture_collections(note.id.clone(), vec![EntityId::new().to_string()])
            .is_err()
    );
    assert!(
        handle
            .set_capture_collections(EntityId::new().to_string(), vec![collection.id.clone()])
            .is_err()
    );

    // Membership round-trips and is visible on the stored capture.
    let updated = handle
        .set_capture_collections(
            note.id.clone(),
            vec![collection.id.clone(), collection.id.clone()],
        )
        .unwrap();
    assert_eq!(updated.collection_ids, vec![collection.id.clone()]);
    assert_eq!(
        handle
            .get_capture(note.id.clone())
            .unwrap()
            .unwrap()
            .collection_ids,
        vec![collection.id.clone()]
    );

    // Clearing works; tombstoning the collection unlists it.
    let cleared = handle
        .set_capture_collections(note.id.clone(), vec![])
        .unwrap();
    assert!(cleared.collection_ids.is_empty());
    let deleted = handle.delete_collection(collection.id.clone()).unwrap();
    assert!(deleted.deleted);
    assert!(handle.list_collections(10).unwrap().is_empty());
    assert!(handle.delete_collection(collection.id.clone()).is_err());
}

#[test]
fn rename_collection_round_trips_and_rejects_blank() {
    let (handle, _device_id, _) = handle();
    let collection = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Ideas".into(),
            kind: "manual".into(),
            rule: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();

    // Rename trims, keeps id/kind, and is what listing returns.
    let renamed = handle
        .rename_collection(collection.id.clone(), "  Bright ideas  ".into())
        .unwrap();
    assert_eq!(renamed.id, collection.id);
    assert_eq!(renamed.name, "Bright ideas");
    assert_eq!(renamed.kind, "manual");
    assert!(!renamed.deleted);
    let listed = handle.list_collections(10).unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].name, "Bright ideas");

    // Blank names, unknown ids, and tombstoned collections reject.
    assert!(
        handle
            .rename_collection(collection.id.clone(), "   ".into())
            .is_err()
    );
    assert!(
        handle
            .rename_collection(EntityId::new().to_string(), "Nope".into())
            .is_err()
    );
    handle.delete_collection(collection.id.clone()).unwrap();
    assert!(
        handle
            .rename_collection(collection.id.clone(), "Ghost".into())
            .is_err()
    );
}

#[test]
fn smart_collection_members_derive_over_workspace() {
    let (handle, _device_id, _) = handle();
    let smart = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Design".into(),
            kind: "smart".into(),
            rule: Some("tag:Design".into()),
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let manual = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Manual".into(),
            kind: "manual".into(),
            rule: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let tagged = handle.save_note("tagged".into(), "b".into(), None).unwrap();
    let mut tagged = tagged.clone();
    tagged.tags = vec!["design".into()];
    let tagged = handle.save_capture(tagged).unwrap();
    let untagged = handle.save_note("plain".into(), "b".into(), None).unwrap();

    let members = handle.smart_collection_members().unwrap();
    assert_eq!(members.len(), 1);
    assert_eq!(members[0].collection_id, smart.id);
    assert_eq!(members[0].capture_ids, vec![tagged.id.clone()]);
    assert_ne!(members[0].collection_id, manual.id);
    assert!(!members[0].capture_ids.contains(&untagged.id));
}

/// Collections live-count parity (desktop row counts): manual counts
/// ride stored memberships, smart counts derive from the rule, both
/// workspace-wide; trashing a member drops it from the count.
#[test]
fn collection_member_counts_live_over_workspace() {
    let (handle, _device_id, _) = handle();
    let manual = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Roadmap".into(),
            kind: "manual".into(),
            rule: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let smart = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Design".into(),
            kind: "smart".into(),
            rule: Some("tag:Design".into()),
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let tagged = handle.save_note("tagged".into(), "b".into(), None).unwrap();
    let mut tagged = tagged.clone();
    tagged.tags = vec!["design".into()];
    let tagged = handle.save_capture(tagged).unwrap();
    let plain = handle.save_note("plain".into(), "b".into(), None).unwrap();
    handle
        .set_capture_collections(tagged.id.clone(), vec![manual.id.clone()])
        .unwrap();
    handle
        .set_capture_collections(plain.id.clone(), vec![manual.id.clone()])
        .unwrap();

    let count_of = |collection_id: &str| {
        handle
            .collection_member_counts()
            .unwrap()
            .into_iter()
            .find(|entry| entry.collection_id == collection_id)
            .map(|entry| entry.count)
    };
    assert_eq!(count_of(&manual.id), Some(2));
    assert_eq!(count_of(&smart.id), Some(1));

    // Trashing a member excludes it from the live count.
    handle.trash_capture(tagged.id.clone()).unwrap();
    assert_eq!(count_of(&manual.id), Some(1));
    assert_eq!(count_of(&smart.id), Some(0));
}

/// ADR-0086: inspector context resolves linked tasks and
/// smart memberships/counts over the whole
/// workspace; delete_task tombstones out of active lists.
#[test]
fn inspector_context_and_delete_task() {
    let (handle, _device_id, _) = handle();
    let tag = |title: &str, tags: &[&str]| {
        let saved = handle.save_note(title.into(), "body".into(), None).unwrap();
        let mut tagged = saved.clone();
        tagged.tags = tags.iter().map(|tag| (*tag).to_owned()).collect();
        handle.save_capture(tagged).unwrap()
    };
    let source = tag("Source", &["ideas", "work"]);
    let _tagged = tag("Tagged", &["ideas"]);
    let _other = tag("Other", &["play"]);

    let task = handle
        .save_task(TaskFfi {
            id: String::new(),
            source_id: "local".into(),
            title: "Do the thing".into(),
            due_at: None,
            due_label: "Tomorrow".into(),
            status: "upcoming".into(),
            capture_id: Some(source.id.clone()),
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let smart = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Idea captures".into(),
            kind: "smart".into(),
            rule: Some("tag:ideas".into()),
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();

    let context = handle.inspector_context(source.id.clone()).unwrap();
    assert_eq!(context.tasks.len(), 1);
    assert_eq!(context.tasks[0].id, task.id);
    assert_eq!(context.smart_collection_ids, vec![smart.id.clone()]);
    assert_eq!(context.smart_counts.len(), 1);
    assert_eq!(context.smart_counts[0].collection_id, smart.id);
    assert_eq!(context.smart_counts[0].count, 2);

    // Trashed sources resolve too (the Trash inspector opens
    // them): context loads instead of "capture not found".
    handle.trash_capture(source.id.clone()).unwrap();
    let context = handle.inspector_context(source.id.clone()).unwrap();
    assert_eq!(context.tasks.len(), 1);
    handle.restore_capture(source.id.clone()).unwrap();

    // Unknown captures fail honestly.
    assert!(
        handle
            .inspector_context(EntityId::new().to_string())
            .is_err()
    );

    // Tombstone: stamped deleted, gone from active lists/context.
    let deleted = handle.delete_task(task.id.clone()).unwrap();
    assert!(deleted.deleted);
    assert!(handle.list_tasks(10).unwrap().is_empty());
    let context = handle.inspector_context(source.id.clone()).unwrap();
    assert!(context.tasks.is_empty());
    assert!(handle.delete_task(EntityId::new().to_string()).is_err());
}

#[test]
fn handle_rejects_bad_inputs_without_panicking() {
    assert!(CoreHandle::open_in_memory("nope".into(), generate_vault_key()).is_err());
    let (handle, _, _) = handle();
    assert!(handle.apply_batch_json("not json".into()).is_err());
    assert!(handle.get_capture("not-a-uuid".into()).is_err());
    assert!(handle.outbound_batch_json("short".into(), 0, 10).is_err());
}

/// Regression (2026-12-14): creating a manual collection must not
/// implicitly member new captures — membership is explicit toggles
/// only (inspector pills), never a creation side effect.
#[test]
fn captures_created_after_collection_creation_stay_unmembered() {
    let (handle, _device_id, _) = handle();
    let collection = handle
        .save_collection(CollectionFfi {
            id: String::new(),
            source_id: "local".into(),
            name: "Memoir".into(),
            kind: "manual".into(),
            rule: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let note = handle.save_note("after".into(), "b".into(), None).unwrap();
    assert!(
        note.collection_ids.is_empty(),
        "note: {:?}",
        note.collection_ids
    );
    let listed = handle.list_captures(10).unwrap();
    for c in &listed {
        assert!(
            c.collection_ids.is_empty(),
            "listed {} -> {:?}",
            c.id,
            c.collection_ids
        );
    }
    // Round-trip through save_capture with the listed FFI (processor path).
    let mut round = listed.iter().find(|c| c.id == note.id).unwrap().clone();
    round.title = "after2".into();
    let saved = handle.save_capture(round).unwrap();
    assert!(
        saved.collection_ids.is_empty(),
        "roundtrip: {:?}",
        saved.collection_ids
    );
    let got = handle.get_capture(note.id.clone()).unwrap().unwrap();
    assert!(
        got.collection_ids.is_empty(),
        "stored: {:?}",
        got.collection_ids
    );
    let _ = collection;
}

#[test]
fn ffi_search_tasks_matches_title_due_label_and_excludes_deleted() {
    let (handle, _, _) = handle();
    let buy = handle
        .save_task(TaskFfi {
            id: String::new(),
            source_id: "local".into(),
            title: "Buy almond milk".into(),
            due_at: None,
            due_label: "Friday evening".into(),
            status: "upcoming".into(),
            capture_id: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    let gone = handle
        .save_task(TaskFfi {
            id: String::new(),
            source_id: "local".into(),
            title: "Buy deleted milk".into(),
            due_at: None,
            due_label: "Friday".into(),
            status: "upcoming".into(),
            capture_id: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    handle.delete_task(gone.id).unwrap();

    // Title match (case-insensitive multi-token).
    let by_title = handle.search_tasks("MILK buy".into(), 10).unwrap();
    assert_eq!(by_title.len(), 1);
    assert_eq!(by_title[0].id, buy.id);

    // Due-label match.
    let by_due = handle.search_tasks("friday".into(), 10).unwrap();
    assert_eq!(by_due.len(), 1);
    assert_eq!(by_due[0].id, buy.id);

    // Blank query returns empty.
    assert!(handle.search_tasks("   ".into(), 10).unwrap().is_empty());
}

/// ADR-0109 Phase 2: the embedding staleness queue, defensive upsert,
/// index stats, and hybrid search work end-to-end over the FFI surface.
#[test]
fn ffi_embedding_queue_stats_and_hybrid_search() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let handle = CoreHandle::open_in_memory(device.device_id.clone(), vault.clone()).unwrap();
    let saved = handle
        .save_note(
            "Dentist".to_string(),
            "root canal filling".to_string(),
            None,
        )
        .unwrap();

    // The saved capture sits in the staleness queue (no embedding row yet).
    let needed = handle
        .list_captures_needing_embedding("model-a".to_string(), 10)
        .unwrap();
    assert_eq!(needed.len(), 1);
    assert_eq!(needed[0].id, saved.id);

    // Honest stats: one embeddable capture, none indexed yet.
    let stats = handle.embedding_index_stats("model-a".to_string()).unwrap();
    assert_eq!(stats.indexed_count, 0);
    assert_eq!(stats.total_active_count, 1);

    // Upsert a vector under the capture's real canonical-text hash; the
    // core normalizes defensively, so the queue clears.
    let hash = {
        let capture = saved.clone().into_capture().unwrap();
        crate::search_hybrid::embedding_content_hash(&crate::search_hybrid::embedding_source_text(
            &capture,
        ))
    };
    handle
        .upsert_capture_embedding(
            saved.id.clone(),
            "model-a".to_string(),
            hash,
            vec![0.6, 0.8],
        )
        .unwrap();
    assert!(
        handle
            .list_captures_needing_embedding("model-a".to_string(), 10)
            .unwrap()
            .is_empty()
    );

    // Hybrid search: an aligned query vector (cosine 1.0) finds the capture
    // even with a non-matching text query; an orthogonal one hits the noise
    // floor and returns nothing.
    let aligned = handle
        .search_captures_hybrid("zzz".to_string(), vec![0.6, 0.8], "model-a".to_string(), 10)
        .unwrap();
    assert_eq!(aligned.len(), 1);
    assert_eq!(aligned[0].id, saved.id);
    let orthogonal = handle
        .search_captures_hybrid(
            "zzz".to_string(),
            vec![0.8, -0.6],
            "model-a".to_string(),
            10,
        )
        .unwrap();
    assert!(orthogonal.is_empty());

    // Empty query vector delegates to plain FTS5 (text match, no embeddings).
    let lexical = handle
        .search_captures_hybrid("canal".to_string(), vec![], "model-a".to_string(), 10)
        .unwrap();
    assert_eq!(lexical.len(), 1);
    assert_eq!(lexical[0].id, saved.id);

    // Candidates expose the raw cosine score (stored vector normalized to
    // [0.6, 0.8] → cosine 1.0 against the aligned query).
    let candidates = handle
        .search_embedding_candidates(vec![0.6, 0.8], "model-a".to_string(), 10)
        .unwrap();
    assert_eq!(candidates.len(), 1);
    assert!((candidates[0].score - 1.0).abs() < 1e-6);

    // An invalid vector is rejected over the FFI surface too (no row
    // written, previous row preserved), and a non-finite query vector
    // degrades hybrid search to plain FTS5 instead of ranking noise.
    assert!(
        handle
            .upsert_capture_embedding(
                saved.id.clone(),
                "model-a".to_string(),
                "hash".to_string(),
                vec![f32::NAN, 0.0],
            )
            .is_err()
    );
    let degraded = handle
        .search_captures_hybrid(
            "canal".to_string(),
            vec![f32::INFINITY, 0.0],
            "model-a".to_string(),
            10,
        )
        .unwrap();
    assert_eq!(degraded.len(), 1);
    assert_eq!(degraded[0].id, saved.id);

    // An unknown capture id fails honestly (foreign key), never fabricates.
    assert!(
        handle
            .upsert_capture_embedding(
                EntityId::new().to_string(),
                "model-a".to_string(),
                "hash".to_string(),
                vec![1.0],
            )
            .is_err()
    );
}

/// ADR-0110 Step 2b: the recovery envelope crosses the boundary as plain
/// strings, and import never says whether a passphrase or the file failed.
#[test]
fn ffi_vault_recovery_envelope_round_trips() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let passphrase = "correct horse battery staple";
    let envelope = export_vault_recovery_envelope(
        passphrase.to_string(),
        vault.clone(),
        device.device_id.clone(),
    )
    .unwrap();
    assert!(envelope.starts_with("{\"format\":\"ESSAKEY1\""));

    let recovered =
        import_vault_recovery_envelope(envelope.clone(), passphrase.to_string()).unwrap();
    assert_eq!(recovered.vault_key_base64, vault);
    assert_eq!(recovered.device_id, device.device_id);
    assert!(recovered.created_at.ends_with('Z'));

    // A wrong passphrase and a tampered file share one secret-free message.
    let wrong = import_vault_recovery_envelope(
        export_vault_recovery_envelope(
            passphrase.to_string(),
            vault.clone(),
            device.device_id.clone(),
        )
        .unwrap(),
        "Tr0ub4dor&3-night".to_string(),
    )
    .unwrap_err();
    let mut tampered: serde_json::Value = serde_json::from_str(&envelope).unwrap();
    let mut bytes = URL_SAFE_NO_PAD
        .decode(tampered["ciphertext_b64"].as_str().unwrap())
        .unwrap();
    bytes[0] ^= 0x01;
    tampered["ciphertext_b64"] = serde_json::Value::String(URL_SAFE_NO_PAD.encode(&bytes));
    let corrupt =
        import_vault_recovery_envelope(tampered.to_string(), passphrase.to_string()).unwrap_err();
    match (wrong, corrupt) {
        (CoreError::Failure { text: a }, CoreError::Failure { text: b }) => assert_eq!(a, b),
    }

    // Weak and short passphrases are refused on export, with their own text.
    assert!(
        export_vault_recovery_envelope("short".to_string(), vault, device.device_id.clone())
            .is_err()
    );

    // The live meter agrees with the export floor.
    assert!(estimate_passphrase_entropy_bits(passphrase.to_string()) >= 60);
    assert!(estimate_passphrase_entropy_bits("password".to_string()) < 60);
}

#[test]
fn ffi_speaker_profiles_and_tape_segments_round_trip() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let handle = CoreHandle::open_in_memory(device.device_id, vault).unwrap();
    let cap = handle
        .save_note("Tape".to_string(), "[00:05]".to_string(), None)
        .unwrap();

    handle
        .upsert_speaker_profile(
            "p-self".to_string(),
            "You".to_string(),
            true,
            vec![1_u8; crate::diarization::EMBEDDING_BYTES],
            1,
            "2026-12-30T10:00:00".to_string(),
        )
        .unwrap();
    handle
        .upsert_speaker_profile(
            "p-2".to_string(),
            "Bob".to_string(),
            false,
            vec![2_u8; crate::diarization::EMBEDDING_BYTES],
            2,
            "2026-12-30T10:01:00".to_string(),
        )
        .unwrap();

    let profiles = handle.list_speaker_profiles().unwrap();
    assert_eq!(profiles.len(), 2);
    assert_eq!(profiles[0].display_name, "You");
    assert!(profiles[0].is_self);

    handle
        .rename_speaker_profile(
            "p-2".to_string(),
            "  Robert  ".to_string(),
            "2026-12-30T10:02:00".to_string(),
        )
        .unwrap();
    assert_eq!(
        handle.list_speaker_profiles().unwrap()[1].display_name,
        "Robert"
    );

    let segments = vec![TapeSegmentFfi {
        seq: 0,
        start_ms: 0,
        end_ms: 4_000,
        cluster_id: 1,
        speaker_profile_id: None,
        speaker_label: "Speaker 1".to_string(),
        text: "Launch plan.".to_string(),
    }];
    handle
        .replace_tape_segments(cap.id.clone(), segments.clone())
        .unwrap();
    assert_eq!(handle.list_tape_segments(cap.id.clone()).unwrap(), segments);

    let materialized = handle
        .rename_tape_speaker(
            cap.id.clone(),
            1,
            "Robert".to_string(),
            Some("p-2".to_string()),
        )
        .unwrap();
    assert_eq!(materialized, "[00:00] Robert: Launch plan.");
    assert_eq!(
        handle
            .search_captures("Robert".to_string(), 10)
            .unwrap()
            .len(),
        1
    );

    // Slice 3: merge cluster 2 into cluster 1 (Robert) transactionally.
    handle
        .replace_tape_segments(
            cap.id.clone(),
            vec![
                TapeSegmentFfi {
                    seq: 0,
                    start_ms: 0,
                    end_ms: 4_000,
                    cluster_id: 1,
                    speaker_profile_id: Some("p-2".to_string()),
                    speaker_label: "Robert".to_string(),
                    text: "Launch plan.".to_string(),
                },
                TapeSegmentFfi {
                    seq: 1,
                    start_ms: 5_000,
                    end_ms: 8_000,
                    cluster_id: 2,
                    speaker_profile_id: None,
                    speaker_label: "Speaker 2".to_string(),
                    text: "Budget update.".to_string(),
                },
            ],
        )
        .unwrap();
    let merged = handle.merge_tape_speakers(cap.id.clone(), 2, 1).unwrap();
    assert_eq!(merged, "[00:00] Robert: Launch plan. Budget update.");
    let merged_segments = handle.list_tape_segments(cap.id.clone()).unwrap();
    assert_eq!(merged_segments.len(), 1);
    assert_eq!(merged_segments[0].speaker_label, "Robert");
    assert_eq!(
        merged_segments[0].speaker_profile_id.as_deref(),
        Some("p-2")
    );

    // remember_speaker_voice creates a fresh self profile from raw bytes.
    let mut voice = vec![0.0f32; crate::diarization::EMBEDDING_DIM];
    voice[0] = 0.6;
    voice[1] = 0.8;
    let blob = crate::diarization::encode_embedding(&voice).unwrap();
    let new_id = handle
        .remember_speaker_voice(
            None,
            "My voice".to_string(),
            true,
            blob.clone(),
            "2026-12-30T10:04:00".to_string(),
        )
        .unwrap();
    let after = handle.list_speaker_profiles().unwrap();
    // p-self + Robert (p-2) + the new self profile.
    assert_eq!(after.len(), 3);
    let enrolled = after.iter().find(|p| p.id == new_id).unwrap();
    assert_eq!(enrolled.sample_count, 1);
    assert!(enrolled.is_self);

    // Merging into the existing profile grows the sample count.
    let again = handle
        .remember_speaker_voice(
            Some(new_id.clone()),
            "My voice".to_string(),
            true,
            blob,
            "2026-12-30T10:05:00".to_string(),
        )
        .unwrap();
    assert_eq!(again, new_id);
    let profile = handle
        .list_speaker_profiles()
        .unwrap()
        .into_iter()
        .find(|p| p.id == new_id)
        .unwrap();
    assert_eq!(profile.sample_count, 2);

    // Consensus round trip: two identical inliers + one distant outlier
    // (cosine 0 with the voice vector).
    let mut outlier = vec![0.0f32; crate::diarization::EMBEDDING_DIM];
    outlier[2] = 1.0;
    let consensus = handle
        .select_enrollment_centroid(
            vec![
                EnrollmentCandidateFfi {
                    embedding: voice.clone(),
                    capture_id: "c1".to_string(),
                },
                EnrollmentCandidateFfi {
                    embedding: voice.clone(),
                    capture_id: "c2".to_string(),
                },
                EnrollmentCandidateFfi {
                    embedding: outlier,
                    capture_id: "c3".to_string(),
                },
            ],
            None,
        )
        .unwrap()
        .unwrap();
    assert_eq!(consensus.inlier_count, 2);
    assert_eq!(consensus.skipped_count, 1);
    assert!((consensus.centroid[0] - 0.6).abs() < 1e-6);
    assert!((consensus.centroid[1] - 0.8).abs() < 1e-6);

    handle
        .delete_speaker_profile("p-2".to_string(), "2026-12-30T10:03:00".to_string())
        .unwrap();
    // p-self + "My voice" remain active.
    assert_eq!(handle.list_speaker_profiles().unwrap().len(), 2);
}

#[test]
fn align_and_store_tape_speakers_matches_saved_profile_and_persists_segments() {
    let (handle, _device_id, _) = handle();
    let cap = handle
        .save_meeting_note(
            "Tape".into(),
            String::new(),
            "/data/audio/tape-align.wav".into(),
            12_000,
            String::new(),
        )
        .unwrap();
    let mut vec_a = vec![0.0f32; crate::diarization::EMBEDDING_DIM];
    vec_a[0] = 1.0;
    let blob_a = crate::diarization::encode_embedding(&vec_a).unwrap();
    handle
        .upsert_speaker_profile(
            "self-1".to_string(),
            "You".to_string(),
            true,
            blob_a,
            2,
            "2026-12-30T10:00:00".to_string(),
        )
        .unwrap();
    let transcript = handle
        .align_and_store_tape_speakers(
            cap.id.clone(),
            vec![
                TimedSegmentFfi {
                    start_ms: 0,
                    end_ms: 3_000,
                    text: "Let's start.".to_string(),
                },
                TimedSegmentFfi {
                    start_ms: 3_500,
                    end_ms: 7_000,
                    text: "Sounds good.".to_string(),
                },
            ],
            vec![
                SpeakerTurnFfi {
                    start_ms: 0,
                    end_ms: 3_200,
                    cluster_id: 0,
                },
                SpeakerTurnFfi {
                    start_ms: 3_300,
                    end_ms: 7_200,
                    cluster_id: 1,
                },
            ],
            vec![ClusterEmbeddingFfi {
                cluster_id: 0,
                embedding: vec_a,
                speech_ms: 3_200,
            }],
        )
        .unwrap();
    assert!(
        transcript.contains("[00:00] You: Let's start."),
        "{transcript}"
    );
    assert!(
        transcript.contains("[00:03] Speaker 2: Sounds good."),
        "{transcript}"
    );
    let stored = handle.list_tape_segments(cap.id).unwrap();
    assert_eq!(stored.len(), 2);
    assert_eq!(stored[0].speaker_profile_id.as_deref(), Some("self-1"));
    assert_eq!(stored[1].speaker_profile_id, None);
}

/// ADR-0113: the tape-aware Ask surface — renamed-speaker FTS5 hit,
/// anchored excerpt, budgeted prompt, and the top-level citation parser.
#[test]
fn ffi_tape_ask_excerpt_prompt_and_renamed_speaker_search() {
    let (handle, _device_id, _vault) = handle();
    let cap = handle
        .save_note(
            "Team tape".to_string(),
            "Budget sync notes.".to_string(),
            None,
        )
        .unwrap();
    handle
        .replace_tape_segments(
            cap.id.clone(),
            vec![
                TapeSegmentFfi {
                    seq: 0,
                    start_ms: 0,
                    end_ms: 4_000,
                    cluster_id: 1,
                    speaker_profile_id: None,
                    speaker_label: "Speaker 1".to_string(),
                    text: "Launch plan.".to_string(),
                },
                TapeSegmentFfi {
                    seq: 1,
                    start_ms: 5_000,
                    end_ms: 9_000,
                    cluster_id: 2,
                    speaker_profile_id: None,
                    speaker_label: "Speaker 2".to_string(),
                    text: "Budget update.".to_string(),
                },
            ],
        )
        .unwrap();

    // Rename speaker 2 to "Norman": the transcript and the 0009 FTS5 row
    // rebuild in one transaction, so the renamed label is searchable.
    let transcript = handle
        .rename_tape_speaker(cap.id.clone(), 2, "Norman".to_string(), None)
        .unwrap();
    assert!(transcript.contains("Norman"));
    assert_eq!(
        handle
            .search_captures("Norman".to_string(), 10)
            .unwrap()
            .len(),
        1
    );

    let question = "What did Norman say about the budget?".to_string();
    let excerpt = handle
        .select_tape_excerpt_for_ask(cap.id.clone(), question.clone(), 1_200)
        .unwrap();
    assert_eq!(excerpt.best_timestamp_ms, Some(5_000));
    assert_eq!(excerpt.best_speaker.as_deref(), Some("Norman"));
    assert_eq!(excerpt.matched_anchors.len(), 1);
    assert_eq!(excerpt.matched_anchors[0].speaker_label, "Norman");
    assert!(
        excerpt.text.contains("[00:05] Norman: Budget update."),
        "{excerpt:?}"
    );
    // The ±1 window keeps the adjacent turn in the excerpt.
    assert!(
        excerpt.text.contains("[00:00] Speaker 1: Launch plan."),
        "{excerpt:?}"
    );

    let prompt = handle
        .build_tape_ask_prompt(
            cap.id.clone(),
            question,
            vec![
                TapeAskPriorTurnFfi {
                    question: "q1".to_string(),
                    answer: "a1".to_string(),
                },
                TapeAskPriorTurnFfi {
                    question: "q2".to_string(),
                    answer: "a2".to_string(),
                },
                TapeAskPriorTurnFfi {
                    question: "q3".to_string(),
                    answer: "a3".to_string(),
                },
            ],
            4_000,
        )
        .unwrap();
    assert!(prompt.user_prompt.contains("Norman: Budget update."));
    assert!(prompt.user_prompt.contains("Question: What did Norman say"));
    // Only the last 2 prior turns survive the prompt budget.
    assert!(!prompt.user_prompt.contains("Q: q1"));
    assert!(prompt.user_prompt.contains("Q: q2"));
    assert!(prompt.user_prompt.contains("Q: q3"));
    assert_eq!(prompt.included_anchors.len(), 1);
    assert_eq!(prompt.included_anchors[0].start_ms, 5_000);

    // Top-level citation parser: unique, first-appearance order, invalid
    // stamps ignored.
    assert_eq!(
        extract_cited_timestamps_ms("see [00:05] and [1:02:03] then [99:99] [1] [T2]".to_string()),
        vec![5_000, 3_723_000]
    );
}

#[test]
fn canonical_uuid_speaker_profiles_and_tape_segments_emit_sync_events() {
    let device = generate_device_identity();
    let vault = generate_vault_key();
    let handle = CoreHandle::open_in_memory(device.device_id.clone(), vault.clone()).unwrap();

    let mut vec = vec![0.0_f32; crate::diarization::EMBEDDING_DIM];
    vec[0] = 1.0;
    let emb = crate::diarization::encode_embedding(&vec).unwrap();

    // Create speaker profile with no existing id -> mints UUIDv7 and emits event.
    let profile_id = handle
        .remember_speaker_voice(
            None,
            "Jordan".to_string(),
            true,
            emb.clone(),
            "2026-12-30T10:00:00".to_string(),
        )
        .unwrap();
    assert!(EntityId::parse(&profile_id).is_ok());

    // Rename & delete emit sealed SpeakerProfile events.
    handle
        .rename_speaker_profile(
            profile_id.clone(),
            "Jordan Lee".to_string(),
            "2026-12-30T10:01:00".to_string(),
        )
        .unwrap();
    handle
        .delete_speaker_profile(profile_id.clone(), "2026-12-30T10:02:00".to_string())
        .unwrap();

    // Save a Tape capture and replace/rename its segments.
    let cap = handle
        .save_capture(CaptureFfi {
            id: String::new(),
            source_id: "local".to_string(),
            kind: "note".to_string(),
            title: "Sync Tape".to_string(),
            summary: String::new(),
            body: String::new(),
            created_at: None,
            audio_path: None,
            audio_asset: None,
            audio_duration: None,
            transcript: None,
            image_caption: None,
            image_asset: None,
            ai_status: "idle".to_string(),
            ai_discarded_image: false,
            tags: vec!["tape".to_string()],
            ai_hlc: String::new(),
            ai_origin_device: String::new(),
            links: Vec::new(),
            collection_ids: Vec::new(),
            trashed_at: None,
            hlc: String::new(),
            origin_device: String::new(),
            deleted: false,
        })
        .unwrap();
    handle
        .replace_tape_segments(
            cap.id.clone(),
            vec![TapeSegmentFfi {
                seq: 0,
                start_ms: 0,
                end_ms: 1_500,
                cluster_id: 0,
                speaker_profile_id: None,
                speaker_label: "Speaker 1".to_string(),
                text: "Hello sync.".to_string(),
            }],
        )
        .unwrap();
    let renamed = handle
        .rename_tape_speaker(cap.id.clone(), 0, "Taylor".to_string(), None)
        .unwrap();
    assert!(renamed.contains("Taylor: Hello sync."));

    let events = handle
        .workspace()
        .with(|db, _| db.all_events().unwrap())
        .unwrap();
    let speaker_events: Vec<_> = events
        .iter()
        .filter(|e| e.entity_kind == crate::sync::EntityKind::SpeakerProfile)
        .collect();
    assert_eq!(speaker_events.len(), 3, "enroll + rename + delete");
    assert_eq!(speaker_events[2].op, crate::sync::Op::Delete);

    let capture_ai_events: Vec<_> = events
        .iter()
        .filter(|e| {
            e.entity_kind == crate::sync::EntityKind::Capture
                && e.entity_id == cap.id
                && e.ai_hlc.is_some_and(|h| h != crate::hlc::Hlc::ZERO)
        })
        .collect();
    assert!(
        capture_ai_events.len() >= 2,
        "replace + rename emit AI events"
    );
}
