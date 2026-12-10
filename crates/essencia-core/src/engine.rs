//! The transport-agnostic sync engine.
//!
//! Everything a peer exchange needs, with no sockets involved: stamp local
//! edits, seal them into the log, hand out batches, and apply incoming batches
//! against a local database. Convergence is therefore provable with two
//! in-memory databases and a hand-delivered batch (`tests/convergence.rs`).
//!
//! Rules enforced here (see `docs/SYNC_PROTOCOL.md`):
//!
//! * the envelope header is the authority — a payload whose own stamp disagrees
//!   with `(event.hlc, event.device_id, event.op)` is rewritten to the header,
//!   so a buggy or hostile peer cannot sneak a stamp past conflict resolution;
//! * already-seen `event_id`s are ignored (at-least-once transports are safe);
//! * a stale event is still recorded in the log, so it is never re-decoded on
//!   the next delivery;
//! * observing a remote HLC always advances the local clock, so a device with a
//!   fast clock cannot keep winning forever.

use crate::crypto::VaultKey;
use crate::domain::{Capture, Collection, SpaceEvent, SyncStamp, Task};
use crate::hlc::{Hlc, HlcClock};
use crate::ids::DeviceId;
use crate::store::{Database, StoreError};
use crate::sync::{EntityKind, EventBatch, Op, SyncError, SyncEvent, should_apply};

/// Metadata key holding the last HLC this device emitted or observed.
pub const META_LAST_HLC: &str = "hlc.last";
/// Metadata key holding this device's id.
pub const META_DEVICE_ID: &str = "device_id";
/// Default outbound page size; matches the transport contract in the protocol doc.
pub const DEFAULT_BATCH_LIMIT: usize = 256;

/// What happened to one applied event.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ApplyOutcome {
    /// The record was written (or tombstoned) and the log appended.
    Applied,
    /// This `event_id` is already in the log; nothing changed.
    Duplicate,
    /// The local row is newer; the event was logged but not applied.
    Stale,
}

/// One batch that failed to apply, kept for user-visible diagnostics.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BatchFailure {
    /// The event that failed.
    pub event_id: String,
    /// Secret-free reason.
    pub reason: String,
}

/// Aggregate result of `SyncEngine::apply_batch`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct BatchOutcome {
    /// Events written.
    pub applied: usize,
    /// Events already known.
    pub duplicate: usize,
    /// Events older than the local row.
    pub stale: usize,
    /// Events that could not be decoded, with reasons.
    pub failed: Vec<BatchFailure>,
}

impl BatchOutcome {
    /// Total events accounted for.
    pub fn total(&self) -> usize {
        self.applied + self.duplicate + self.stale + self.failed.len()
    }
}

/// Engine state for one device: identity, vault key, and HLC clock.
pub struct SyncEngine {
    device: DeviceId,
    vault: VaultKey,
    clock: HlcClock,
}

impl SyncEngine {
    /// Loads (or initializes) an engine for `device`, resuming the clock from
    /// persisted state.
    pub fn load(db: &mut Database, device: DeviceId, vault: VaultKey) -> Result<Self, EngineError> {
        let last = db
            .meta(META_LAST_HLC)?
            .and_then(|raw| Hlc::decode(&raw).ok())
            .unwrap_or(Hlc::ZERO);
        db.set_meta(META_DEVICE_ID, device.as_str())?;
        Ok(Self {
            device,
            vault,
            clock: HlcClock::resume_from(last),
        })
    }

    /// This device's id.
    pub fn device(&self) -> &DeviceId {
        &self.device
    }

    /// The clock's most recent timestamp.
    pub fn last_hlc(&self) -> Hlc {
        self.clock.last()
    }

    /// Stamps a local record and persists the clock.
    pub fn stamp(&mut self, db: &mut Database, deleted: bool) -> Result<SyncStamp, EngineError> {
        let stamp = SyncStamp {
            hlc: self.clock.tick(),
            device: self.device.clone(),
            deleted,
        };
        self.persist(db)?;
        Ok(stamp)
    }

    /// Stamps, writes, and logs a capture. Tag edits ride on the capture record.
    pub fn save_capture(
        &mut self,
        db: &mut Database,
        capture: &mut Capture,
    ) -> Result<SyncEvent, EngineError> {
        capture.stamp = self.stamp(db, capture.stamp.deleted)?;
        db.upsert_capture(capture)?;
        let event = SyncEvent::capture_upsert(&self.vault, capture)?;
        db.append_event(&event)?;
        Ok(event)
    }

    /// Stamps, tombstones, and logs a capture.
    pub fn delete_capture(
        &mut self,
        db: &mut Database,
        capture: &mut Capture,
    ) -> Result<SyncEvent, EngineError> {
        capture.stamp = self.stamp(db, true)?;
        db.upsert_capture(capture)?;
        let event = SyncEvent::capture_upsert(&self.vault, capture)?;
        db.append_event(&event)?;
        Ok(event)
    }

