use super::*;
use crate::crypto::{SealedEnvelope, VaultKey, event_aad};
use crate::store::Database;
use crate::sync::EntityKind;

fn node(db: &mut Database) -> (SyncEngine, DeviceId) {
    let device = DeviceId::generate();
    SyncEngine::load(db, device.clone(), VaultKey::generate())
        .map(|engine| (engine, device))
        .expect("engine loads on a migrated database")
}

/// An engine for `db` sharing `vault` with its peer.
fn node_with(db: &mut Database, vault: &VaultKey) -> SyncEngine {
    SyncEngine::load(db, DeviceId::generate(), vault.clone())
        .expect("engine loads on a migrated database")
}

#[test]
fn save_capture_stamps_writes_and_logs() {
    let mut db = Database::open_in_memory().unwrap();
    let (mut engine, device) = node(&mut db);
    let mut capture = Capture::note("Idea", "body text", SyncStamp::legacy());
    let event = engine.save_capture(&mut db, &mut capture).unwrap();

    assert_eq!(event.device_id, device);
    assert_eq!(event.entity_kind, EntityKind::Capture);
    assert_eq!(capture.stamp.hlc, event.hlc);
    assert_eq!(db.last_event_seq().unwrap(), 1);
    assert_eq!(db.meta(META_LAST_HLC).unwrap().unwrap(), event.hlc.encode());
    assert_eq!(db.capture(&capture.id).unwrap().unwrap().title, "Idea");
}

#[test]
fn rewrap_vault_reseals_log_and_keeps_records() {
    let mut db = Database::open_in_memory().unwrap();
    let vault_a = VaultKey::generate();
    let vault_b = VaultKey::generate();
    let mut engine = node_with(&mut db, &vault_a);
    let mut one = Capture::note("one", "first", SyncStamp::legacy());
    let mut two = Capture::note("two", "second", SyncStamp::legacy());
    engine.save_capture(&mut db, &mut one).unwrap();
    engine.save_capture(&mut db, &mut two).unwrap();

    // Same-vault rewrap is a no-op.
    assert_eq!(engine.rewrap_vault(&mut db, vault_a.clone()).unwrap(), 0);

    let resealed = engine.rewrap_vault(&mut db, vault_b.clone()).unwrap();
    assert_eq!(resealed, 2);

    // Every logged payload now opens under B (and not A);
    // plaintext entity rows are untouched.
    for event in db.all_events().unwrap() {
        let opened: Capture = event.open(&vault_b).unwrap();
        assert!(event.open::<Capture>(&vault_a).is_err());
        assert!(opened.title == "one" || opened.title == "two");
    }
    assert_eq!(db.capture(&one.id).unwrap().unwrap().body, "first");

    // New writes seal under the adopted vault.
    let mut three = Capture::note("three", "third", SyncStamp::legacy());
    let event = engine.save_capture(&mut db, &mut three).unwrap();
    let opened: Capture = event.open(&vault_b).unwrap();
    assert_eq!(opened.title, "three");
}

#[test]
fn engine_resumes_the_clock_from_persisted_state() {
    let mut db = Database::open_in_memory().unwrap();
    let device = DeviceId::generate();
    let vault = VaultKey::generate();
    let stamp = SyncStamp {
        hlc: Hlc::new(1_700_000_000_000, 3),
        device: device.clone(),
        deleted: false,
    };
    db.set_meta(META_LAST_HLC, &stamp.hlc.encode()).unwrap();

    let mut engine = SyncEngine::load(&mut db, device, vault).unwrap();
    let mut capture = Capture::note("a", "b", stamp.clone());
    let event = engine.save_capture(&mut db, &mut capture).unwrap();
    assert!(event.hlc > stamp.hlc);
}

#[test]
fn delete_writes_a_tombstone_not_a_hard_delete() {
    let mut db = Database::open_in_memory().unwrap();
    let (mut engine, _) = node(&mut db);
    let mut capture = Capture::note("gone", "gone", SyncStamp::legacy());
    engine.save_capture(&mut db, &mut capture).unwrap();
    let event = engine.delete_capture(&mut db, &mut capture).unwrap();

    assert_eq!(event.op, Op::Delete);
    assert!(db.capture(&capture.id).unwrap().is_none());
    // The row is still there, tombstoned, so peers can converge on it.
    assert!(
        db.local_stamp(EntityKind::Capture, &capture.id.to_string())
            .unwrap()
            .unwrap()
            .deleted,
        "the row is tombstoned, not erased"
    );
}

