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
use crate::domain::{Capture, Collection, SpaceEvent, SyncPrefs, SyncStamp, Task};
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

    /// Re-seals the whole sync log from this engine's vault to
    /// `new_vault` and adopts `new_vault` (vault merge, ADR-0090).
    ///
    /// Local entity rows are plaintext columns and need no
    /// migration; only sealed event payloads change (event ids,
    /// headers, and seq order are preserved, so peer cursors stay
    /// valid). Every payload is opened under the current vault
    /// before anything is written: one unopenable event aborts
    /// the merge with the log untouched. Returns the number of
    /// events re-sealed (0 when already on `new_vault`).
    pub fn rewrap_vault(
        &mut self,
        db: &mut Database,
        new_vault: VaultKey,
    ) -> Result<usize, EngineError> {
        if new_vault.as_bytes() == self.vault.as_bytes() {
            return Ok(0);
        }
        let events = db.all_events()?;
        let mut updates = Vec::with_capacity(events.len());
        for event in &events {
            let resealed = event.reseal(&self.vault, &new_vault)?;
            updates.push((resealed.event_id, resealed.payload));
        }
        db.reseal_event_payloads(&updates)?;
        self.vault = new_vault;
        Ok(updates.len())
    }

    /// This device's id.
    pub fn device(&self) -> &DeviceId {
        &self.device
    }

    /// The vault key this engine seals under (pairing requests seal
    /// with it; never logged or exported over FFI).
    pub fn vault(&self) -> &VaultKey {
        &self.vault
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
    ///
    /// AI-group preservation (ADR-0005): if the stored row has a newer AI
    /// stamp than the incoming copy, the stored AI fields win — a plain
    /// user save can never clobber enrichment with stale AI fields.
    pub fn save_capture(
        &mut self,
        db: &mut Database,
        capture: &mut Capture,
    ) -> Result<SyncEvent, EngineError> {
        if let Some(existing) = db.capture_raw(&capture.id)?
            && capture.ai_stamp <= existing.ai_stamp
        {
            capture.summary = existing.summary.clone();
            capture.transcript = existing.transcript.clone();
            capture.image_caption = existing.image_caption.clone();
            capture.ai_status = existing.ai_status.clone();
            capture.ai_discarded_image = existing.ai_discarded_image;
            capture.ai_stamp = existing.ai_stamp.clone();
        }
        capture.stamp = self.stamp(db, capture.stamp.deleted)?;
        let event = SyncEvent::capture_upsert(&self.vault, capture)?;
        db.upsert_capture_logged(capture, &event, None)?;
        Ok(event)
    }

    /// Applies AI enrichment to one capture and logs a capture_ai event
    /// (ADR-0005): ticks only the AI stamp. The event header carries the
    /// capture's existing user stamp, so receivers keep their user
    /// fields even if they edited the capture after the AI read it.
    /// Only AI-group fields are taken from `enrichment` (summary,
    /// transcript, image_caption, ai_status, ai_discarded_image);
    /// tags and links are user-group and are NOT changed here.
    pub fn enrich_capture(
        &mut self,
        db: &mut Database,
        enrichment: &Capture,
    ) -> Result<SyncEvent, EngineError> {
        let mut stored =
            db.capture_raw(&enrichment.id)?
                .ok_or(EngineError::Store(StoreError::Corrupt(
                    "enrich: capture not found",
                )))?;
        stored.summary = enrichment.summary.clone();
        stored.transcript = enrichment.transcript.clone();
        stored.image_caption = enrichment.image_caption.clone();
        stored.ai_status = enrichment.ai_status.clone();
        stored.ai_discarded_image = enrichment.ai_discarded_image;
        let ai_hlc = self.clock.tick();
        self.persist(db)?;
        stored.ai_stamp = crate::domain::AiStamp {
            hlc: ai_hlc,
            device: self.device.clone(),
        };
        let event = SyncEvent::capture_ai_upsert(&self.vault, &stored)?;
        db.upsert_capture_logged(&stored, &event, None)?;
        Ok(event)
    }

    /// Stamps, tombstones, and logs a capture.
    pub fn delete_capture(
        &mut self,
        db: &mut Database,
        capture: &mut Capture,
    ) -> Result<SyncEvent, EngineError> {
        // Permanent purge also tombstones tasks extracted from this
        // capture (desktop DeleteCapture parity): they must not
        // outlive their origin capture as visible orphans on any
        // device. Trash deliberately does NOT do this — shells hide
        // linked tasks by visibility until restore (desktop
        // `visible_tasks` / `task_hidden_by_trash`).
        for mut task in db.tasks_for_capture(&capture.id.to_string())? {
            self.delete_task(db, &mut task)?;
        }
        capture.stamp = self.stamp(db, true)?;
        let event = SyncEvent::capture_upsert(&self.vault, capture)?;
        db.upsert_capture_logged(capture, &event, None)?;
        Ok(event)
    }

    /// Moves a capture to Trash: stamps `trashed_at` with the local
    /// time (desktop `deleted_at` column semantics), stamps the user
    /// group, and logs an upsert. Hidden from active lists/search
    /// until restored or purged via `delete_capture`.
    pub fn trash_capture(
        &mut self,
        db: &mut Database,
        capture: &mut Capture,
    ) -> Result<SyncEvent, EngineError> {
        capture.trashed_at = Some(
            chrono::Local::now()
                .naive_local()
                .format("%Y-%m-%dT%H:%M:%S")
                .to_string(),
        );
        capture.stamp = self.stamp(db, false)?;
        let event = SyncEvent::capture_upsert(&self.vault, capture)?;
        db.upsert_capture_logged(capture, &event, None)?;
        Ok(event)
    }

    /// Restores a trashed capture: clears `trashed_at`, stamps the
    /// user group, and logs an upsert.
    pub fn restore_capture(
        &mut self,
        db: &mut Database,
        capture: &mut Capture,
    ) -> Result<SyncEvent, EngineError> {
        capture.trashed_at = None;
        capture.stamp = self.stamp(db, false)?;
        let event = SyncEvent::capture_upsert(&self.vault, capture)?;
        db.upsert_capture_logged(capture, &event, None)?;
        Ok(event)
    }

    /// Stamps, writes, and logs a task.
    pub fn save_task(
        &mut self,
        db: &mut Database,
        task: &mut Task,
    ) -> Result<SyncEvent, EngineError> {
        task.stamp = self.stamp(db, task.stamp.deleted)?;
        let event = SyncEvent::task_upsert(&self.vault, task)?;
        db.upsert_task_logged(task, &event, None)?;
        Ok(event)
    }

    /// Tombstones a task and logs the delete (inspector linked-task
    /// parity with desktop `DeleteTask`): the row stays as a deleted
    /// stub so the tombstone syncs and older copies merge away.
    pub fn delete_task(
        &mut self,
        db: &mut Database,
        task: &mut Task,
    ) -> Result<SyncEvent, EngineError> {
        task.stamp = self.stamp(db, true)?;
        let event = SyncEvent::task_upsert(&self.vault, task)?;
        db.upsert_task_logged(task, &event, None)?;
        Ok(event)
    }

    /// Stamps, writes, and logs a space event.
    pub fn save_space_event(
        &mut self,
        db: &mut Database,
        event: &mut SpaceEvent,
    ) -> Result<SyncEvent, EngineError> {
        event.stamp = self.stamp(db, event.stamp.deleted)?;
        let log_entry = SyncEvent::space_event_upsert(&self.vault, event)?;
        db.upsert_space_event_logged(event, &log_entry, None)?;
        Ok(log_entry)
    }

    /// Stamps, writes, and logs a collection.
    pub fn save_collection(
        &mut self,
        db: &mut Database,
        collection: &mut Collection,
    ) -> Result<SyncEvent, EngineError> {
        collection.stamp = self.stamp(db, collection.stamp.deleted)?;
        let event = SyncEvent::collection_upsert(&self.vault, collection)?;
        db.upsert_collection_logged(collection, &event, None)?;
        Ok(event)
    }

    /// The vault-synced sync preferences (both media kinds on until
    /// a prefs write lands).
    pub fn sync_prefs(&self, db: &Database) -> Result<SyncPrefs, EngineError> {
        Ok(db.sync_prefs()?)
    }

    /// Stamps, writes, and logs the sync-prefs singleton. The event
    /// targets the fixed singleton id, so peers converge on one
    /// record by HLC last-writer-wins.
    pub fn save_sync_prefs(
        &mut self,
        db: &mut Database,
        prefs: &mut SyncPrefs,
    ) -> Result<SyncEvent, EngineError> {
        prefs.stamp = self.stamp(db, prefs.stamp.deleted)?;
        let event = SyncEvent::sync_prefs_upsert(&self.vault, prefs)?;
        db.upsert_sync_prefs_logged(prefs, &event, None)?;
        Ok(event)
    }

    /// Hashes every local voice recording that has an `audio_path`
    /// but no `audio_asset` yet into `blob_dir` and stamps the
    /// capture with the resulting `audio_asset` (mirroring
    /// `image_asset`), logging one sync event per backfilled
    /// capture. Idempotent: backfilled captures no longer match
    /// the query, and missing/empty audio files are skipped.
    /// Returns how many captures were backfilled.
    pub fn backfill_audio_blobs(
        &mut self,
        db: &mut Database,
        blob_dir: &std::path::Path,
    ) -> Result<usize, EngineError> {
        let pending = db.captures_needing_audio_backfill()?;
        let mut backfilled = 0usize;
        for mut capture in pending {
            let Some(audio_path) = capture.audio_path.clone() else {
                continue;
            };
            if !ingest_audio_blob_file(&audio_path, blob_dir, &mut capture)? {
                continue;
            }
            self.save_capture(db, &mut capture)?;
            backfilled += 1;
        }
        Ok(backfilled)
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
        // Header ids are validated before any stamp comparison or
        // payload decode (audit fix): nothing malformed is logged
        // or written, and the failure surfaces per-event.
        validate_event_header(event)?;

        // Captures merge per field-group (ADR-0005 dual stamps) and need
        // the decoded payload even when the user stamp alone is stale
        // (an AI-only event carries an old user stamp by design).
        if event.entity_kind == EntityKind::Capture {
            return self.apply_capture(db, event);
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
            self.clock.observe(event.hlc);
            let encoded = self.clock.last().encode();
            db.append_event_logged(event, Some((META_LAST_HLC, encoded.as_str())))?;
            return Ok(ApplyOutcome::Stale);
        }

        // Row + log event +observed HLC commit together (PRINCIPLES §4): a
        // crash mid-apply must never leave a row without its event, or an
        // event whose observation was lost (the clock could then re-emit a
        // stamp that loses to the very event it arrived after).
        self.clock.observe(event.hlc);
        let encoded = self.clock.last().encode();
        let meta = Some((META_LAST_HLC, encoded.as_str()));
        match event.entity_kind {
            EntityKind::Capture => {
                let mut capture: Capture = event.open(&self.vault)?;
                record_stamp.deleted |= capture.stamp.deleted;
                capture.stamp = record_stamp;
                db.upsert_capture_logged(&capture, event, meta)?;
            }
            EntityKind::Task => {
                let mut task: Task = event.open(&self.vault)?;
                validate_task_payload(event, &task)?;
                record_stamp.deleted |= task.stamp.deleted;
                task.stamp = record_stamp;
                db.upsert_task_logged(&task, event, meta)?;
            }
            EntityKind::SpaceEvent => {
                let mut space_event: SpaceEvent = event.open(&self.vault)?;
                check_header_match(&event.entity_id, &space_event.id)?;
                validate_stamp_device(&space_event.stamp)?;
                record_stamp.deleted |= space_event.stamp.deleted;
                space_event.stamp = record_stamp;
                db.upsert_space_event_logged(&space_event, event, meta)?;
            }
            EntityKind::Collection => {
                let mut collection: Collection = event.open(&self.vault)?;
                check_header_match(&event.entity_id, &collection.id)?;
                validate_stamp_device(&collection.stamp)?;
                record_stamp.deleted |= collection.stamp.deleted;
                collection.stamp = record_stamp;
                db.upsert_collection_logged(&collection, event, meta)?;
            }
            EntityKind::SyncPrefs => {
                let mut prefs: SyncPrefs = event.open(&self.vault)?;
                validate_stamp_device(&prefs.stamp)?;
                record_stamp.deleted |= prefs.stamp.deleted;
                prefs.stamp = record_stamp;
                db.upsert_sync_prefs_logged(&prefs, event, meta)?;
            }
        }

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
        // Ack-past semantics (ADR-0003 transport): failed events
        // are skipped by the cursor, never retried automatically —
        // so remember them durably instead of dropping them
        // silently (Settings > Sync surfaces the list).
        if !outcome.failed.is_empty() {
            let failures: Vec<(String, String)> = outcome
                .failed
                .iter()
                .map(|failure| (failure.event_id.clone(), failure.reason.clone()))
                .collect();
            db.record_sync_failures(&failures);
        }
        Ok(outcome)
    }

    /// Merges a parsed workspace backup into the local store
    /// (ADR-0075): every record is sealed into its own sync event
    /// carrying the record's own stamps and run through the peer
    /// [`Self::apply`] path, so import obeys exactly the convergence
    /// rules — stamp authority, dual-group capture merge, dedupe,
    /// stale-is-logged. Nothing local is deleted: rows absent from
    /// the backup are untouched, and a local row newer than its
    /// backup copy wins. Re-importing the same backup is a no-op
    /// (all stale). Note the capture wire form strips `audio_path`
    /// (sync privacy), so imports rely on `audio_asset` blobs for
    /// media resolution, same as a synced peer capture.
    pub fn import_backup(
        &mut self,
        db: &mut Database,
        snapshot: &crate::backup::BackupSnapshot,
    ) -> Result<crate::backup::BackupImportOutcome, EngineError> {
        let mut outcome = crate::backup::BackupImportOutcome::default();
        for collection in &snapshot.data.collections {
            let event = SyncEvent::collection_upsert(&self.vault, collection)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.collections += 1;
            }
        }
        for capture in &snapshot.data.captures {
            let event = SyncEvent::capture_upsert(&self.vault, capture)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.captures += 1;
            }
        }
        for capture in &snapshot.data.trashed_captures {
            let event = SyncEvent::capture_upsert(&self.vault, capture)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.trashed_captures += 1;
            }
        }
        for task in &snapshot.data.tasks {
            let event = SyncEvent::task_upsert(&self.vault, task)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.tasks += 1;
            }
        }
        for space_event in &snapshot.data.events {
            let event = SyncEvent::space_event_upsert(&self.vault, space_event)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.events += 1;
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

    /// Dual-group capture apply (ADR-0005): user fields follow the header
    /// user stamp, AI fields follow the header `ai_hlc`; each group is
    /// taken from whichever side wins its own stamp. Header stamps are
    /// authoritative over payload claims in both groups.
    fn apply_capture(
        &mut self,
        db: &mut Database,
        event: &SyncEvent,
    ) -> Result<ApplyOutcome, EngineError> {
        let mut incoming: Capture = event.open(&self.vault)?;
        validate_capture_payload(event, &incoming)?;
        let user_stamp = SyncStamp {
            hlc: event.hlc,
            device: event.device_id.clone(),
            deleted: event.op == Op::Delete || incoming.stamp.deleted,
        };
        // Header wins for the AI stamp too — except the legacy case: a
        // ZERO ai_hlc means "never enriched" and must normalize to the
        // reserved legacy stamp, or copies of one capture would carry
        // different (0, author) stamps and never compare equal.
        let incoming_ai = match event.ai_hlc {
            Some(hlc) if hlc != Hlc::ZERO => crate::domain::AiStamp {
                hlc,
                device: event
                    .ai_device
                    .clone()
                    .unwrap_or_else(|| event.device_id.clone()),
            },
            _ => crate::domain::AiStamp::legacy(),
        };
        let local = db.capture_raw(&incoming.id)?;
        let user_wins = match &local {
            Some(local) => should_apply(Some(&local.stamp), &user_stamp),
            None => true,
        };
        let ai_wins = match &local {
            Some(local) => incoming_ai > local.ai_stamp,
            None => true,
        };
        self.clock.observe(event.hlc);
        if let Some(ai_hlc) = event.ai_hlc {
            self.clock.observe(ai_hlc);
        }
        let encoded = self.clock.last().encode();
        let meta = Some((META_LAST_HLC, encoded.as_str()));
        if !user_wins && !ai_wins {
            db.append_event_logged(event, meta)?;
            return Ok(ApplyOutcome::Stale);
        }
        let merged = match local {
            Some(local) => {
                merge_capture(local, incoming, user_stamp, incoming_ai, user_wins, ai_wins)
            }
            None => {
                incoming.stamp = user_stamp;
                incoming.ai_stamp = incoming_ai;
                incoming
            }
        };
        db.upsert_capture_logged(&merged, event, meta)?;
        Ok(ApplyOutcome::Applied)
    }

    fn persist(&mut self, db: &mut Database) -> Result<(), EngineError> {
        db.set_meta(META_LAST_HLC, &self.clock.last().encode())?;
        Ok(())
    }
}

