//! Convergence tests: two devices, one vault key, hand-delivered batches.
//! Requires the `store` feature (engine + rusqlite Database).
#![cfg(feature = "store")]
//!
//! No sockets and no Android here on purpose — the engine is a pure function of
//! (event, local stamp, store), so these tests prove the sync rules the real
//! `iroh` transport will rely on.

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, SyncStamp, Task, TaskStatus};
use essencia_core::engine::{BatchOutcome, DEFAULT_BATCH_LIMIT, SyncEngine};
use essencia_core::hlc::Hlc;
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::store::Database;
use essencia_core::sync::EntityKind;

/// One device: its database plus the engine driving it.
struct Node {
    db: Database,
    engine: SyncEngine,
}

impl Node {
    fn new(vault: &VaultKey) -> Self {
        Self::resume(
            Database::open_in_memory().expect("in-memory db opens"),
            vault,
        )
    }

    /// Loads an engine over an existing database, resuming its clock.
    fn resume(db: Database, vault: &VaultKey) -> Self {
        let mut db = db;
        let engine = SyncEngine::load(&mut db, DeviceId::generate(), vault.clone())
            .expect("engine loads on a migrated database");
        Self { db, engine }
    }

    fn note(&mut self, title: &str, body: &str) -> Capture {
        let mut capture = Capture::note(title, body, SyncStamp::legacy());
        self.engine
            .save_capture(&mut self.db, &mut capture)
            .expect("local save");
        capture
    }

    /// Applies the sender's whole log (duplicates are skipped by event id).
    fn absorb(&mut self, sender: &Node) -> BatchOutcome {
        let batch = sender
            .engine
            .outbound(&sender.db, 0, DEFAULT_BATCH_LIMIT)
            .expect("outbound batch");
        self.engine
            .apply_batch(&mut self.db, &batch)
            .expect("batch applies")
    }
}

#[test]
fn forward_sync_copies_captures_and_tasks() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);
    let mut desktop = Node::new(&vault);

    let first = phone.note("Kettle", "boil water first");
    let second = phone.note("Kafka", "consumer group rebalance");
    let mut task = Task {
        id: EntityId::new(),
        source_id: "local".to_string(),
        title: "Boil water".to_string(),
        due_at: None,
        due_label: "tonight".to_string(),
        status: TaskStatus::Upcoming,
        capture_id: Some(first.id.clone()),
        stamp: SyncStamp::legacy(),
    };
    phone.engine.save_task(&mut phone.db, &mut task).unwrap();

    let outcome = desktop.absorb(&phone);
    assert_eq!(outcome.applied, 3);
    assert_eq!(outcome.failed, Vec::new());

    assert_eq!(desktop.db.search("kettle", 8).unwrap().len(), 1);
    assert_eq!(desktop.db.search("kafka", 8).unwrap().len(), 1);
    let copied = desktop.db.capture(&second.id).unwrap().expect("copied row");
    assert_eq!(copied.body, "consumer group rebalance");
    assert_eq!(copied.stamp, second.stamp);
    assert_eq!(
        desktop
            .db
            .local_stamp(EntityKind::Capture, &first.id.to_string())
            .unwrap()
            .expect("stamped row")
            .device,
        phone.engine.device().clone()
    );

    // Re-delivering the same log changes nothing.
    let again = desktop.absorb(&phone);
    assert_eq!(again.applied, 0);
    assert_eq!(again.duplicate, 3);
}

#[test]
fn concurrent_edits_converge_on_one_winner() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);
    let mut desktop = Node::new(&vault);

    let shared = phone.note("Shared note", "original");
    assert_eq!(desktop.absorb(&phone).applied, 1);

    // Both devices edit the same capture with no sync in between.
    let mut phone_copy = phone.db.capture(&shared.id).unwrap().unwrap();
    phone_copy.body = "phone edit".to_string();
    phone
        .engine
        .save_capture(&mut phone.db, &mut phone_copy)
        .unwrap();

    let mut desktop_copy = desktop.db.capture(&shared.id).unwrap().unwrap();
    desktop_copy.body = "desktop edit".to_string();
    desktop
        .engine
        .save_capture(&mut desktop.db, &mut desktop_copy)
        .unwrap();

    // Exchange in both directions; exactly one edit ends up winning.
    let desktop_pulled = desktop.absorb(&phone);
    let phone_pulled = phone.absorb(&desktop);

    let phone_row = phone.db.capture(&shared.id).unwrap().unwrap();
    let desktop_row = desktop.db.capture(&shared.id).unwrap().unwrap();
    assert_eq!(phone_row, desktop_row, "both devices hold the same row");
    assert_eq!(
        desktop_pulled.applied + phone_pulled.applied,
        1,
        "exactly one of the two edits wins"
    );
    assert!(
        phone_row.body == "phone edit" || phone_row.body == "desktop edit",
        "the winner is one of the two real edits"
    );
}