#[test]
fn trash_hides_restore_unhides_and_purge_tombstones() {
    let mut db = Database::open_in_memory().unwrap();
    let (mut engine, _) = node(&mut db);
    let mut capture = Capture::note("paperwork", "file the forms", SyncStamp::legacy());
    engine.save_capture(&mut db, &mut capture).unwrap();

    let event = engine.trash_capture(&mut db, &mut capture).unwrap();
    assert_eq!(event.op, Op::Upsert);
    let stamp = capture.trashed_at.clone().expect("trash stamp set");
    assert!(stamp.contains('T'), "local ISO stamp: {stamp}");
    assert!(db.list_captures(10).unwrap().is_empty());
    assert!(db.search("paperwork", 10).unwrap().is_empty());
    let trashed = db.list_trashed_captures(10).unwrap();
    assert_eq!(trashed.len(), 1);
    assert_eq!(trashed[0].id, capture.id);

    engine.restore_capture(&mut db, &mut capture).unwrap();
    assert!(capture.trashed_at.is_none());
    assert_eq!(db.list_captures(10).unwrap().len(), 1);
    assert!(db.list_trashed_captures(10).unwrap().is_empty());

    // Purge from trash: tombstone stub remains, gone everywhere.
    engine.trash_capture(&mut db, &mut capture).unwrap();
    engine.delete_capture(&mut db, &mut capture).unwrap();
    assert!(db.list_captures(10).unwrap().is_empty());
    assert!(db.list_trashed_captures(10).unwrap().is_empty());
    assert!(db.capture_raw(&capture.id).unwrap().is_some());
}

#[test]
fn purge_tombstones_linked_tasks_trash_does_not() {
    let mut db = Database::open_in_memory().unwrap();
    let (mut engine, _) = node(&mut db);
    let mut capture = Capture::note("paperwork", "file the forms", SyncStamp::legacy());
    engine.save_capture(&mut db, &mut capture).unwrap();
    let mut task = crate::domain::Task {
        id: crate::ids::EntityId::new(),
        source_id: "local".to_string(),
        title: "File forms".to_string(),
        due_at: None,
        due_label: String::new(),
        status: crate::domain::TaskStatus::Upcoming,
        capture_id: Some(capture.id.clone()),
        stamp: SyncStamp::legacy(),
    };
    engine.save_task(&mut db, &mut task).unwrap();

    // Trash is visibility-only (shells hide linked tasks);
    // the task row itself is untouched and survives restore.
    engine.trash_capture(&mut db, &mut capture).unwrap();
    assert_eq!(db.list_tasks(10).unwrap().len(), 1);
    engine.restore_capture(&mut db, &mut capture).unwrap();
    assert_eq!(db.list_tasks(10).unwrap().len(), 1);

    // Permanent purge tombstones the linked task (synced), so
    // it cannot outlive its capture as a visible orphan.
    engine.trash_capture(&mut db, &mut capture).unwrap();
    engine.delete_capture(&mut db, &mut capture).unwrap();
    assert!(db.list_tasks(10).unwrap().is_empty());
    assert!(
        db.local_stamp(EntityKind::Task, &task.id.to_string())
            .unwrap()
            .unwrap()
            .deleted,
        "linked task is tombstoned, not erased"
    );
}

#[test]
fn applying_with_the_wrong_vault_fails_without_logging() {
    let mut db = Database::open_in_memory().unwrap();
    let (mut engine, _) = node(&mut db);
    let mut capture = Capture::note("secret", "text", SyncStamp::legacy());
    let event = engine.save_capture(&mut db, &mut capture).unwrap();

    let mut other_db = Database::open_in_memory().unwrap();
    let (mut other, _) = node(&mut other_db);
    let outcome = other.apply(&mut other_db, &event);
    assert!(matches!(outcome, Err(EngineError::Sync(_))));
    assert_eq!(other_db.last_event_seq().unwrap(), 0);
}