/// True when `raw` is the canonical text of an entity id: it
/// parses AND re-renders to itself (rejects upper-case, braced,
/// and unhyphenated forms that `EntityId::parse` canonicalizes).
fn canonical_entity_id(raw: &str) -> bool {
    crate::ids::EntityId::parse(raw)
        .map(|parsed| parsed.as_str() == raw)
        .unwrap_or(false)
}

/// True when `raw` is a canonical device id (16 lowercase hex).
fn valid_device_id(raw: &str) -> bool {
    crate::ids::DeviceId::parse(raw).is_ok()
}

/// Header validation for one inbound event (audit fix): ids
/// arrive as transparent strings, so a sealed payload from a
/// buggy or hostile peer could otherwise smuggle a malformed
/// entity/device id into the store, poisoning every later list
/// read (the backup-import incident, reachable via sync).
fn validate_event_header(event: &SyncEvent) -> Result<(), SyncError> {
    use SyncError::Invalid;
    if !canonical_entity_id(event.event_id.as_str()) {
        return Err(Invalid("malformed event id"));
    }
    if !valid_device_id(event.device_id.as_str()) {
        return Err(Invalid("malformed device id"));
    }
    if let Some(ai_device) = &event.ai_device
        && !valid_device_id(ai_device.as_str())
    {
        return Err(Invalid("malformed ai device id"));
    }
    match event.entity_kind {
        EntityKind::SyncPrefs => {
            if event.entity_id != crate::domain::SYNC_PREFS_ENTITY_ID {
                return Err(Invalid("sync prefs event must target the singleton id"));
            }
        }
        _ => {
            if !canonical_entity_id(&event.entity_id) {
                return Err(Invalid("malformed entity id"));
            }
        }
    }
    Ok(())
}