    /// Stamps, writes, and logs a task.
    pub fn save_task(
        &mut self,
        db: &mut Database,
        task: &mut Task,
    ) -> Result<SyncEvent, EngineError> {
        task.stamp = self.stamp(db, task.stamp.deleted)?;
        db.upsert_task(task)?;
        let event = SyncEvent::task_upsert(&self.vault, task)?;
        db.append_event(&event)?;
        Ok(event)
    }

    /// Stamps, writes, and logs a space event.
    pub fn save_space_event(
        &mut self,
        db: &mut Database,
        event: &mut SpaceEvent,
    ) -> Result<SyncEvent, EngineError> {
        event.stamp = self.stamp(db, event.stamp.deleted)?;
        db.upsert_event(event)?;
        let log_entry = SyncEvent::space_event_upsert(&self.vault, event)?;
        db.append_event(&log_entry)?;
        Ok(log_entry)
    }

    /// Stamps, writes, and logs a collection.
    pub fn save_collection(
        &mut self,
        db: &mut Database,
        collection: &mut Collection,
    ) -> Result<SyncEvent, EngineError> {
        collection.stamp = self.stamp(db, collection.stamp.deleted)?;
        db.upsert_collection(collection)?;
        let event = SyncEvent::collection_upsert(&self.vault, collection)?;
        db.append_event(&event)?;
        Ok(event)
    }

    /// Applies one peer event.
    pub fn apply(
        &mut self,
        db: &mut Database,
        event: &SyncEvent,
    ) -> Result<ApplyOutcome, EngineError> {
        if db.event_exists(&event.event_id)? {
            return Ok(ApplyOutcome::Duplicate);
        }

        // Decode before touching the log: a batch from the wrong vault must not
        // leave rows behind.
        let mut record_stamp = SyncStamp {
            hlc: event.hlc,
            device: event.device_id.clone(),
            deleted: event.op == Op::Delete,
        };

        let local = db.local_stamp(event.entity_kind, &event.entity_id.to_string())?;
        if !should_apply(local.as_ref(), &record_stamp) {
            db.append_event(event)?;
            self.clock.observe(event.hlc);
            self.persist(db)?;
            return Ok(ApplyOutcome::Stale);
        }

        match event.entity_kind {
            EntityKind::Capture => {
                let mut capture: Capture = event.open(&self.vault)?;
                record_stamp.deleted |= capture.stamp.deleted;
                capture.stamp = record_stamp;
                db.upsert_capture(&capture)?;
            }
            EntityKind::Task => {
                let mut task: Task = event.open(&self.vault)?;
                record_stamp.deleted |= task.stamp.deleted;
                task.stamp = record_stamp;
                db.upsert_task(&task)?;
            }
            EntityKind::SpaceEvent => {
                let mut space_event: SpaceEvent = event.open(&self.vault)?;
                record_stamp.deleted |= space_event.stamp.deleted;
                space_event.stamp = record_stamp;
                db.upsert_event(&space_event)?;
            }
            EntityKind::Collection => {
                let mut collection: Collection = event.open(&self.vault)?;
                record_stamp.deleted |= collection.stamp.deleted;
                collection.stamp = record_stamp;
                db.upsert_collection(&collection)?;
            }
        }

        db.append_event(event)?;
        self.clock.observe(event.hlc);
        self.persist(db)?;
        Ok(ApplyOutcome::Applied)
    }

    /// Applies a whole batch; a single bad event never aborts the rest.
    pub fn apply_batch(
        &mut self,
        db: &mut Database,
        batch: &EventBatch,
    ) -> Result<BatchOutcome, EngineError> {
        let mut outcome = BatchOutcome::default();
        for event in &batch.events {
            match self.apply(db, event) {
                Ok(ApplyOutcome::Applied) => outcome.applied += 1,
                Ok(ApplyOutcome::Duplicate) => outcome.duplicate += 1,
                Ok(ApplyOutcome::Stale) => outcome.stale += 1,
                Err(EngineError::Sync(error)) => outcome.failed.push(BatchFailure {
                    event_id: event.event_id.to_string(),
                    reason: error.to_string(),
                }),
                Err(other) => return Err(other),
            }
        }
        Ok(outcome)
    }

    /// The next outbound batch for a peer, in log order.
    pub fn outbound(
        &self,
        db: &Database,
        after_seq: i64,
        limit: usize,
    ) -> Result<EventBatch, EngineError> {
        Ok(EventBatch::new(
            self.device.clone(),
            db.events_since(after_seq, limit)?,
        ))
    }

    fn persist(&mut self, db: &mut Database) -> Result<(), EngineError> {
        db.set_meta(META_LAST_HLC, &self.clock.last().encode())?;
        Ok(())
    }
}

/// Engine failures. A `Store` error is fatal for the operation; a `Sync` error
/// is per-event and collected in `BatchOutcome::failed`.
#[derive(Debug, thiserror::Error)]
pub enum EngineError {
    /// SQLite failure.
    #[error(transparent)]
    Store(#[from] StoreError),
    /// Sealing, opening, or decoding one event failed.
    #[error(transparent)]
    Sync(#[from] SyncError),
}

#[cfg(test)]
mod tests {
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
}