#[test]
fn a_duplicate_is_ignored_and_a_stale_event_is_still_logged() {
    let vault = VaultKey::generate();
    let mut db = Database::open_in_memory().unwrap();
    let mut engine = node_with(&mut db, &vault);
    let mut capture = Capture::note("shared", "text", SyncStamp::legacy());
    let event = engine.save_capture(&mut db, &mut capture).unwrap();

    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    assert!(matches!(
        peer.apply(&mut peer_db, &event),
        Ok(ApplyOutcome::Applied)
    ));
    assert!(matches!(
        peer.apply(&mut peer_db, &event),
        Ok(ApplyOutcome::Duplicate)
    ));

    // Peer edits the capture, so the phone's older stamp is now behind.
    let mut edited = peer_db.capture(&capture.id).unwrap().unwrap();
    edited.body = "peer edit".to_string();
    peer.save_capture(&mut peer_db, &mut edited).unwrap();

    // A *new* event id carrying the older stamp resolves as stale, and is
    // still recorded so it never has to be decoded again.
    let older = SyncEvent::capture_upsert(&vault, &capture).unwrap();
    let outcome = peer.apply(&mut peer_db, &older);
    assert!(
        matches!(outcome, Ok(ApplyOutcome::Stale)),
        "older stamp should be stale: {outcome:?}"
    );
    assert_eq!(peer_db.last_event_seq().unwrap(), 3);
    assert_eq!(
        peer_db.capture(&capture.id).unwrap().unwrap().body,
        "peer edit"
    );
}

#[test]
fn user_and_ai_edits_both_survive_sync_in_either_order() {
    let vault = VaultKey::generate();
    let mut phone_db = Database::open_in_memory().unwrap();
    let mut desktop_db = Database::open_in_memory().unwrap();
    let mut phone = node_with(&mut phone_db, &vault);
    let mut desktop = node_with(&mut desktop_db, &vault);

    let mut capture = Capture::note("Shared", "original", SyncStamp::legacy());
    phone.save_capture(&mut phone_db, &mut capture).unwrap();
    let shared = phone_db.capture(&capture.id).unwrap().unwrap();
    desktop
        .apply(
            &mut desktop_db,
            &SyncEvent::capture_upsert(&vault, &shared).unwrap(),
        )
        .unwrap();

    // Phone edits user fields; desktop enriches AI fields from its
    // now-stale copy — the concurrent case ADR-0005 exists for.
    let mut phone_copy = phone_db.capture(&capture.id).unwrap().unwrap();
    phone_copy.body = "phone edit".to_string();
    // Links are USER group (ADR-0005 correction): the phone pasted this
    // URL itself; the desktop AI template below carries a competing
    // link that enrichment must ignore.
    phone_copy.links = vec![crate::domain::CaptureLink {
        url: "https://example.com/phone".to_string(),
        title: "Phone".to_string(),
        domain: "example.com".to_string(),
    }];
    phone.save_capture(&mut phone_db, &mut phone_copy).unwrap();

    let mut template = desktop_db.capture(&capture.id).unwrap().unwrap();
    template.summary = "AI summary".to_string();
    template.transcript = Some("the transcript".to_string());
    template.links = vec![crate::domain::CaptureLink {
        url: "https://example.com/desktop".to_string(),
        title: "Desktop".to_string(),
        domain: "example.com".to_string(),
    }];
    desktop.enrich_capture(&mut desktop_db, &template).unwrap();

    // Exchange everything both ways (duplicates are ignored).
    for event in phone.outbound(&phone_db, 0, 256).unwrap().events {
        desktop.apply(&mut desktop_db, &event).unwrap();
    }
    for event in desktop.outbound(&desktop_db, 0, 256).unwrap().events {
        phone.apply(&mut phone_db, &event).unwrap();
    }

    let phone_row = phone_db.capture(&capture.id).unwrap().unwrap();
    let desktop_row = desktop_db.capture(&capture.id).unwrap().unwrap();
    assert_eq!(phone_row, desktop_row, "both groups converge identically");
    assert_eq!(phone_row.body, "phone edit", "user edit survives");
    assert_eq!(phone_row.summary, "AI summary", "AI enrichment survives");
    assert_eq!(phone_row.links.len(), 1);
    assert_eq!(
        phone_row.links[0].url, "https://example.com/phone",
        "user-pasted link survives AI enrichment"
    );
}

#[test]
fn plain_save_preserves_ai_fields_from_stale_copy() {
    let vault = VaultKey::generate();
    let mut db = Database::open_in_memory().unwrap();
    let mut engine = node_with(&mut db, &vault);
    let mut capture = Capture::note("T", "body", SyncStamp::legacy());
    engine.save_capture(&mut db, &mut capture).unwrap();

    let stale = db.capture(&capture.id).unwrap().unwrap();
    let mut template = stale.clone();
    template.summary = "enriched".to_string();
    engine.enrich_capture(&mut db, &template).unwrap();

    // Saving the stale copy with a body edit must not clobber AI fields.
    let mut edit = stale;
    edit.body = "new body".to_string();
    engine.save_capture(&mut db, &mut edit).unwrap();
    let stored = db.capture(&capture.id).unwrap().unwrap();
    assert_eq!(stored.body, "new body");
    assert_eq!(stored.summary, "enriched");
}