#[test]
fn deletes_propagate_as_tombstones_in_both_directions() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);
    let mut desktop = Node::new(&vault);

    let capture = phone.note("Temporary", "will be deleted");
    assert_eq!(desktop.absorb(&phone).applied, 1);

    let mut row = phone.db.capture(&capture.id).unwrap().unwrap();
    phone
        .engine
        .delete_capture(&mut phone.db, &mut row)
        .unwrap();
    assert_eq!(desktop.absorb(&phone).applied, 1);
    assert!(desktop.db.capture(&capture.id).unwrap().is_none());
    assert_eq!(desktop.db.search("Temporary", 8).unwrap().len(), 0);

    // The tombstone travels back; the phone keeps its own view.
    assert_eq!(phone.absorb(&desktop).duplicate, 2);
    assert!(phone.db.capture(&capture.id).unwrap().is_none());
}

#[test]
fn a_fast_peer_clock_is_observed_and_never_wins_forever() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);

    // Desktop's persisted clock is an hour fast — inside the
    // MAX_REMOTE_HLC_DRIFT_MS (24 h) ingest bound, so its events
    // are accepted and observed. (Beyond the bound they are
    // rejected per-event; see the engine far-future tests.)
    let now_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .expect("system clock after epoch")
        .as_millis() as u64;
    let mut desktop_db = Database::open_in_memory().unwrap();
    desktop_db
        .set_meta(
            essencia_core::engine::META_LAST_HLC,
            &Hlc::new(now_ms + 3_600_000, 0).encode(),
        )
        .unwrap();
    let mut desktop = Node::resume(desktop_db, &vault);

    let shared = phone.note("Skew", "from phone");
    desktop.absorb(&phone);
    let mut desktop_row = desktop.db.capture(&shared.id).unwrap().unwrap();
    desktop_row.body = "desktop edit with fast clock".to_string();
    desktop
        .engine
        .save_capture(&mut desktop.db, &mut desktop_row)
        .unwrap();

    // The phone accepts the skewed edit and moves its clock past it…
    assert_eq!(phone.absorb(&desktop).applied, 1);
    assert_eq!(
        phone.db.capture(&shared.id).unwrap().unwrap().body,
        "desktop edit with fast clock"
    );
    assert!(phone.engine.last_hlc() > desktop_row.stamp.hlc);

    // …so the phone's next local edit wins rather than being clobbered forever.
    let mut row = phone.db.capture(&shared.id).unwrap().unwrap();
    row.body = "phone edits again".to_string();
    phone.engine.save_capture(&mut phone.db, &mut row).unwrap();
    assert_eq!(desktop.absorb(&phone).applied, 1);
    assert_eq!(
        desktop.db.capture(&shared.id).unwrap().unwrap().body,
        "phone edits again"
    );
}

fn unit_embedding(axis: usize) -> Vec<u8> {
    let mut vec = vec![0.0_f32; essencia_core::diarization::EMBEDDING_DIM];
    vec[axis] = 1.0;
    essencia_core::diarization::encode_embedding(&vec).unwrap()
}