/// The payload's own id must be canonical and equal to the
/// header's target id; convergence keys on the header, so a
/// mismatch would merge different rows on different peers.
fn check_header_match(
    header_entity_id: &str,
    payload_id: &crate::ids::EntityId,
) -> Result<(), SyncError> {
    use SyncError::Invalid;
    if !canonical_entity_id(payload_id.as_str()) {
        return Err(Invalid("malformed entity id in payload"));
    }
    if header_entity_id != payload_id.as_str() {
        return Err(Invalid("header/payload id mismatch"));
    }
    Ok(())
}

fn validate_stamp_device(stamp: &SyncStamp) -> Result<(), SyncError> {
    if valid_device_id(stamp.device.as_str()) {
        Ok(())
    } else {
        Err(SyncError::Invalid("malformed stamp device id"))
    }
}

fn validate_capture_payload(event: &SyncEvent, capture: &Capture) -> Result<(), SyncError> {
    use SyncError::Invalid;
    check_header_match(&event.entity_id, &capture.id)?;
    validate_stamp_device(&capture.stamp)?;
    if !valid_device_id(capture.ai_stamp.device.as_str()) {
        return Err(Invalid("malformed ai stamp device id"));
    }
    if capture
        .collection_ids
        .iter()
        .any(|id| !canonical_entity_id(id.as_str()))
    {
        return Err(Invalid("malformed collection id"));
    }
    for asset in [&capture.image_asset, &capture.audio_asset] {
        if let Some(hash) = asset
            && !crate::crypto::is_valid_blob_hash(hash)
        {
            return Err(Invalid("malformed blob hash"));
        }
    }
    Ok(())
}