#[test]
fn header_stamp_overrides_a_disagreeing_payload_stamp() {
    let vault = VaultKey::generate();
    let device = DeviceId::generate();
    let mut db = Database::open_in_memory().unwrap();
    let mut engine = SyncEngine::load(&mut db, device.clone(), vault.clone()).unwrap();
    let mut capture = Capture::note("honest", "text", SyncStamp::legacy());
    let mut event = engine.save_capture(&mut db, &mut capture).unwrap();

    // Re-seal the same event with a payload claiming an absurd stamp. The
    // header must win, so a buggy peer cannot smuggle a stamp into the row.
    let forged = Capture {
        stamp: SyncStamp {
            hlc: Hlc::new(1, 0),
            device: DeviceId::parse("ffffffffffffffff").unwrap(),
            deleted: false,
        },
        ..capture.clone()
    };
    event.payload = SealedEnvelope::seal(
        &vault,
        &event_aad(&device, &event.event_id),
        &serde_json::to_vec(&forged).unwrap(),
    )
    .unwrap();

    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = SyncEngine::load(&mut peer_db, DeviceId::generate(), vault).unwrap();
    let outcome = peer.apply(&mut peer_db, &event);
    assert!(
        matches!(outcome, Ok(ApplyOutcome::Applied)),
        "header-wins apply failed: {outcome:?}"
    );
    let applied = peer_db.capture(&capture.id).unwrap().unwrap();
    assert_eq!(applied.stamp.hlc, event.hlc);
    assert_eq!(applied.stamp.device, event.device_id);
    assert_eq!(applied.body, "text");
}

#[test]
fn sync_prefs_default_on_and_converge_by_hlc_lww() {
    let vault = VaultKey::generate();
    let mut db_a = Database::open_in_memory().unwrap();
    let mut db_b = Database::open_in_memory().unwrap();
    let mut a = node_with(&mut db_a, &vault);
    let mut b = node_with(&mut db_b, &vault);

    // Defaults before any write, on both devices.
    for db in [&db_a, &db_b] {
        let prefs = db.sync_prefs().unwrap();
        assert!(prefs.sync_images && prefs.sync_audio && !prefs.allow_relay);
        assert_eq!(prefs.stamp, SyncStamp::legacy());
    }

    // A flips images off and relay on; the singleton event syncs to B.
    let mut prefs_a = SyncPrefs::defaults();
    prefs_a.sync_images = false;
    prefs_a.allow_relay = true;
    let event = a.save_sync_prefs(&mut db_a, &mut prefs_a).unwrap();
    assert_eq!(event.entity_kind, EntityKind::SyncPrefs);
    assert_eq!(event.entity_id, crate::domain::SYNC_PREFS_ENTITY_ID);
    // The event survives the store round-trip as SyncPrefs
    // (migration 0008's entity_kind CHECK spells it via the
    // singleton id) and pages out to peers.
    let paged = db_a.events_since(0, 10).unwrap();
    assert!(paged.iter().any(|e| e.entity_kind == EntityKind::SyncPrefs));
    assert!(matches!(
        b.apply(&mut db_b, &event).unwrap(),
        ApplyOutcome::Applied
    ));
    let prefs_b = db_b.sync_prefs().unwrap();
    assert!(!prefs_b.sync_images && prefs_b.sync_audio && prefs_b.allow_relay);
    assert_eq!(prefs_b.stamp, prefs_a.stamp);

    // B flips a newer write back on (relay off); replaying A's older
    // event is stale and changes nothing.
    let mut prefs_b2 = db_b.sync_prefs().unwrap();
    prefs_b2.sync_images = true;
    prefs_b2.allow_relay = false;
    let event_b = b.save_sync_prefs(&mut db_b, &mut prefs_b2).unwrap();
    a.apply(&mut db_a, &event_b).unwrap();
    b.apply(&mut db_b, &event).unwrap();
    assert!(db_a.sync_prefs().unwrap().sync_images);
    assert!(db_b.sync_prefs().unwrap().sync_images);
    assert!(!db_a.sync_prefs().unwrap().allow_relay);
    assert!(!db_b.sync_prefs().unwrap().allow_relay);
}