#[test]
fn speaker_profile_lifecycle_and_tombstone_zeroes_bytes() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);
    let mut desktop = Node::new(&vault);

    let emb_a = unit_embedding(0);
    let (profile_id, _ev) = phone
        .engine
        .remember_speaker_voice(
            &mut phone.db,
            None,
            "Alice",
            false,
            &emb_a,
            "2026-12-30T10:00:00",
        )
        .unwrap();
    assert_eq!(desktop.absorb(&phone).applied, 1);
    let on_desktop = desktop.db.list_speaker_profiles().unwrap();
    assert_eq!(on_desktop.len(), 1);
    assert_eq!(on_desktop[0].display_name, "Alice");
    assert_eq!(on_desktop[0].sample_count, 1);

    // Rename propagates.
    phone
        .engine
        .rename_speaker_profile(
            &mut phone.db,
            &profile_id,
            "Alice Chen",
            "2026-12-30T10:01:00",
        )
        .unwrap();
    assert_eq!(desktop.absorb(&phone).applied, 1);
    assert_eq!(
        desktop.db.list_speaker_profiles().unwrap()[0].display_name,
        "Alice Chen"
    );

    // Running-average merge increments sample_count and updates embedding.
    let emb_b = unit_embedding(1);
    phone
        .engine
        .remember_speaker_voice(
            &mut phone.db,
            Some(&profile_id),
            "Alice Chen",
            false,
            &emb_b,
            "2026-12-30T10:02:00",
        )
        .unwrap();
    assert_eq!(desktop.absorb(&phone).applied, 1);
    let merged = desktop.db.list_speaker_profiles().unwrap();
    assert_eq!(merged[0].sample_count, 2);
    assert_ne!(merged[0].embedding_blob, emb_a);

    // Forget/tombstone zeroes voiceprint bytes on BOTH wire and receiver.
    let tombstone_ev = phone
        .engine
        .delete_speaker_profile(&mut phone.db, &profile_id, "2026-12-30T10:03:00")
        .unwrap()
        .expect("tombstone event");
    let opened: essencia_core::domain::SyncedSpeakerProfile = tombstone_ev.open(&vault).unwrap();
    assert!(opened.embedding_b64.is_empty());
    assert!(!opened.is_self);

    assert_eq!(desktop.absorb(&phone).applied, 1);
    assert!(desktop.db.list_speaker_profiles().unwrap().is_empty());
    let raw = desktop
        .db
        .speaker_profile_raw(profile_id.as_str())
        .unwrap()
        .expect("tombstone row kept");
    assert!(raw.deleted);
    assert!(!raw.is_self);
    assert!(raw.embedding_blob.is_empty());
}

#[test]
fn concurrent_speaker_self_slot_converges_in_both_orders() {
    let vault = VaultKey::generate();
    let dev_low = DeviceId::parse("1111111111111111").unwrap();
    let dev_high = DeviceId::parse("2222222222222222").unwrap();
    let fixed_hlc = Hlc::new(1_700_000_500_000, 0);
    let id_a = EntityId::new();
    let id_b = EntityId::new();

    let prof_a = essencia_core::domain::SyncedSpeakerProfile {
        id: id_a.clone(),
        display_name: "Phone Me".to_string(),
        is_self: true,
        embedding_b64: essencia_core::domain::SyncedSpeakerProfile::encode_embedding_b64(
            &unit_embedding(2),
        ),
        sample_count: 1,
        updated_at: "2026-12-30T10:00:00".to_string(),
        stamp: SyncStamp {
            hlc: fixed_hlc,
            device: dev_low.clone(),
            deleted: false,
        },
    };
    let prof_b = essencia_core::domain::SyncedSpeakerProfile {
        id: id_b.clone(),
        display_name: "Desktop Me".to_string(),
        is_self: true,
        embedding_b64: essencia_core::domain::SyncedSpeakerProfile::encode_embedding_b64(
            &unit_embedding(3),
        ),
        sample_count: 1,
        updated_at: "2026-12-30T10:00:00".to_string(),
        stamp: SyncStamp {
            hlc: fixed_hlc,
            device: dev_high.clone(),
            deleted: false,
        },
    };

    let ev_a = essencia_core::sync::SyncEvent::speaker_profile_upsert(&vault, &prof_a).unwrap();
    let ev_b = essencia_core::sync::SyncEvent::speaker_profile_upsert(&vault, &prof_b).unwrap();

    // Order 1: A then B -> B wins is_self.
    let mut peer1 = Node::new(&vault);
    peer1.engine.apply(&mut peer1.db, &ev_a).unwrap();
    peer1.engine.apply(&mut peer1.db, &ev_b).unwrap();
    let self1: Vec<_> = peer1
        .db
        .list_speaker_profiles()
        .unwrap()
        .into_iter()
        .filter(|p| p.is_self)
        .collect();
    assert_eq!(self1.len(), 1);
    assert_eq!(self1[0].id, id_b.as_str());

    // Order 2: B then A -> B STILL wins is_self.
    let mut peer2 = Node::new(&vault);
    peer2.engine.apply(&mut peer2.db, &ev_b).unwrap();
    peer2.engine.apply(&mut peer2.db, &ev_a).unwrap();
    let self2: Vec<_> = peer2
        .db
        .list_speaker_profiles()
        .unwrap()
        .into_iter()
        .filter(|p| p.is_self)
        .collect();
    assert_eq!(self2.len(), 1);
    assert_eq!(self2[0].id, id_b.as_str());
}