fn validate_task_payload(event: &SyncEvent, task: &Task) -> Result<(), SyncError> {
    check_header_match(&event.entity_id, &task.id)?;
    validate_stamp_device(&task.stamp)?;
    if let Some(capture_id) = &task.capture_id
        && !canonical_entity_id(capture_id.as_str())
    {
        return Err(SyncError::Invalid("malformed task capture id"));
    }
    Ok(())
}

/// Per-group merge of two versions of one capture (ADR-0005).
/// USER group: source/kind/title/body/created/media refs/tags/links/
/// collection_ids/trashed_at and the tombstone flag.
/// AI group: summary/transcript/image_caption/ai_status/
/// ai_discarded_image. Winning side supplies its group's fields
/// and its stamp; losing side's fields are kept verbatim.
/// `audio_path` is neither group: it is a device-local locator and is
/// always kept from the local row (payloads carry `audio_asset`).
fn merge_capture(
    local: Capture,
    mut incoming: Capture,
    user_stamp: SyncStamp,
    incoming_ai: crate::domain::AiStamp,
    user_wins: bool,
    ai_wins: bool,
) -> Capture {
    if user_wins {
        incoming.stamp = user_stamp;
    } else {
        incoming.source_id = local.source_id.clone();
        incoming.kind = local.kind;
        incoming.title = local.title.clone();
        incoming.body = local.body.clone();
        incoming.created_at = local.created_at.clone();
        incoming.audio_duration = local.audio_duration.clone();
        incoming.audio_asset = local.audio_asset.clone();
        incoming.image_asset = local.image_asset.clone();
        incoming.tags = local.tags.clone();
        incoming.links = local.links.clone();
        incoming.collection_ids = local.collection_ids.clone();
        incoming.trashed_at = local.trashed_at.clone();
        incoming.stamp = local.stamp.clone();
    }
    if ai_wins {
        incoming.ai_stamp = incoming_ai;
    } else {
        incoming.summary = local.summary.clone();
        incoming.transcript = local.transcript.clone();
        incoming.image_caption = local.image_caption.clone();
        incoming.ai_status = local.ai_status.clone();
        incoming.ai_discarded_image = local.ai_discarded_image;
        incoming.ai_stamp = local.ai_stamp.clone();
    }
    // Local-only locator: never taken from a payload (stripped at seal).
    incoming.audio_path = local.audio_path.clone();
    incoming
}