#[test]
fn backfill_audio_blobs_hashes_existing_recordings_once() {
    let mut db = Database::open_in_memory().unwrap();
    let (mut engine, _) = node(&mut db);
    let base = std::env::temp_dir().join(format!("essencia-backfill-test-{}", std::process::id()));
    let audio_dir = base.join("audio");
    let blob_dir = base.join("blobs");
    std::fs::create_dir_all(&audio_dir).unwrap();
    let wav = audio_dir.join("memo.wav");
    std::fs::write(&wav, b"RIFFfake-wav-bytes").unwrap();

    // A pre-backfill voice capture: local path, no asset.
    let mut capture = Capture::voice(
        "memo",
        wav.to_string_lossy().into_owned(),
        SyncStamp::legacy(),
    );
    engine.save_capture(&mut db, &mut capture).unwrap();
    assert!(capture.audio_asset.is_none());

    let count = engine.backfill_audio_blobs(&mut db, &blob_dir).unwrap();
    assert_eq!(count, 1);
    let stored = db.capture(&capture.id).unwrap().unwrap();
    let hash = stored.audio_asset.clone().expect("asset backfilled");
    assert_eq!(hash, crate::crypto::content_hash(b"RIFFfake-wav-bytes"));
    assert_eq!(
        std::fs::read(blob_dir.join(&hash)).unwrap(),
        b"RIFFfake-wav-bytes"
    );
    // Idempotent: a second pass backfills nothing new.
    assert_eq!(engine.backfill_audio_blobs(&mut db, &blob_dir).unwrap(), 0);
    let _ = std::fs::remove_dir_all(&base);
}

#[test]
fn batch_outcome_counts_every_event() {
    let vault = VaultKey::generate();
    let mut db = Database::open_in_memory().unwrap();
    let mut engine = node_with(&mut db, &vault);
    let mut a = Capture::note("a", "a", SyncStamp::legacy());
    let mut b = Capture::note("b", "b", SyncStamp::legacy());
    engine.save_capture(&mut db, &mut a).unwrap();
    engine.save_capture(&mut db, &mut b).unwrap();

    let batch = engine.outbound(&db, 0, DEFAULT_BATCH_LIMIT).unwrap();
    assert_eq!(batch.len(), 2);

    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let outcome = peer.apply_batch(&mut peer_db, &batch).unwrap();
    assert_eq!(outcome.failed, Vec::new());
    assert_eq!(outcome.applied, 2);
    assert_eq!(outcome.total(), 2);

    let again = peer.apply_batch(&mut peer_db, &batch).unwrap();
    assert_eq!(again.duplicate, 2);
    assert_eq!(again.applied, 0);
}

#[test]
fn ingest_rejects_malformed_header_entity_id() {
    let vault = VaultKey::generate();
    let capture_id;
    let (_db, mut event) = {
        let mut db = Database::open_in_memory().unwrap();
        let mut engine = node_with(&mut db, &vault);
        let mut capture = Capture::note("a", "a", SyncStamp::legacy());
        engine.save_capture(&mut db, &mut capture).unwrap();
        capture_id = capture.id.clone();
        let batch = engine.outbound(&db, 0, DEFAULT_BATCH_LIMIT).unwrap();
        (db, batch.events.into_iter().next().unwrap())
    };
    event.entity_id = "not-a-uuid".into();
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let batch = EventBatch::new(DeviceId::generate(), vec![event]);
    let outcome = peer.apply_batch(&mut peer_db, &batch).unwrap();
    assert_eq!(outcome.applied, 0);
    assert_eq!(outcome.failed.len(), 1);
    assert!(peer_db.capture(&capture_id).unwrap().is_none());
    // Ack-past made visible: the failure is remembered for
    // Settings > Sync, then clearable.
    let remembered = peer_db.sync_failures().unwrap();
    assert_eq!(remembered.len(), 1);
    assert!(remembered[0].1.contains("invalid sync event"));
    peer_db.clear_sync_failures().unwrap();
    assert!(peer_db.sync_failures().unwrap().is_empty());
}

#[test]
fn ingest_rejects_header_payload_mismatch_and_noncanonical_id() {
    let vault = VaultKey::generate();
    for mutated in [
        crate::ids::EntityId::new().to_string(),
        "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA".to_string(),
    ] {
        let mut db = Database::open_in_memory().unwrap();
        let mut engine = node_with(&mut db, &vault);
        let mut capture = Capture::note("a", "a", SyncStamp::legacy());
        engine.save_capture(&mut db, &mut capture).unwrap();
        let capture_id = capture.id.clone();
        let mut batch = engine.outbound(&db, 0, DEFAULT_BATCH_LIMIT).unwrap();
        batch.events[0].entity_id = mutated;
        let mut peer_db = Database::open_in_memory().unwrap();
        let mut peer = node_with(&mut peer_db, &vault);
        let outcome = peer.apply_batch(&mut peer_db, &batch).unwrap();
        assert_eq!(outcome.applied, 0);
        assert_eq!(outcome.failed.len(), 1);
        assert!(peer_db.capture(&capture_id).unwrap().is_none());
    }
}