#[test]
fn diarized_tape_segments_sync_rename_merge_and_fts_match() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);
    let mut desktop = Node::new(&vault);

    let mut tape = Capture::note("Standup", "", SyncStamp::legacy());
    tape.tags = vec!["tape".to_string()];
    phone.engine.save_capture(&mut phone.db, &mut tape).unwrap();

    let segs = vec![
        essencia_core::diarization::AttributedSegment {
            seq: 0,
            start_ms: 0,
            end_ms: 2_000,
            cluster_id: 0,
            speaker_profile_id: None,
            speaker_label: "Speaker 1".to_string(),
            text: "Shipped the build.".to_string(),
        },
        essencia_core::diarization::AttributedSegment {
            seq: 1,
            start_ms: 2_100,
            end_ms: 4_000,
            cluster_id: 1,
            speaker_profile_id: None,
            speaker_label: "Speaker 2".to_string(),
            text: "Running smoke checks.".to_string(),
        },
    ];
    phone
        .engine
        .replace_tape_segments_synced(&mut phone.db, &tape.id, &segs)
        .unwrap();
    let (renamed_transcript, _) = phone
        .engine
        .rename_tape_speaker(&mut phone.db, &tape.id, 0, "Morgan", None)
        .unwrap();

    desktop.absorb(&phone);
    let on_desktop = desktop.db.capture(&tape.id).unwrap().expect("tape copied");
    assert_eq!(
        on_desktop.transcript.as_deref(),
        Some(renamed_transcript.as_str())
    );
    assert_eq!(
        on_desktop.tape_segments,
        phone.db.capture(&tape.id).unwrap().unwrap().tape_segments
    );
    assert_eq!(desktop.db.search("Morgan", 8).unwrap().len(), 1);

    // Merge cluster 1 into cluster 0 and sync again.
    let (merged_transcript, _) = phone
        .engine
        .merge_tape_speakers(&mut phone.db, &tape.id, 1, 0)
        .unwrap();
    desktop.absorb(&phone);
    let on_desktop2 = desktop.db.capture(&tape.id).unwrap().unwrap();
    assert_eq!(
        on_desktop2.transcript.as_deref(),
        Some(merged_transcript.as_str())
    );
    assert!(
        on_desktop2
            .tape_segments
            .as_ref()
            .unwrap()
            .iter()
            .all(|s| s.speaker_label == "Morgan" && s.cluster_id == 0)
    );
}

#[test]
fn tape_segments_with_unknown_speaker_profile_id_apply_fk_safe() {
    let vault = VaultKey::generate();
    let mut phone = Node::new(&vault);
    let mut desktop = Node::new(&vault);

    let unknown_profile_id = EntityId::new();
    let mut tape = Capture::note("Out of order tape", "", SyncStamp::legacy());
    tape.tags = vec!["tape".to_string()];
    tape.tape_segments = Some(vec![essencia_core::diarization::AttributedSegment {
        seq: 0,
        start_ms: 0,
        end_ms: 1_500,
        cluster_id: 0,
        speaker_profile_id: Some(unknown_profile_id.to_string()),
        speaker_label: "Taylor".to_string(),
        text: "Testing FK safety.".to_string(),
    }]);
    phone.engine.save_capture(&mut phone.db, &mut tape).unwrap();

    let outcome = desktop.absorb(&phone);
    assert_eq!(outcome.applied, 1);
    assert!(outcome.failed.is_empty());

    let segs = desktop.db.list_tape_segments(&tape.id.to_string()).unwrap();
    assert_eq!(segs.len(), 1);
    assert_eq!(segs[0].speaker_label, "Taylor");
    assert_eq!(segs[0].speaker_profile_id, None);
}

#[test]
fn speaker_profile_log_kind_round_trips_under_0008_check_constraint() {
    let id = EntityId::new();
    let (stored_kind, stored_id) =
        essencia_core::sync::encode_log_kind_and_id(EntityKind::SpeakerProfile, id.as_str());
    assert_eq!(stored_kind, "collection");
    assert_eq!(
        stored_id,
        format!("{}{}", essencia_core::sync::SPEAKER_PROFILE_LOG_PREFIX, id)
    );
    let (decoded_kind, decoded_id) =
        essencia_core::sync::decode_log_kind_and_id(stored_kind, &stored_id).unwrap();
    assert_eq!(decoded_kind, EntityKind::SpeakerProfile);
    assert_eq!(decoded_id, id.as_str());

    let (prefs_kind, prefs_id) = essencia_core::sync::encode_log_kind_and_id(
        EntityKind::SyncPrefs,
        essencia_core::domain::SYNC_PREFS_ENTITY_ID,
    );
    assert_eq!(
        essencia_core::sync::decode_log_kind_and_id(prefs_kind, &prefs_id),
        Some((
            EntityKind::SyncPrefs,
            essencia_core::domain::SYNC_PREFS_ENTITY_ID.to_owned()
        ))
    );
}
