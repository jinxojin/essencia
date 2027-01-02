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
//! * every event — stale ones included — is opened and payload-validated
//!   before it is logged, so a tampered, wrong-vault, or id-mismatched
//!   event fails without touching the log or the clock and a genuine
//!   re-delivery under the same `event_id` is not mistaken for a
//!   duplicate;
//! * a stale but authentic event is still recorded in the log, so it is
//!   never re-decoded on the next delivery;
//! * a remote HLC more than [`crate::hlc::MAX_REMOTE_HLC_DRIFT_MS`] ahead
//!   of the local wall clock is rejected, never observed, so a device
//!   with a badly fast clock cannot drag this clock into its future;
//! * observing an accepted remote HLC advances the local clock, so a
//!   device with a moderately fast clock cannot keep winning forever.

use crate::crypto::VaultKey;
use crate::domain::{Capture, Collection, SpaceEvent, SyncPrefs, SyncStamp, Task};
use crate::hlc::{Hlc, HlcClock, MAX_REMOTE_HLC_DRIFT_MS, wall_ms};
use crate::ids::{DeviceId, EntityId};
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
            capture.tape_segments = existing.tape_segments.clone();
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
        if let Some(ref segs) = enrichment.tape_segments {
            stored.tape_segments = Some(segs.clone());
        }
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

    /// Stamps, writes, and logs a speaker profile upsert.
    #[allow(clippy::too_many_arguments)]
    pub fn save_speaker_profile(
        &mut self,
        db: &mut Database,
        id: EntityId,
        display_name: &str,
        is_self: bool,
        embedding_bytes: &[u8],
        sample_count: u32,
        now: &str,
    ) -> Result<SyncEvent, EngineError> {
        let trimmed = display_name.trim();
        let stamp = self.stamp(db, false)?;
        let profile = crate::domain::SyncedSpeakerProfile {
            id,
            display_name: trimmed.to_owned(),
            is_self,
            embedding_b64: crate::domain::SyncedSpeakerProfile::encode_embedding_b64(
                embedding_bytes,
            ),
            sample_count: sample_count.max(1),
            updated_at: now.to_owned(),
            stamp,
        };
        profile.validate(profile.id.as_str(), Op::Upsert)?;
        let event = SyncEvent::speaker_profile_upsert(&self.vault, &profile)?;
        db.upsert_speaker_profile_logged(&profile, &event, None)?;
        Ok(event)
    }

    /// Renames an active speaker profile and logs the update.
    pub fn rename_speaker_profile(
        &mut self,
        db: &mut Database,
        id: &EntityId,
        new_display_name: &str,
        now: &str,
    ) -> Result<Option<SyncEvent>, EngineError> {
        let trimmed = new_display_name.trim();
        if trimmed.is_empty() {
            return Err(EngineError::Store(StoreError::InvalidInput(
                "speaker display name is blank".to_owned(),
            )));
        }
        let Some(existing) = db.speaker_profile_raw(id.as_str())? else {
            return Ok(None);
        };
        if existing.deleted {
            return Ok(None);
        }
        let stamp = self.stamp(db, false)?;
        let profile = crate::domain::SyncedSpeakerProfile {
            id: id.clone(),
            display_name: trimmed.to_owned(),
            is_self: existing.is_self,
            embedding_b64: crate::domain::SyncedSpeakerProfile::encode_embedding_b64(
                &existing.embedding_blob,
            ),
            sample_count: existing.sample_count.max(1),
            updated_at: now.to_owned(),
            stamp,
        };
        profile.validate(profile.id.as_str(), Op::Upsert)?;
        let event = SyncEvent::speaker_profile_upsert(&self.vault, &profile)?;
        db.upsert_speaker_profile_logged(&profile, &event, None)?;
        Ok(Some(event))
    }

    /// Tombstones an active speaker profile, zeroing voiceprint bytes before
    /// sealing and storing.
    pub fn delete_speaker_profile(
        &mut self,
        db: &mut Database,
        id: &EntityId,
        now: &str,
    ) -> Result<Option<SyncEvent>, EngineError> {
        let Some(existing) = db.speaker_profile_raw(id.as_str())? else {
            return Ok(None);
        };
        if existing.deleted {
            return Ok(None);
        }
        let stamp = self.stamp(db, true)?;
        let profile = crate::domain::SyncedSpeakerProfile {
            id: id.clone(),
            display_name: existing.display_name,
            is_self: false,
            embedding_b64: String::new(),
            sample_count: existing.sample_count.max(1),
            updated_at: now.to_owned(),
            stamp,
        };
        let event = SyncEvent::speaker_profile_upsert(&self.vault, &profile)?;
        db.upsert_speaker_profile_logged(&profile, &event, None)?;
        Ok(Some(event))
    }

    /// Enrolls one 256-dim voice sample into a speaker profile using the same
    /// L2-normalize + running-average merge math as `Database::remember_speaker_voice`,
    /// emitting a sealed sync event.
    pub fn remember_speaker_voice(
        &mut self,
        db: &mut Database,
        existing_profile_id: Option<&EntityId>,
        display_name: &str,
        is_self: bool,
        embedding_bytes: &[u8],
        now: &str,
    ) -> Result<(EntityId, SyncEvent), EngineError> {
        let trimmed = display_name.trim();
        if trimmed.is_empty() {
            return Err(EngineError::Store(StoreError::InvalidInput(
                "speaker display name is blank".to_owned(),
            )));
        }
        let sample = crate::diarization::decode_embedding(embedding_bytes)
            .map_err(|e| EngineError::Store(StoreError::InvalidInput(e.to_string())))?;
        let sample = crate::diarization::l2_normalize(&sample).ok_or_else(|| {
            EngineError::Store(StoreError::InvalidInput("embedding is zero".to_owned()))
        })?;
        let id = match existing_profile_id {
            Some(existing_id) => existing_id.clone(),
            None => EntityId::new(),
        };
        let mut sample_count = 1_u32;
        let mut merged: Option<Vec<f32>> = None;
        if let Some(existing_id) = existing_profile_id
            && let Some(existing) = db.speaker_profile_raw(existing_id.as_str())?
            && !existing.deleted
            && let Ok(existing_vec) = crate::diarization::decode_embedding(&existing.embedding_blob)
        {
            merged = crate::diarization::merge_embedding_running_avg(
                &existing_vec,
                existing.sample_count,
                &sample,
            );
            sample_count = existing.sample_count.saturating_add(1);
        }
        let blob = match merged {
            Some(vec) => crate::diarization::encode_embedding(&vec)
                .map_err(|e| EngineError::Store(StoreError::InvalidInput(e.to_string())))?,
            None => crate::diarization::encode_embedding(&sample)
                .map_err(|e| EngineError::Store(StoreError::InvalidInput(e.to_string())))?,
        };
        let event =
            self.save_speaker_profile(db, id.clone(), trimmed, is_self, &blob, sample_count, now)?;
        Ok((id, event))
    }

    /// Atomically replaces a capture's `tape_segments` as an AI-group update
    /// and seals a `capture_ai_upsert` event. Returns `Ok(None)` if the capture
    /// is missing or tombstoned.
    pub fn replace_tape_segments_synced(
        &mut self,
        db: &mut Database,
        capture_id: &EntityId,
        segments: &[crate::diarization::AttributedSegment],
    ) -> Result<Option<SyncEvent>, EngineError> {
        crate::diarization::validate_tape_segments(segments)
            .map_err(|msg| EngineError::Store(StoreError::InvalidInput(msg.to_owned())))?;
        let Some(mut enrichment) = db.capture_raw(capture_id)? else {
            return Ok(None);
        };
        if enrichment.stamp.deleted {
            return Ok(None);
        }
        enrichment.tape_segments = Some(segments.to_vec());
        let event = self.enrich_capture(db, &enrichment)?;
        Ok(Some(event))
    }

    /// Renames a speaker cluster on a Tape capture, re-materializes
    /// `captures.transcript`, rebuilds FTS5, and seals `capture_ai_upsert` in
    /// one transaction.
    pub fn rename_tape_speaker(
        &mut self,
        db: &mut Database,
        capture_id: &EntityId,
        cluster_id: u32,
        new_label: &str,
        profile_id: Option<&str>,
    ) -> Result<(String, Option<SyncEvent>), EngineError> {
        let trimmed = new_label.trim();
        if trimmed.is_empty() {
            return Err(EngineError::Store(StoreError::InvalidInput(
                "speaker label is blank".to_owned(),
            )));
        }
        let Some(mut enrichment) = db.capture_raw(capture_id)? else {
            return Ok((String::new(), None));
        };
        if enrichment.stamp.deleted {
            return Ok((String::new(), None));
        }
        let mut segments = enrichment.tape_segments.unwrap_or_default();
        crate::diarization::rename_speaker_in_segments(
            &mut segments,
            cluster_id,
            trimmed,
            profile_id.map(str::to_owned),
        );
        let transcript = crate::diarization::format_attributed_transcript(&segments);
        enrichment.transcript = Some(transcript.clone());
        enrichment.tape_segments = Some(segments);
        let event = self.enrich_capture(db, &enrichment)?;
        Ok((transcript, Some(event)))
    }

    /// Merges one speaker cluster into another on a Tape capture,
    /// re-materializes `captures.transcript`, rebuilds FTS5, and seals
    /// `capture_ai_upsert` in one transaction.
    pub fn merge_tape_speakers(
        &mut self,
        db: &mut Database,
        capture_id: &EntityId,
        source_cluster_id: u32,
        target_cluster_id: u32,
    ) -> Result<(String, Option<SyncEvent>), EngineError> {
        if source_cluster_id == target_cluster_id {
            return Err(EngineError::Store(StoreError::InvalidInput(
                "source and target cluster are the same".to_owned(),
            )));
        }
        let Some(mut enrichment) = db.capture_raw(capture_id)? else {
            return Ok((String::new(), None));
        };
        if enrichment.stamp.deleted {
            return Ok((String::new(), None));
        }
        let mut segments = enrichment.tape_segments.unwrap_or_default();
        if !segments.iter().any(|s| s.cluster_id == source_cluster_id) {
            return Err(EngineError::Store(StoreError::InvalidInput(
                "source cluster has no segments on this capture".to_owned(),
            )));
        }
        if !segments.iter().any(|s| s.cluster_id == target_cluster_id) {
            return Err(EngineError::Store(StoreError::InvalidInput(
                "target cluster has no segments on this capture".to_owned(),
            )));
        }
        crate::diarization::merge_speaker_clusters(
            &mut segments,
            source_cluster_id,
            target_cluster_id,
        );
        let transcript = crate::diarization::format_attributed_transcript(&segments);
        enrichment.transcript = Some(transcript.clone());
        enrichment.tape_segments = Some(segments);
        let event = self.enrich_capture(db, &enrichment)?;
        Ok((transcript, Some(event)))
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

        // Open and payload-validate BEFORE the stale check and
        // before anything is logged (stale-path damage closure):
        // a tampered, wrong-vault, or header/payload-mismatched
        // event must fail here even when its header stamp would
        // lose. Logging it as "stale" without opening it would
        // poison the log — the genuine event under the same
        // `event_id` would then be dropped as a duplicate, and
        // the clock would advance on an unauthenticated stamp.
        let decoded = decode_non_capture(event, &self.vault)?;

        let mut record_stamp = SyncStamp {
            hlc: event.hlc,
            device: event.device_id.clone(),
            deleted: event.op == Op::Delete,
        };

        // Observe into a clone and adopt it only once the write
        // commits, so a failed apply never advances the clock.
        let mut next_clock = self.clock.clone();
        next_clock.observe(event.hlc);
        let encoded = next_clock.last().encode();
        let meta = Some((META_LAST_HLC, encoded.as_str()));

        let local = db.local_stamp(event.entity_kind, &event.entity_id.to_string())?;
        if !should_apply(local.as_ref(), &record_stamp) {
            db.append_event_logged(event, meta)?;
            self.clock = next_clock;
            return Ok(ApplyOutcome::Stale);
        }

        // Row + log event + observed HLC commit together (PRINCIPLES §4): a
        // crash mid-apply must never leave a row without its event, or an
        // event whose observation was lost (the clock could then re-emit a
        // stamp that loses to the very event it arrived after).
        record_stamp.deleted |= decoded.payload_deleted();
        match decoded {
            DecodedRecord::Task(mut task) => {
                task.stamp = record_stamp;
                db.upsert_task_logged(&task, event, meta)?;
            }
            DecodedRecord::SpaceEvent(mut space_event) => {
                space_event.stamp = record_stamp;
                db.upsert_space_event_logged(&space_event, event, meta)?;
            }
            DecodedRecord::Collection(mut collection) => {
                collection.stamp = record_stamp;
                db.upsert_collection_logged(&collection, event, meta)?;
            }
            DecodedRecord::SyncPrefs(mut prefs) => {
                prefs.stamp = record_stamp;
                db.upsert_sync_prefs_logged(&prefs, event, meta)?;
            }
            DecodedRecord::SpeakerProfile(mut profile) => {
                profile.stamp = record_stamp;
                if profile.stamp.deleted {
                    profile.is_self = false;
                    profile.embedding_b64.clear();
                }
                db.upsert_speaker_profile_logged(&profile, event, meta)?;
            }
        }
        self.clock = next_clock;

        Ok(ApplyOutcome::Applied)
    }

    /// Applies a whole batch; a single bad event never aborts the rest.
    ///
    /// Poison-event policy: a per-event [`SyncError`] — undecodable
    /// or wrong-vault payload, header/payload mismatch, malformed
    /// ids, or an HLC beyond the remote-drift bound — is collected
    /// into [`BatchOutcome::failed`] (and remembered for Settings >
    /// Sync) while the remaining events still apply. The failed
    /// event is not logged and its stamp is never observed, so it
    /// cannot block the batch, poison the log against a genuine
    /// re-delivery, or drag the clock; the transport ACKs past it
    /// (see `docs/SYNC_PROTOCOL.md` §5). Only store failures abort
    /// the batch, since they say nothing about the events.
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
    /// (all stale). Records stamped more than
    /// [`crate::hlc::MAX_REMOTE_HLC_DRIFT_MS`] ahead of this
    /// device's wall clock fail exactly like far-future peer
    /// events; correcting the clock and re-importing is safe.
    /// Note the capture wire form strips `audio_path`
    /// (sync privacy), so imports rely on `audio_asset` blobs for
    /// media resolution, same as a synced peer capture.
    pub fn import_backup(
        &mut self,
        db: &mut Database,
        snapshot: &crate::backup::BackupSnapshot,
    ) -> Result<crate::backup::BackupImportOutcome, EngineError> {
        // Defense in depth: `BackupSnapshot::from_json` already
        // rejects unsupported versions, but a snapshot constructed
        // directly must not bypass the format gate.
        if snapshot.version != crate::backup::BACKUP_SNAPSHOT_VERSION {
            return Err(EngineError::UnsupportedBackupVersion(snapshot.version));
        }
        let mut outcome = crate::backup::BackupImportOutcome::default();
        for collection in &snapshot.data.collections {
            let event = SyncEvent::collection_upsert(&self.vault, collection)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.collections += 1;
            }
        }
        // Apply speaker profiles before captures so FK-safe segment apply
        // preserves `speaker_profile_id` links on restored Tape turns.
        for profile in &snapshot.data.speaker_profiles {
            let event = SyncEvent::speaker_profile_upsert(&self.vault, profile)?;
            if self.apply(db, &event)? == ApplyOutcome::Applied {
                outcome.speaker_profiles += 1;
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

/// A non-capture payload after opening and validation, ready to
/// write under the header stamp (captures merge per field-group
/// in `apply_capture` and never reach this type).
enum DecodedRecord {
    Task(Task),
    SpaceEvent(SpaceEvent),
    Collection(Collection),
    SyncPrefs(SyncPrefs),
    SpeakerProfile(crate::domain::SyncedSpeakerProfile),
}

impl DecodedRecord {
    /// The tombstone flag claimed by the payload stamp, OR-ed
    /// into the header stamp on write (the header `op` alone
    /// decides the stale comparison, as before).
    fn payload_deleted(&self) -> bool {
        match self {
            Self::Task(task) => task.stamp.deleted,
            Self::SpaceEvent(space_event) => space_event.stamp.deleted,
            Self::Collection(collection) => collection.stamp.deleted,
            Self::SyncPrefs(prefs) => prefs.stamp.deleted,
            Self::SpeakerProfile(profile) => profile.stamp.deleted,
        }
    }
}

/// Opens and payload-validates one non-capture event. Runs for
/// stale events too: authenticity is checked before the log
/// append that would otherwise make the event a permanent
/// duplicate.
fn decode_non_capture(event: &SyncEvent, vault: &VaultKey) -> Result<DecodedRecord, SyncError> {
    match event.entity_kind {
        EntityKind::Task => {
            let task: Task = event.open(vault)?;
            validate_task_payload(event, &task)?;
            Ok(DecodedRecord::Task(task))
        }
        EntityKind::SpaceEvent => {
            let space_event: SpaceEvent = event.open(vault)?;
            check_header_match(&event.entity_id, &space_event.id)?;
            validate_stamp_device(&space_event.stamp)?;
            Ok(DecodedRecord::SpaceEvent(space_event))
        }
        EntityKind::Collection => {
            let collection: Collection = event.open(vault)?;
            check_header_match(&event.entity_id, &collection.id)?;
            validate_stamp_device(&collection.stamp)?;
            Ok(DecodedRecord::Collection(collection))
        }
        EntityKind::SyncPrefs => {
            let prefs: SyncPrefs = event.open(vault)?;
            validate_stamp_device(&prefs.stamp)?;
            Ok(DecodedRecord::SyncPrefs(prefs))
        }
        EntityKind::SpeakerProfile => {
            let profile: crate::domain::SyncedSpeakerProfile = event.open(vault)?;
            profile.validate(&event.entity_id, event.op)?;
            Ok(DecodedRecord::SpeakerProfile(profile))
        }
        // `apply` routes captures to `apply_capture` first; a
        // capture reaching here is an engine bug, reported as a
        // per-event failure rather than a panic.
        EntityKind::Capture => Err(SyncError::Invalid("capture event on non-capture path")),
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
    validate_event_header_at(event, wall_ms())
}

/// [`validate_event_header`] against an explicit receiver wall
/// clock, so the drift bound is deterministically testable.
fn validate_event_header_at(event: &SyncEvent, now_ms: u64) -> Result<(), SyncError> {
    use SyncError::Invalid;
    // Drift bound: a header stamp (user or AI group) more than
    // MAX_REMOTE_HLC_DRIFT_MS ahead of this device's wall clock
    // is rejected before the payload is opened, the log is
    // touched, or the clock observes it. Exactly at the bound
    // is accepted. Saturating addition keeps a receiver clock
    // near u64::MAX from wrapping the limit backwards.
    let limit = now_ms.saturating_add(MAX_REMOTE_HLC_DRIFT_MS);
    if event.hlc.wall_ms > limit || event.ai_hlc.is_some_and(|ai_hlc| ai_hlc.wall_ms > limit) {
        return Err(Invalid("hlc too far in future"));
    }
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
    if let Some(ref segs) = capture.tape_segments {
        crate::diarization::validate_tape_segments(segs).map_err(Invalid)?;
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
        incoming.tape_segments = incoming
            .tape_segments
            .clone()
            .or_else(|| local.tape_segments.clone());
        incoming.ai_stamp = incoming_ai;
    } else {
        incoming.summary = local.summary.clone();
        incoming.transcript = local.transcript.clone();
        incoming.image_caption = local.image_caption.clone();
        incoming.ai_status = local.ai_status.clone();
        incoming.ai_discarded_image = local.ai_discarded_image;
        incoming.tape_segments = local.tape_segments.clone();
        incoming.ai_stamp = local.ai_stamp.clone();
    }
    // Local-only locator: never taken from a payload (stripped at seal).
    incoming.audio_path = local.audio_path.clone();
    incoming
}

/// Ingests one local audio file into the blob store: hashes its bytes
/// (BLAKE3 content address, mirroring `image_asset`), stores them under
/// `blob_dir/<hash>` when absent, and sets the capture's `audio_asset`.
/// Returns `Ok(false)` — without touching the capture — when the source
/// file is missing or empty (backfill skips those; fresh saves decide
/// their own error policy).
///
/// Streaming by contract (ADR-0111 Phase 1): a one-hour meeting recording
/// is hashed and copied through 64 KiB buffers — the whole file is never
/// buffered in RAM — and the copy lands through a temp file + rename, so
/// a crash mid-copy never leaves a half blob under the content address.
pub fn ingest_audio_blob_file(
    audio_path: &str,
    blob_dir: &std::path::Path,
    capture: &mut Capture,
) -> Result<bool, EngineError> {
    let source = match std::fs::File::open(audio_path) {
        Ok(file) => file,
        Err(_) => return Ok(false),
    };
    // Missing or empty source: skip, exactly like the buffered path did.
    if source
        .metadata()
        .map(|meta| meta.len() == 0)
        .unwrap_or(true)
    {
        return Ok(false);
    }
    // Streamed BLAKE3 over a buffered reader: content address without
    // holding the recording in memory.
    let mut hasher = blake3::Hasher::new();
    let mut reader = std::io::BufReader::with_capacity(64 * 1024, source);
    hasher
        .update_reader(&mut reader)
        .map_err(|_| EngineError::Io)?;
    let hash = hasher.finalize().to_hex().to_string();
    std::fs::create_dir_all(blob_dir).map_err(|_| EngineError::Io)?;
    let dest = blob_dir.join(&hash);
    if !dest.is_file() {
        // Unique temp name (pid + sequence): concurrent ingests of the
        // same hash never share a temp file.
        static TEMP_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let seq = TEMP_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let tmp = blob_dir.join(format!(".{hash}.{}.{}.tmp", std::process::id(), seq));
        let copy = (|| -> Result<(), EngineError> {
            let mut source = std::fs::File::open(audio_path).map_err(|_| EngineError::Io)?;
            let mut writer = std::io::BufWriter::with_capacity(
                64 * 1024,
                std::fs::File::create(&tmp).map_err(|_| EngineError::Io)?,
            );
            std::io::copy(&mut source, &mut writer).map_err(|_| EngineError::Io)?;
            std::io::Write::flush(&mut writer).map_err(|_| EngineError::Io)?;
            Ok(())
        })();
        if let Err(err) = copy {
            let _ = std::fs::remove_file(&tmp);
            return Err(err);
        }
        if let Err(err) = std::fs::rename(&tmp, &dest) {
            let _ = std::fs::remove_file(&tmp);
            let _ = err;
            return Err(EngineError::Io);
        }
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
    /// A backup snapshot declared a format version this core does
    /// not understand; nothing was imported.
    #[error("unsupported backup version: {0}")]
    UnsupportedBackupVersion(u32),
}

#[cfg(test)]
#[path = "engine_tests.rs"]
mod tests;