#[test]
fn ingest_rejects_bad_blob_hash() {
    let vault = VaultKey::generate();
    let mut db = Database::open_in_memory().unwrap();
    let mut engine = node_with(&mut db, &vault);
    let mut capture = Capture::note("a", "a", SyncStamp::legacy());
    capture.image_asset = Some("../escape".into());
    engine.save_capture(&mut db, &mut capture).unwrap();
    let capture_id = capture.id.clone();
    let batch = engine.outbound(&db, 0, DEFAULT_BATCH_LIMIT).unwrap();
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let outcome = peer.apply_batch(&mut peer_db, &batch).unwrap();
    assert_eq!(outcome.applied, 0);
    assert_eq!(outcome.failed.len(), 1);
    assert!(peer_db.capture(&capture_id).unwrap().is_none());
}

fn sample_task(id: crate::ids::EntityId, title: &str, stamp: SyncStamp) -> Task {
    Task {
        id,
        source_id: "local".to_string(),
        title: title.to_string(),
        due_at: None,
        due_label: String::new(),
        status: crate::domain::TaskStatus::Upcoming,
        capture_id: None,
        stamp,
    }
}

fn sample_collection(id: crate::ids::EntityId, name: &str, stamp: SyncStamp) -> Collection {
    Collection {
        id,
        source_id: "local".to_string(),
        name: name.to_string(),
        kind: crate::domain::CollectionKind::Manual,
        rule: None,
        stamp,
    }
}

/// A stamp far behind any locally ticked one, so events carrying
/// it resolve as stale against a locally saved row.
fn old_stamp() -> SyncStamp {
    SyncStamp {
        hlc: Hlc::new(1_700_000_000_000, 0),
        device: DeviceId::generate(),
        deleted: false,
    }
}

#[test]
fn wrong_vault_stale_task_fails_unlogged_and_genuine_retry_is_stale() {
    let vault = VaultKey::generate();
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let mut local = sample_task(
        crate::ids::EntityId::new(),
        "peer edit",
        SyncStamp::legacy(),
    );
    peer.save_task(&mut peer_db, &mut local).unwrap();

    // A stale copy of the same task, re-sealed under a wrong
    // vault: same header, same event_id, unopenable payload.
    let genuine = SyncEvent::task_upsert(
        &vault,
        &sample_task(local.id.clone(), "old copy", old_stamp()),
    )
    .unwrap();
    let tampered = genuine.reseal(&vault, &VaultKey::generate()).unwrap();

    let clock_before = peer.last_hlc();
    let seq_before = peer_db.last_event_seq().unwrap();
    let outcome = peer.apply(&mut peer_db, &tampered);
    assert!(
        matches!(outcome, Err(EngineError::Sync(_))),
        "wrong-vault stale task must fail, not log as stale: {outcome:?}"
    );
    assert_eq!(peer_db.last_event_seq().unwrap(), seq_before);
    assert_eq!(peer.last_hlc(), clock_before, "clock must not advance");

    // The genuine event under the same event_id is not a
    // duplicate: it resolves as stale and is logged.
    assert_eq!(
        peer.apply(&mut peer_db, &genuine).unwrap(),
        ApplyOutcome::Stale
    );
    assert_eq!(peer_db.last_event_seq().unwrap(), seq_before + 1);
    assert_eq!(
        peer.apply(&mut peer_db, &genuine).unwrap(),
        ApplyOutcome::Duplicate
    );
    let row = peer_db
        .task(&local.id)
        .unwrap()
        .expect("local task row survives");
    assert_eq!(row.title, "peer edit");
}