/// Ingests one local audio file into the blob store: hashes its
/// bytes (BLAKE3 content address, mirroring `image_asset`), stores
/// them under `blob_dir/<hash>` when absent, and sets the capture's
/// `audio_asset`. Returns `Ok(false)` — without touching the
/// capture — when the source file is missing or empty (backfill
/// skips those; fresh saves decide their own error policy).
pub fn ingest_audio_blob_file(
    audio_path: &str,
    blob_dir: &std::path::Path,
    capture: &mut Capture,
) -> Result<bool, EngineError> {
    let Ok(bytes) = std::fs::read(audio_path) else {
        return Ok(false);
    };
    if bytes.is_empty() {
        return Ok(false);
    }
    let hash = crate::crypto::content_hash(&bytes);
    std::fs::create_dir_all(blob_dir).map_err(|_| EngineError::Io)?;
    let dest = blob_dir.join(&hash);
    if !dest.is_file() {
        std::fs::write(&dest, &bytes).map_err(|_| EngineError::Io)?;
    }
    capture.audio_asset = Some(hash);
    Ok(true)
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
    /// A local blob file could not be read from/written to disk
    /// (secret-free; never carries path contents).
    #[error("blob file io failed")]
    Io,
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
        let base =
            std::env::temp_dir().join(format!("essencia-backfill-test-{}", std::process::id()));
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
}
