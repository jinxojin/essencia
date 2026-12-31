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