#[test]
fn wrong_vault_stale_collection_fails_unlogged_and_genuine_retry_is_stale() {
    let vault = VaultKey::generate();
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let mut local = sample_collection(
        crate::ids::EntityId::new(),
        "peer edit",
        SyncStamp::legacy(),
    );
    peer.save_collection(&mut peer_db, &mut local).unwrap();

    let genuine = SyncEvent::collection_upsert(
        &vault,
        &sample_collection(local.id.clone(), "old copy", old_stamp()),
    )
    .unwrap();
    let tampered = genuine.reseal(&vault, &VaultKey::generate()).unwrap();

    let clock_before = peer.last_hlc();
    let seq_before = peer_db.last_event_seq().unwrap();
    let outcome = peer.apply(&mut peer_db, &tampered);
    assert!(
        matches!(outcome, Err(EngineError::Sync(_))),
        "wrong-vault stale collection must fail, not log as stale: {outcome:?}"
    );
    assert_eq!(peer_db.last_event_seq().unwrap(), seq_before);
    assert_eq!(peer.last_hlc(), clock_before, "clock must not advance");

    assert_eq!(
        peer.apply(&mut peer_db, &genuine).unwrap(),
        ApplyOutcome::Stale
    );
    assert_eq!(peer_db.last_event_seq().unwrap(), seq_before + 1);
    assert_eq!(
        peer.apply(&mut peer_db, &genuine).unwrap(),
        ApplyOutcome::Duplicate
    );
}

#[test]
fn stale_space_event_mismatch_and_wrong_vault_sync_prefs_fail_unlogged() {
    let vault = VaultKey::generate();

    // SpaceEvent: header targets the newer local row (stale),
    // payload carries a different id.
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let mut local = SpaceEvent {
        id: crate::ids::EntityId::new(),
        source_id: "local".to_string(),
        title: "peer edit".to_string(),
        time_label: String::new(),
        location: String::new(),
        stamp: SyncStamp::legacy(),
    };
    peer.save_space_event(&mut peer_db, &mut local).unwrap();
    let mut mismatched = SyncEvent::space_event_upsert(
        &vault,
        &SpaceEvent {
            id: crate::ids::EntityId::new(),
            ..local.clone()
        },
    )
    .unwrap();
    mismatched.hlc = old_stamp().hlc;
    mismatched.entity_id = local.id.to_string();
    let clock_before = peer.last_hlc();
    let seq_before = peer_db.last_event_seq().unwrap();
    assert!(matches!(
        peer.apply(&mut peer_db, &mismatched),
        Err(EngineError::Sync(SyncError::Invalid(
            "header/payload id mismatch"
        )))
    ));
    assert_eq!(peer_db.last_event_seq().unwrap(), seq_before);
    assert_eq!(peer.last_hlc(), clock_before);

    // SyncPrefs: stale singleton event sealed under a wrong vault.
    let mut prefs_db = Database::open_in_memory().unwrap();
    let mut prefs_peer = node_with(&mut prefs_db, &vault);
    let mut prefs = SyncPrefs::defaults();
    prefs_peer
        .save_sync_prefs(&mut prefs_db, &mut prefs)
        .unwrap();
    let mut stale_prefs = SyncPrefs::defaults();
    stale_prefs.stamp = old_stamp();
    let genuine = SyncEvent::sync_prefs_upsert(&vault, &stale_prefs).unwrap();
    let tampered = genuine.reseal(&vault, &VaultKey::generate()).unwrap();
    let clock_before = prefs_peer.last_hlc();
    let seq_before = prefs_db.last_event_seq().unwrap();
    assert!(matches!(
        prefs_peer.apply(&mut prefs_db, &tampered),
        Err(EngineError::Sync(_))
    ));
    assert_eq!(prefs_db.last_event_seq().unwrap(), seq_before);
    assert_eq!(prefs_peer.last_hlc(), clock_before);
    assert_eq!(
        prefs_peer.apply(&mut prefs_db, &genuine).unwrap(),
        ApplyOutcome::Stale
    );
}

fn task_event_at(vault: &VaultKey, wall: u64) -> SyncEvent {
    let stamp = SyncStamp {
        hlc: Hlc::new(wall, 0),
        device: DeviceId::generate(),
        deleted: false,
    };
    SyncEvent::task_upsert(
        vault,
        &sample_task(crate::ids::EntityId::new(), "timed", stamp),
    )
    .unwrap()
}

#[test]
fn far_future_events_are_rejected_without_logging_or_clock_advance() {
    let vault = VaultKey::generate();
    for wall in [wall_ms() + 2 * MAX_REMOTE_HLC_DRIFT_MS, u64::MAX] {
        let mut peer_db = Database::open_in_memory().unwrap();
        let mut peer = node_with(&mut peer_db, &vault);
        let outcome = peer.apply(&mut peer_db, &task_event_at(&vault, wall));
        assert!(
            matches!(
                outcome,
                Err(EngineError::Sync(SyncError::Invalid(
                    "hlc too far in future"
                )))
            ),
            "wall {wall} must be rejected: {outcome:?}"
        );
        assert_eq!(peer_db.last_event_seq().unwrap(), 0);
        assert_eq!(peer.last_hlc(), Hlc::ZERO);
        assert!(peer_db.meta(META_LAST_HLC).unwrap().is_none());
    }

    // The AI-group header stamp is bound by the same rule.
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let capture = Capture::note("a", "b", old_stamp());
    let mut event = SyncEvent::capture_upsert(&vault, &capture).unwrap();
    event.ai_hlc = Some(Hlc::new(wall_ms() + 2 * MAX_REMOTE_HLC_DRIFT_MS, 0));
    event.ai_device = Some(DeviceId::generate());
    assert!(matches!(
        peer.apply(&mut peer_db, &event),
        Err(EngineError::Sync(SyncError::Invalid(
            "hlc too far in future"
        )))
    ));
    assert_eq!(peer_db.last_event_seq().unwrap(), 0);
    assert_eq!(peer.last_hlc(), Hlc::ZERO);

    // Inside the bound a fast peer still applies and is observed.
    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let fast = task_event_at(&vault, wall_ms() + MAX_REMOTE_HLC_DRIFT_MS / 2);
    assert_eq!(
        peer.apply(&mut peer_db, &fast).unwrap(),
        ApplyOutcome::Applied
    );
    assert!(peer.last_hlc() > fast.hlc);
}

#[test]
fn drift_bound_is_exactly_one_day_at_the_boundary() {
    let vault = VaultKey::generate();
    let now = 1_700_000_000_000;
    let mut event = task_event_at(&vault, now + MAX_REMOTE_HLC_DRIFT_MS);
    assert!(validate_event_header_at(&event, now).is_ok());
    event.hlc = Hlc::new(now + MAX_REMOTE_HLC_DRIFT_MS + 1, 0);
    assert!(matches!(
        validate_event_header_at(&event, now),
        Err(SyncError::Invalid("hlc too far in future"))
    ));
    event.hlc = Hlc::new(now, 0);
    event.ai_hlc = Some(Hlc::new(now + MAX_REMOTE_HLC_DRIFT_MS, 0));
    assert!(validate_event_header_at(&event, now).is_ok());
    event.ai_hlc = Some(Hlc::new(now + MAX_REMOTE_HLC_DRIFT_MS + 1, 0));
    assert!(matches!(
        validate_event_header_at(&event, now),
        Err(SyncError::Invalid("hlc too far in future"))
    ));
}

#[test]
fn a_far_future_event_does_not_block_its_batch() {
    let vault = VaultKey::generate();
    let now = wall_ms();
    let genuine_task = task_event_at(&vault, now);
    let poison = task_event_at(&vault, now + 2 * MAX_REMOTE_HLC_DRIFT_MS);
    let capture_stamp = SyncStamp {
        hlc: Hlc::new(now, 1),
        device: DeviceId::generate(),
        deleted: false,
    };
    let genuine_capture =
        SyncEvent::capture_upsert(&vault, &Capture::note("a", "b", capture_stamp)).unwrap();
    let batch = EventBatch::new(
        DeviceId::generate(),
        vec![genuine_task, poison.clone(), genuine_capture],
    );

    let mut peer_db = Database::open_in_memory().unwrap();
    let mut peer = node_with(&mut peer_db, &vault);
    let outcome = peer.apply_batch(&mut peer_db, &batch).unwrap();
    assert_eq!(outcome.applied, 2, "batch-mates on both sides apply");
    assert_eq!(outcome.failed.len(), 1);
    assert_eq!(outcome.failed[0].event_id, poison.event_id.to_string());
    assert!(outcome.failed[0].reason.contains("hlc too far in future"));
    assert_eq!(outcome.total(), 3);
    assert_eq!(peer_db.last_event_seq().unwrap(), 2, "poison not logged");
    assert!(
        peer.last_hlc().wall_ms < now + MAX_REMOTE_HLC_DRIFT_MS,
        "clock not dragged into the poison future: {:?}",
        peer.last_hlc()
    );
    assert_eq!(peer_db.sync_failures().unwrap().len(), 1);

    // Re-delivery: genuine events dedupe, the poison event is
    // still not logged (it can apply once clocks agree).
    let again = peer.apply_batch(&mut peer_db, &batch).unwrap();
    assert_eq!(again.duplicate, 2);
    assert_eq!(again.failed.len(), 1);
    assert_eq!(peer_db.last_event_seq().unwrap(), 2);
}
