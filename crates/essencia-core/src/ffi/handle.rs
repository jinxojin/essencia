//! The exported workspace handle: every Kotlin-callable operation.

use std::sync::{Arc, MutexGuard};

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::crypto::VaultKey;
use crate::derive::smart_rule_matches_capture;
use crate::domain::{
    Capture, CollectionKind, SyncPrefs, SyncStamp, TAPE_TAG, TAPE_TAG_LEGACY, TaskStatus,
};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};
use crate::store::Database;
use crate::sync::EventBatch;
use crate::workspace::{CoreInner, Workspace};

use super::CoreError;
use super::records::*;

/// Open workspace handle for Kotlin: wraps the shared [`Workspace`]
/// (the one database + sync engine; ADR-0006).
///
/// Sync methods are blocking (rusqlite has no runtime); callers must invoke
/// them off the Android main thread. Every save goes through the engine, so
/// a row can never be written without its sealed sync event (PRINCIPLES §4).
#[derive(uniffi::Object)]
pub struct CoreHandle {
    workspace: Arc<Workspace>,
}

/// Every active capture, by paging (500/page) — workspace totals,
/// never a shell-loaded page.
fn enumerate_active_captures(db: &Database) -> Result<Vec<Capture>, CoreError> {
    let mut all = Vec::new();
    let mut before: Option<EntityId> = None;
    loop {
        let page = db.list_captures_page(500, before.as_ref())?;
        let exhausted = page.len() < 500;
        before = page.last().map(|capture| capture.id.clone());
        all.extend(page);
        if exhausted {
            break;
        }
    }
    Ok(all)
}

impl CoreHandle {
    fn lock(&self) -> Result<MutexGuard<'_, CoreInner>, CoreError> {
        self.workspace
            .lock()
            .map_err(|_| failure("core handle lock poisoned"))
    }

    fn new(db: Database, device_id: DeviceId, vault: VaultKey) -> Result<Arc<Self>, CoreError> {
        Ok(Arc::new(Self {
            workspace: Workspace::new(db, device_id, vault)?,
        }))
    }

    /// The whole workspace as a backup snapshot (active + trashed).
    /// Rust-only helper kept out of the `#[uniffi::export]` impl.
    fn load_workspace_backup(&self) -> Result<crate::backup::WorkspaceBackup, CoreError> {
        const BACKUP_LIMIT: usize = 100_000;
        let inner = self.lock()?;
        let speaker_profiles = inner
            .db
            .list_speaker_profiles()?
            .into_iter()
            .filter_map(|p| {
                let id = EntityId::parse(&p.id).ok()?;
                let hlc = if p.hlc.trim().is_empty() {
                    Hlc::ZERO
                } else {
                    Hlc::decode(p.hlc.trim()).unwrap_or(Hlc::ZERO)
                };
                let device = if p.device_id.trim().is_empty() {
                    DeviceId::legacy()
                } else {
                    DeviceId::parse(p.device_id.trim()).unwrap_or_else(|_| DeviceId::legacy())
                };
                Some(crate::domain::SyncedSpeakerProfile {
                    id,
                    display_name: p.display_name,
                    is_self: p.is_self,
                    embedding_b64: crate::domain::SyncedSpeakerProfile::encode_embedding_b64(
                        &p.embedding_blob,
                    ),
                    sample_count: p.sample_count.max(1),
                    updated_at: p.updated_at,
                    stamp: crate::domain::SyncStamp {
                        hlc,
                        device,
                        deleted: false,
                    },
                })
            })
            .collect();
        Ok(crate::backup::WorkspaceBackup {
            captures: inner.db.list_captures(BACKUP_LIMIT)?,
            events: inner.db.list_space_events(BACKUP_LIMIT)?,
            tasks: inner.db.list_tasks(BACKUP_LIMIT)?,
            collections: inner.db.list_collections(BACKUP_LIMIT)?,
            trashed_captures: inner.db.list_trashed_captures(BACKUP_LIMIT)?,
            speaker_profiles,
        })
    }

    /// The shared workspace behind this handle (Rust-only, not exported
    /// over UniFFI): the transport bridge (ADR-0006) borrows the same
    /// `Arc` so a sync session and Kotlin calls share one engine.
    pub fn workspace(&self) -> Arc<Workspace> {
        Arc::clone(&self.workspace)
    }
}

#[uniffi::export]
impl CoreHandle {
    /// Opens (creating/migrating) the workspace database at `path`.
    #[uniffi::constructor]
    pub fn open(
        path: String,
        device_id: String,
        vault_key_base64: String,
    ) -> Result<Arc<Self>, CoreError> {
        let device = DeviceId::parse(device_id)?;
        let vault = VaultKey::from_base64(&vault_key_base64)?;
        Self::new(Database::open(path)?, device, vault)
    }

    /// Opens an ephemeral in-memory workspace (tests, previews, showcase).
    #[uniffi::constructor]
    pub fn open_in_memory(
        device_id: String,
        vault_key_base64: String,
    ) -> Result<Arc<Self>, CoreError> {
        let device = DeviceId::parse(device_id)?;
        let vault = VaultKey::from_base64(&vault_key_base64)?;
        Self::new(Database::open_in_memory()?, device, vault)
    }

    /// This device's 16-hex id.
    pub fn device_id(&self) -> Result<String, CoreError> {
        Ok(self.lock()?.engine.device().to_string())
    }

    /// Encoded HLC clock head (diagnostics / About screen).
    pub fn last_hlc(&self) -> Result<String, CoreError> {
        Ok(self.lock()?.engine.last_hlc().encode())
    }

    /// Re-seals the sync log under a new vault key and adopts it
    /// (vault merge, ADR-0090): local records, ids, stamps, and
    /// peer cursors are preserved; only event envelopes change.
    /// Returns the number of events re-sealed (0 when already on
    /// the given vault). The caller must persist the same key
    /// (identity store) so the next launch opens under it.
    pub fn rewrap_vault(&self, new_vault_key_base64: String) -> Result<u32, CoreError> {
        let new_vault = VaultKey::from_base64(&new_vault_key_base64)?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        let count = engine.rewrap_vault(db, new_vault)?;
        Ok(u32::try_from(count).unwrap_or(u32::MAX))
    }

    /// Sealed events in this vault's sync log (0 when empty). The recovery
    /// flow reads it to tell an empty vault from one holding only tombstones,
    /// tasks, or paired devices (ADR-0110 §6.3).
    pub fn sealed_event_count(&self) -> Result<u64, CoreError> {
        Ok(self.lock()?.db.event_count()?)
    }

    /// Stamps, writes, and logs a capture. Returns the stamped record.
    pub fn save_capture(&self, capture: CaptureFfi) -> Result<CaptureFfi, CoreError> {
        let mut capture = capture.into_capture()?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Applies AI-group fields to a capture (ADR-0005/0008): summary,
    /// transcript, image caption, ai_status, discarded-image flag.
    /// `None` fields keep their stored values. The engine stamps a
    /// fresh `ai_stamp` from this device and seals an AI upsert event;
    /// user fields (title/body/tags) are untouched — apply those via
    /// `save_capture`.
    pub fn enrich_capture_ai(
        &self,
        id: String,
        summary: Option<String>,
        transcript: Option<String>,
        image_caption: Option<String>,
        ai_status: String,
        ai_discarded_image: bool,
    ) -> Result<CaptureFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut enrichment = inner
            .db
            .capture_raw(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        if let Some(summary) = summary {
            enrichment.summary = summary;
        }
        if let Some(transcript) = transcript {
            enrichment.transcript = Some(transcript);
        }
        if let Some(image_caption) = image_caption {
            enrichment.image_caption = Some(image_caption);
        }
        enrichment.ai_status = ai_status;
        enrichment.ai_discarded_image = ai_discarded_image;
        let CoreInner { db, engine } = &mut *inner;
        engine.enrich_capture(db, &enrichment)?;
        let stored = db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        Ok(CaptureFfi::from(&stored))
    }

    /// Convenience for the capture fast-path: a new text note.
    pub fn save_note(
        &self,
        title: String,
        body: String,
        created_at: Option<String>,
    ) -> Result<CaptureFfi, CoreError> {
        let mut capture = Capture::note(title, body, SyncStamp::legacy());
        capture.created_at = created_at;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Convenience for the voice fast-path: a new voice memo backed
    /// by a local WAV file (ADR-0008 speech path). `duration_ms`
    /// formats to desktop's `MM:SS` label; the transcript arrives
    /// later through `enrich_capture_ai`.
    pub fn save_voice_note(
        &self,
        title: String,
        audio_path: String,
        duration_ms: u64,
        blob_dir: String,
    ) -> Result<CaptureFfi, CoreError> {
        if audio_path.trim().is_empty() {
            return Err(failure("audio path required for a voice note"));
        }
        let mut capture = Capture::voice(title, audio_path.clone(), SyncStamp::legacy());
        capture.audio_duration = Some(format_duration_mm_ss(duration_ms));
        // Hash the recording into the blob store and point
        // `audio_asset` at it (mirroring `image_asset`), so the
        // audio can sync as a blob. An empty `blob_dir` keeps the
        // capture local-only (`backfill_audio_blobs` can ingest it
        // later); an unreadable file fails the save honestly.
        if !blob_dir.trim().is_empty() {
            let ingested = crate::engine::ingest_audio_blob_file(
                &audio_path,
                std::path::Path::new(&blob_dir),
                &mut capture,
            )?;
            if !ingested {
                return Err(failure("audio file could not be read"));
            }
        }
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Meeting Mode fast-path (ADR-0111 Phase 1): a new voice capture
    /// tagged with the canonical Tape Mode tag `tape` (the legacy
    /// `meeting` spelling stays read-compatible through `is_tape_tag`)
    /// whose body carries the user's `[MM:SS]` markers (never overwritten
    /// by the transcript — the transcript arrives later through
    /// `enrich_capture_ai`). The audio blob streams (BLAKE3 hash +
    /// temp-file copy) into the blob store *before* the DB lock is taken;
    /// the capture then writes under that lock, so a failure leaves no
    /// half-saved capture. `duration_ms` formats to the desktop `MM:SS`
    /// label; `ai_status` starts `idle` (the Map-Reduce run updates it).
    /// An empty `blob_dir` keeps the capture local-only; an unreadable
    /// audio file fails the save honestly.
    pub fn save_meeting_note(
        &self,
        title: String,
        body: String,
        audio_path: String,
        duration_ms: u64,
        blob_dir: String,
    ) -> Result<CaptureFfi, CoreError> {
        if audio_path.trim().is_empty() {
            return Err(failure("audio path required for a meeting note"));
        }
        let mut capture = Capture::voice(title, audio_path.clone(), SyncStamp::legacy());
        capture.body = body;
        // The invariant tag (ADR-0111 §3, Tape Mode slice 1): every
        // Meeting/Tape Mode capture carries the canonical `tape` tag, so
        // routing and filtering never depend on AI output.
        capture.tags = vec![TAPE_TAG.to_string()];
        capture.audio_duration = Some(format_duration_mm_ss(duration_ms));
        if !blob_dir.trim().is_empty() {
            let ingested = crate::engine::ingest_audio_blob_file(
                &audio_path,
                std::path::Path::new(&blob_dir),
                &mut capture,
            )?;
            if !ingested {
                return Err(failure("audio file could not be read"));
            }
        }
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Hashes every existing local voice recording that has an
    /// `audio_path` but no `audio_asset` into `blob_dir` and logs
    /// the updated captures (idempotent). Returns how many
    /// captures were backfilled.
    pub fn backfill_audio_blobs(&self, blob_dir: String) -> Result<u32, CoreError> {
        if blob_dir.trim().is_empty() {
            return Err(failure("blob directory required"));
        }
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        let count = engine.backfill_audio_blobs(db, std::path::Path::new(&blob_dir))?;
        Ok(u32::try_from(count).unwrap_or(u32::MAX))
    }

    /// The vault-synced sync preferences (both media kinds on
    /// until a prefs write lands).
    pub fn get_sync_prefs(&self) -> Result<SyncPrefsFfi, CoreError> {
        let inner = self.lock()?;
        Ok(SyncPrefsFfi::from(&inner.db.sync_prefs()?))
    }

    /// Sets and logs the vault-synced sync preferences; the write
    /// converges on both devices by HLC last-writer-wins and takes
    /// effect in the same sync session's post-batch blob phase.
    pub fn set_sync_prefs(
        &self,
        sync_images: bool,
        sync_audio: bool,
        allow_relay: bool,
    ) -> Result<SyncPrefsFfi, CoreError> {
        let mut prefs = SyncPrefs {
            sync_images,
            sync_audio,
            allow_relay,
            stamp: SyncStamp::legacy(),
        };
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_sync_prefs(db, &mut prefs)?;
        Ok(SyncPrefsFfi::from(&prefs))
    }

    /// Remembered sync events that failed to apply and were
    /// skipped (oldest first, capped). See `SyncFailureFfi`.
    pub fn sync_failures(&self) -> Result<Vec<SyncFailureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .sync_failures()?
            .into_iter()
            .map(|(event_id, reason)| SyncFailureFfi { event_id, reason })
            .collect())
    }

    /// Forgets the remembered failed sync events (the user
    /// dismissed the list in Settings > Sync).
    pub fn clear_sync_failures(&self) -> Result<(), CoreError> {
        let mut inner = self.lock()?;
        inner.db.clear_sync_failures()?;
        Ok(())
    }

    /// Saves an image file as a screenshot capture (ADR-0012): hashes
    /// the bytes (BLAKE3 content address), copies them into
    /// `blob_dir` under the hash when absent, and records the capture
    /// with `image_asset` pointing at it. The source file is left in
    /// place (callers own temp-file cleanup).
    pub fn save_image_capture(
        &self,
        image_path: String,
        title: String,
        blob_dir: String,
    ) -> Result<CaptureFfi, CoreError> {
        if image_path.trim().is_empty() || blob_dir.trim().is_empty() {
            return Err(failure("image path and blob directory required"));
        }
        let bytes =
            std::fs::read(&image_path).map_err(|e| failure(&format!("image read failed: {e}")))?;
        if bytes.is_empty() {
            return Err(failure("image file is empty"));
        }
        let hash = crate::crypto::content_hash(&bytes);
        std::fs::create_dir_all(&blob_dir)
            .map_err(|e| failure(&format!("blob directory create failed: {e}")))?;
        let dest = std::path::Path::new(&blob_dir).join(&hash);
        if !dest.is_file() {
            std::fs::write(&dest, &bytes)
                .map_err(|e| failure(&format!("image blob write failed: {e}")))?;
        }
        let title = if title.trim().is_empty() {
            "Image".to_owned()
        } else {
            title
        };
        let mut capture = Capture::screenshot(title, hash, SyncStamp::legacy());
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Replaces a capture's user text (title/body) and logs the save
    /// (ADR-0038 screenshot+text flow: the composer attaches typed
    /// input to an already-saved screenshot capture). A blank title
    /// keeps the existing one (screenshots arrive with a generated
    /// title the user may not want to retype).
    pub fn set_capture_text(
        &self,
        id: String,
        title: String,
        body: String,
    ) -> Result<CaptureFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        if !title.trim().is_empty() {
            capture.title = title;
        }
        capture.body = body;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Attaches a locally recorded WAV to an existing capture
    /// (ADR-0038 screenshot+voice flow: the recording lands on the
    /// screenshot capture instead of becoming its own voice note).
    /// `duration_ms` formats to the same `MM:SS` label as
    /// `save_voice_note`.
    pub fn attach_audio_to_capture(
        &self,
        id: String,
        audio_path: String,
        duration_ms: u64,
        blob_dir: String,
    ) -> Result<CaptureFfi, CoreError> {
        if audio_path.trim().is_empty() {
            return Err(failure("audio path required"));
        }
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        capture.audio_path = Some(audio_path.clone());
        capture.audio_duration = Some(format_duration_mm_ss(duration_ms));
        // Ingest into the blob store like `save_voice_note`; the
        // replaced audio blob is removed when no live capture
        // references it any more.
        let old_audio = capture.audio_asset.clone();
        if !blob_dir.trim().is_empty() {
            let ingested = crate::engine::ingest_audio_blob_file(
                &audio_path,
                std::path::Path::new(&blob_dir),
                &mut capture,
            )?;
            if !ingested {
                return Err(failure("audio file could not be read"));
            }
        }
        let new_audio = capture.audio_asset.clone();
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        if !blob_dir.trim().is_empty()
            && let Some(old_hash) = &old_audio
            && Some(old_hash) != new_audio.as_ref()
            && crate::crypto::is_valid_blob_hash(old_hash)
            && db.captures_with_audio_asset(old_hash)? == 0
        {
            // Best effort: an orphaned blob is harmless storage waste.
            let _ = std::fs::remove_file(std::path::Path::new(&blob_dir).join(old_hash));
        }
        Ok(CaptureFfi::from(&capture))
    }

    /// Replaces a capture's image blob with a new image file
    /// (ADR-0049 screenshot crop: the composer crops the saved
    /// screenshot and swaps the asset before enqueueing, so phone
    /// and desktop AI both process the cropped region). Hashes and
    /// stores the new bytes exactly like `save_image_capture`;
    /// the previous blob file is removed when no live capture
    /// references it any more.
    pub fn replace_capture_image(
        &self,
        id: String,
        image_path: String,
        blob_dir: String,
    ) -> Result<CaptureFfi, CoreError> {
        if image_path.trim().is_empty() || blob_dir.trim().is_empty() {
            return Err(failure("image path and blob directory required"));
        }
        let bytes =
            std::fs::read(&image_path).map_err(|e| failure(&format!("image read failed: {e}")))?;
        if bytes.is_empty() {
            return Err(failure("image file is empty"));
        }
        let hash = crate::crypto::content_hash(&bytes);
        std::fs::create_dir_all(&blob_dir)
            .map_err(|e| failure(&format!("blob directory create failed: {e}")))?;
        let dest = std::path::Path::new(&blob_dir).join(&hash);
        if !dest.is_file() {
            std::fs::write(&dest, &bytes)
                .map_err(|e| failure(&format!("image blob write failed: {e}")))?;
        }
        let entity = EntityId::parse(id)?;
        let (record, stale_blob) = {
            let mut inner = self.lock()?;
            let mut capture = inner
                .db
                .capture(&entity)?
                .ok_or_else(|| failure("capture not found"))?;
            let old = capture.image_asset.take();
            capture.image_asset = Some(hash.clone());
            let CoreInner { db, engine } = &mut *inner;
            engine.save_capture(db, &mut capture)?;
            let stale = match &old {
                Some(old_hash) if *old_hash != hash => {
                    let refs = db.captures_with_image_asset(old_hash)?;
                    (refs == 0).then(|| old_hash.clone())
                }
                _ => None,
            };
            (CaptureFfi::from(&capture), stale)
        };
        if let Some(old_hash) = stale_blob
            && crate::crypto::is_valid_blob_hash(&old_hash)
        {
            // Best effort: an orphaned blob is harmless storage
            // waste; a failed delete must not fail the crop. The
            // hash shape is checked so a crafted value can never
            // traverse out of the blob dir.
            let _ = std::fs::remove_file(std::path::Path::new(&blob_dir).join(old_hash));
        }
        Ok(record)
    }

    /// One active capture by id (`None` when absent or tombstoned).
    pub fn get_capture(&self, id: String) -> Result<Option<CaptureFfi>, CoreError> {
        let entity = EntityId::parse(id)?;
        let inner = self.lock()?;
        Ok(inner.db.capture(&entity)?.as_ref().map(CaptureFfi::from))
    }

    /// Active captures, most recently written first.
    pub fn list_captures(&self, limit: u32) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_captures(clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// One page of active captures continuing after `before_id`
    /// (the previous page's last capture; empty string = first
    /// page). A full page means more may follow; a short page is
    /// the end. See `store::Database::list_captures_page` (ADR-0076).
    pub fn list_captures_page(
        &self,
        limit: u32,
        before_id: String,
    ) -> Result<Vec<CaptureFfi>, CoreError> {
        let before = if before_id.is_empty() {
            None
        } else {
            Some(EntityId::parse(before_id)?)
        };
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_captures_page(clamp_limit(limit), before.as_ref())?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// Active-capture totals per kind, for filter-pill counts that
    /// describe the whole workspace rather than the loaded pages.
    pub fn capture_kind_counts(&self) -> Result<Vec<KindCountFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .capture_kind_counts()?
            .into_iter()
            .map(|(kind, count)| KindCountFfi { kind, count })
            .collect())
    }

    /// Workspace-wide count of active captures carrying the Tape Mode
    /// invariant tag — canonical `tape` or legacy `meeting`, both
    /// case-insensitive (ADR-0111 §3): the Library Meeting pill badge and
    /// the meeting filter's pagination stop — never a loaded-page count.
    pub fn meeting_capture_count(&self) -> Result<u32, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .count_captures_with_tags(&[TAPE_TAG, TAPE_TAG_LEGACY])?)
    }

    /// Tombstones a capture and logs the delete. Returns the stamped record.
    pub fn delete_capture(&self, id: String) -> Result<CaptureFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        let CoreInner { db, engine } = &mut *inner;
        engine.delete_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Moves a capture to Trash (USER group): hidden from active
    /// lists/search, recoverable via `restore_capture`, permanent
    /// removal via `delete_capture` (tombstone stub remains).
    /// Trashing an already-trashed capture is a no-op success.
    pub fn trash_capture(&self, id: String) -> Result<CaptureFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        if capture.trashed_at.is_some() {
            return Ok(CaptureFfi::from(&capture));
        }
        let CoreInner { db, engine } = &mut *inner;
        engine.trash_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Restores a trashed capture to the active list. Restoring an
    /// active capture is a no-op success.
    pub fn restore_capture(&self, id: String) -> Result<CaptureFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        if capture.trashed_at.is_none() {
            return Ok(CaptureFfi::from(&capture));
        }
        let CoreInner { db, engine } = &mut *inner;
        engine.restore_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
    }

    /// Trashed captures, most recently written first.
    pub fn list_trashed_captures(&self, limit: u32) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_trashed_captures(clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// FTS5 search over active captures (BM25 order).
    pub fn search_captures(&self, query: String, limit: u32) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .search(&query, clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// Ask Vault capture search (T28): strict FTS5 AND first, then a
    /// stopword-stripped OR/BM25 relaxed fill when strict underfills.
    /// Ask-only — the Search tab keeps [`Self::search_captures`].
    pub fn search_captures_for_ask(
        &self,
        query: String,
        limit: u32,
    ) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .search_captures_for_ask(&query, clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// Active captures awaiting (re-)embedding for `model_id` (ADR-0109
    /// Phase 2 staleness queue): active, non-blank captures that lack a
    /// row for the model or whose stored `content_hash` no longer matches
    /// their canonical embedding text. Oldest first, at most `limit`.
    pub fn list_captures_needing_embedding(
        &self,
        model_id: String,
        limit: u32,
    ) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_captures_needing_embedding(&model_id, clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// Ready-to-embed `(capture_id, content_hash, text)` payloads for
    /// `model_id` (ADR-0109): keeps canonical text and BLAKE3 hashing in
    /// Rust so the shell never drifts from `embedding_index_stats`.
    pub fn list_embed_inputs(
        &self,
        model_id: String,
        limit: u32,
    ) -> Result<Vec<EmbedInputFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_captures_needing_embedding(&model_id, clamp_limit(limit))?
            .into_iter()
            .map(|capture| {
                let text = crate::search_hybrid::embedding_source_text(&capture);
                let content_hash = crate::search_hybrid::embedding_content_hash(&text);
                EmbedInputFfi {
                    capture_id: capture.id.to_string(),
                    content_hash,
                    text,
                }
            })
            .collect())
    }

    /// Stores one capture's embedding vector for `model_id` (ADR-0109
    /// Phase 2). The core L2-normalizes defensively before persisting
    /// and rejects an empty, all-zero, or non-finite vector (nothing
    /// is written; the capture stays in the staleness queue);
    /// `content_hash` must be the hash of the canonical embedding text
    /// the vector was computed from, so later edits mark it stale.
    pub fn upsert_capture_embedding(
        &self,
        capture_id: String,
        model_id: String,
        content_hash: String,
        vec: Vec<f32>,
    ) -> Result<(), CoreError> {
        let id = EntityId::parse(capture_id)?;
        let mut inner = self.lock()?;
        inner
            .db
            .upsert_capture_embedding(&id, &model_id, &content_hash, &vec)?;
        Ok(())
    }

    /// Embedding-index freshness for `model_id` (Settings > Local Models
    /// progress). Honest counts only — no fabricated progress.
    pub fn embedding_index_stats(&self, model_id: String) -> Result<EmbeddingStatsFfi, CoreError> {
        let inner = self.lock()?;
        let stats = inner.db.embedding_index_stats(&model_id)?;
        Ok(EmbeddingStatsFfi {
            indexed_count: stats.indexed_count as i64,
            total_active_count: stats.total_active_count as i64,
        })
    }

    /// Hybrid search (ADR-0109 §3): FTS5 BM25 fused with the exact-cosine
    /// semantic leg over `model_id` embeddings by Reciprocal Rank Fusion.
    /// An empty `query_vec` (no embedding model installed / no query
    /// vector yet) falls back transparently to plain FTS5, as does an
    /// all-zero or non-finite one; a usable `query_vec` is L2-normalized
    /// in the core before scoring.
    pub fn search_captures_hybrid(
        &self,
        query: String,
        query_vec: Vec<f32>,
        model_id: String,
        limit: u32,
    ) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .search_hybrid(&query, &query_vec, &model_id, clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// Ask Vault hybrid search (T28): strict hybrid first, then the
    /// relaxed lexical fill when it underfills. Ask-only — the Search
    /// tab keeps [`Self::search_captures_hybrid`]. An empty
    /// `query_vec` falls back to the FTS-only Ask pairing.
    pub fn search_captures_hybrid_for_ask(
        &self,
        query: String,
        query_vec: Vec<f32>,
        model_id: String,
        limit: u32,
    ) -> Result<Vec<CaptureFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .search_hybrid_for_ask(&query, &query_vec, &model_id, clamp_limit(limit))?
            .iter()
            .map(CaptureFfi::from)
            .collect())
    }

    /// Semantic-leg candidates with their raw cosine scores (ADR-0109
    /// Phase 2): active captures with a `model_id` embedding above the
    /// noise floor, best first. Exposed for grounding/debug surfaces.
    pub fn search_embedding_candidates(
        &self,
        query_vec: Vec<f32>,
        model_id: String,
        limit: u32,
    ) -> Result<Vec<EmbedCandidateFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .embedding_candidates(&query_vec, &model_id, clamp_limit(limit))?
            .into_iter()
            .map(|(id, score)| EmbedCandidateFfi {
                capture_id: id.to_string(),
                score,
            })
            .collect())
    }

    /// Case-insensitive multi-token search over active tasks (`title` / `due_label`).
    pub fn search_tasks(&self, query: String, limit: u32) -> Result<Vec<TaskFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .search_tasks(&query, clamp_limit(limit))?
            .iter()
            .map(TaskFfi::from)
            .collect())
    }

    /// Ask Vault task search (T28): strict AND first, then a
    /// stopword-stripped any-term relaxed fill when strict underfills.
    /// Ask-only — other surfaces keep [`Self::search_tasks`].
    pub fn search_tasks_for_ask(
        &self,
        query: String,
        limit: u32,
    ) -> Result<Vec<TaskFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .search_tasks_for_ask(&query, clamp_limit(limit))?
            .iter()
            .map(TaskFfi::from)
            .collect())
    }

    /// Stamps, writes, and logs a task.
    pub fn save_task(&self, task: TaskFfi) -> Result<TaskFfi, CoreError> {
        let mut task = task.into_task()?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_task(db, &mut task)?;
        Ok(TaskFfi::from(&task))
    }

    /// Changes a task's status (`upcoming`/`overdue`/`completed`) and logs it.
    pub fn set_task_status(&self, id: String, status: String) -> Result<TaskFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let status = TaskStatus::parse(&status).ok_or_else(|| failure("invalid task status"))?;
        let mut inner = self.lock()?;
        let mut task = inner
            .db
            .task(&entity)?
            .ok_or_else(|| failure("task not found"))?;
        task.status = status;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_task(db, &mut task)?;
        Ok(TaskFfi::from(&task))
    }

    /// Active tasks, most recently written first.
    pub fn list_tasks(&self, limit: u32) -> Result<Vec<TaskFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_tasks(clamp_limit(limit))?
            .iter()
            .map(TaskFfi::from)
            .collect())
    }

    /// Tombstones a task and logs the delete (ADR-0086 inspector
    /// parity). Returns the stamped (deleted) record; active task
    /// lists exclude it, and the tombstone merges on sync.
    pub fn delete_task(&self, id: String) -> Result<TaskFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let mut task = inner
            .db
            .task(&entity)?
            .ok_or_else(|| failure("task not found"))?;
        let CoreInner { db, engine } = &mut *inner;
        engine.delete_task(db, &mut task)?;
        Ok(TaskFfi::from(&task))
    }

    /// Inspector context over the whole workspace (ADR-0086):
    /// this capture's tasks, its derived smart-collection
    /// memberships, and every smart collection's live member
    /// count. Enumerates active captures by paging, so counts are
    /// workspace totals — never the shell's loaded page.
    pub fn inspector_context(&self, id: String) -> Result<InspectorContextFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let inner = self.lock()?;
        let all = enumerate_active_captures(&inner.db)?;
        // Existence includes trashed captures (the Trash inspector
        // opens them): enumerating active captures only must not
        // make a trashed source look missing. Smart membership
        // and counts still derive over active captures below.
        let source_exists = inner
            .db
            .capture_raw(&entity)?
            .is_some_and(|capture| !capture.stamp.deleted);
        if !source_exists {
            return Err(failure("capture not found"));
        }
        // Bounded by the workspace's task/collection counts in
        // practice; both lists are small next to captures.
        let tasks = inner
            .db
            .list_tasks(1_000_000)?
            .into_iter()
            .filter(|task| task.capture_id.as_ref() == Some(&entity))
            .map(|task| TaskFfi::from(&task))
            .collect::<Vec<_>>();
        let collections = inner.db.list_collections(1_000_000)?;
        let mut smart_collection_ids = Vec::new();
        let mut smart_counts = Vec::new();
        for collection in collections
            .iter()
            .filter(|collection| collection.kind == CollectionKind::Smart)
        {
            let rule = collection.rule.as_deref().unwrap_or("");
            let mut count = 0u32;
            for capture in &all {
                if smart_rule_matches_capture(rule, capture, &all) {
                    count += 1;
                    if capture.id == entity {
                        smart_collection_ids.push(collection.id.to_string());
                    }
                }
            }
            smart_counts.push(CollectionCountFfi {
                collection_id: collection.id.to_string(),
                count,
            });
        }
        Ok(InspectorContextFfi {
            tasks,
            smart_collection_ids,
            smart_counts,
        })
    }

    /// Stamps, writes, and logs a collection.
    pub fn save_collection(&self, collection: CollectionFfi) -> Result<CollectionFfi, CoreError> {
        let mut collection = collection.into_collection()?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_collection(db, &mut collection)?;
        Ok(CollectionFfi::from(&collection))
    }

    /// Active collections, most recently written first.
    pub fn list_collections(&self, limit: u32) -> Result<Vec<CollectionFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_collections(clamp_limit(limit))?
            .iter()
            .map(CollectionFfi::from)
            .collect())
    }

    /// Replaces a capture's manual collection memberships (ADR-0079):
    /// USER-group edit through the engine, so it stamps fresh and
    /// logs a sync event. Every id must parse and name a live
    /// collection (the membership join enforces it too); duplicates
    /// collapse, order is kept.
    pub fn set_capture_collections(
        &self,
        id: String,
        collection_ids: Vec<String>,
    ) -> Result<CaptureFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut wanted: Vec<EntityId> = Vec::new();
        for raw in collection_ids {
            let parsed = EntityId::parse(raw)?;
            if !wanted.contains(&parsed) {
                wanted.push(parsed);
            }
        }
        let mut inner = self.lock()?;
        for collection_id in &wanted {
            if inner.db.collection(collection_id)?.is_none() {
                return Err(failure("collection not found"));
            }
        }
        let CoreInner { db, engine } = &mut *inner;
        let mut capture = db
            .capture_raw(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        capture.collection_ids = wanted;
        engine.save_capture(db, &mut capture)?;
        let stored = db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        Ok(CaptureFfi::from(&stored))
    }

    /// Renames a collection (ADR-0079 manage surface): loads the
    /// stored record, sets the trimmed name, and saves through the
    /// engine so the rename stamps fresh and logs a sync event.
    /// Blank names and unknown/tombstoned ids reject.
    pub fn rename_collection(&self, id: String, name: String) -> Result<CollectionFfi, CoreError> {
        let name = name.trim();
        if name.is_empty() {
            return Err(failure("collection name is blank"));
        }
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        let mut collection = db
            .collection(&entity)?
            .ok_or_else(|| failure("collection not found"))?;
        collection.name = name.to_string();
        engine.save_collection(db, &mut collection)?;
        Ok(CollectionFfi::from(&collection))
    }

    /// Derived member capture ids for every smart collection over
    /// the whole workspace (Library Collections sub-tab filtering,
    /// 2026-12-14). One enumeration, one row per smart collection;
    /// manual memberships stay on the captures' own collection_ids.
    pub fn smart_collection_members(&self) -> Result<Vec<CollectionMembersFfi>, CoreError> {
        let inner = self.lock()?;
        let all = enumerate_active_captures(&inner.db)?;
        let collections = inner.db.list_collections(1_000_000)?;
        Ok(collections
            .iter()
            .filter(|collection| collection.kind == CollectionKind::Smart)
            .map(|collection| {
                let rule = collection.rule.as_deref().unwrap_or("");
                CollectionMembersFfi {
                    collection_id: collection.id.to_string(),
                    capture_ids: all
                        .iter()
                        .filter(|capture| smart_rule_matches_capture(rule, capture, &all))
                        .map(|capture| capture.id.to_string())
                        .collect(),
                }
            })
            .collect())
    }

    /// Live member counts for every active collection over the whole
    /// workspace (Collections list rows; desktop live-count parity):
    /// manual members ride the captures' own collection_ids, smart
    /// members derive from the rule. One enumeration, both kinds —
    /// never the shell's loaded pages.
    pub fn collection_member_counts(&self) -> Result<Vec<CollectionCountFfi>, CoreError> {
        let inner = self.lock()?;
        let all = enumerate_active_captures(&inner.db)?;
        let collections = inner.db.list_collections(1_000_000)?;
        Ok(collections
            .iter()
            .map(|collection| {
                let count = match collection.kind {
                    CollectionKind::Smart => {
                        let rule = collection.rule.as_deref().unwrap_or("");
                        all.iter()
                            .filter(|capture| smart_rule_matches_capture(rule, capture, &all))
                            .count()
                    }
                    CollectionKind::Manual => all
                        .iter()
                        .filter(|capture| capture.collection_ids.contains(&collection.id))
                        .count(),
                };
                CollectionCountFfi {
                    collection_id: collection.id.to_string(),
                    count: count as u32,
                }
            })
            .collect())
    }

    /// Tombstones a collection and logs the delete (ADR-0079).
    /// Member captures keep their stored ids; the collection simply
    /// stops listing, matching desktop delete semantics.
    pub fn delete_collection(&self, id: String) -> Result<CollectionFfi, CoreError> {
        let entity = EntityId::parse(id)?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        let mut collection = db
            .collection(&entity)?
            .ok_or_else(|| failure("collection not found"))?;
        collection.stamp.deleted = true;
        engine.save_collection(db, &mut collection)?;
        Ok(CollectionFfi::from(&collection))
    }

    /// Stamps, writes, and logs a calendar event.
    pub fn save_space_event(&self, event: SpaceEventFfi) -> Result<SpaceEventFfi, CoreError> {
        let mut event = event.into_space_event()?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_space_event(db, &mut event)?;
        Ok(SpaceEventFfi::from(&event))
    }

    /// Active calendar events, most recently written first.
    pub fn list_space_events(&self, limit: u32) -> Result<Vec<SpaceEventFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_space_events(clamp_limit(limit))?
            .iter()
            .map(SpaceEventFfi::from)
            .collect())
    }

    /// Media size preview for a backup export: stats every distinct
    /// referenced blob under `blob_dir` (the shell's blob store).
    /// Missing files are counted, not errors — the export reports
    /// them honestly instead of failing.
    pub fn backup_media_summary(
        &self,
        blob_dir: String,
    ) -> Result<BackupMediaSummaryFfi, CoreError> {
        if blob_dir.trim().is_empty() {
            return Err(failure("blob directory required"));
        }
        let hashes = self.load_workspace_backup()?.media_hashes();
        let dir = std::path::Path::new(&blob_dir);
        let mut summary = BackupMediaSummaryFfi {
            file_count: 0,
            total_bytes: 0,
            missing_count: 0,
        };
        for hash in &hashes {
            match std::fs::metadata(dir.join(hash)) {
                Ok(meta) if meta.is_file() => {
                    summary.file_count += 1;
                    summary.total_bytes += meta.len();
                }
                _ => summary.missing_count += 1,
            }
        }
        Ok(summary)
    }

    /// Renders the full workspace backup (ADR-0036): `backup.json`,
    /// `TASKS.md`, `COLLECTIONS.md`, and one Markdown file per active
    /// capture, mirroring the desktop exporter's file tree. Pure
    /// rendering over the store snapshot — the shell owns writing.
    pub fn render_workspace_backup(&self) -> Result<BackupFilesFfi, CoreError> {
        let backup = self.load_workspace_backup()?;
        let rendered = backup.files().map_err(|e| failure(&e))?;
        Ok(BackupFilesFfi {
            media_hashes: rendered.media_hashes,
            files: rendered
                .files
                .into_iter()
                .map(|(relative_path, contents)| BackupTextFileFfi {
                    relative_path,
                    contents,
                })
                .collect(),
            capture_count: rendered.capture_count as u32,
            task_count: rendered.task_count as u32,
            collection_count: rendered.collection_count as u32,
            event_count: rendered.event_count as u32,
            speaker_profile_count: rendered.speaker_profile_count as u32,
        })
    }

    /// One capture rendered as a Markdown file (the inspector share
    /// sheet's Markdown format): the exact `captures/<slug>.md` the
    /// backup exporter writes, via `backup::render_capture_markdown`.
    pub fn render_capture_markdown(&self, capture_id: String) -> Result<String, CoreError> {
        let entity = EntityId::parse(capture_id)?;
        let backup = self.load_workspace_backup()?;
        let capture = backup
            .captures
            .iter()
            .chain(&backup.trashed_captures)
            .find(|capture| capture.id == entity)
            .ok_or_else(|| failure("capture not found"))?;
        let linked: Vec<_> = backup
            .tasks
            .iter()
            .filter(|task| task.capture_id.as_ref() == Some(&entity))
            .cloned()
            .collect();
        Ok(crate::backup::render_capture_markdown(capture, &linked))
    }

    /// One collection rendered as a single Markdown file (the Library
    /// Collection Share sheet): members resolve workspace-wide —
    /// manual membership from stored capture ids, smart membership
    /// from the rule — trashed captures never appear, and tasks
    /// linked to members join their capture's section. Text only;
    /// unknown and tombstoned collection ids reject.
    pub fn render_collection_markdown(&self, collection_id: String) -> Result<String, CoreError> {
        let entity = EntityId::parse(collection_id)?;
        let backup = self.load_workspace_backup()?;
        let collection = backup
            .collections
            .iter()
            .find(|collection| collection.id == entity)
            .ok_or_else(|| failure("collection not found"))?;
        // `list_captures` is active-only (deleted and trashed rows are
        // filtered in SQL), so members never include trashed captures.
        let members: Vec<Capture> = match collection.kind {
            CollectionKind::Manual => backup
                .captures
                .iter()
                .filter(|capture| capture.collection_ids.contains(&entity))
                .cloned()
                .collect(),
            CollectionKind::Smart => {
                let rule = collection.rule.as_deref().unwrap_or("");
                backup
                    .captures
                    .iter()
                    .filter(|capture| smart_rule_matches_capture(rule, capture, &backup.captures))
                    .cloned()
                    .collect()
            }
        };
        let tasks: Vec<_> = backup
            .tasks
            .iter()
            .filter(|task| {
                task.capture_id
                    .as_ref()
                    .is_some_and(|id| members.iter().any(|member| member.id == *id))
            })
            .cloned()
            .collect();
        Ok(crate::backup::render_collection_markdown(
            collection, &members, &tasks,
        ))
    }

    /// Merges a `backup.json` snapshot into the workspace (ADR-0075):
    /// records apply through the peer-apply path under their own
    /// stamps, so newer local rows win and nothing local-only is
    /// deleted. Unsupported snapshot versions are rejected.
    pub fn import_workspace_backup(&self, json: String) -> Result<BackupImportFfi, CoreError> {
        // The core rejects unsupported versions in `from_json`;
        // keep the distinct user-facing message for that case.
        let snapshot = crate::backup::BackupSnapshot::from_json(&json).map_err(|err| {
            if err.to_string().contains("unsupported backup version") {
                failure("unsupported backup version")
            } else {
                failure("not a valid backup.json")
            }
        })?;
        snapshot.data.validate_ids().map_err(|e| failure(&e))?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        let outcome = engine.import_backup(db, &snapshot)?;
        Ok(BackupImportFfi {
            captures: outcome.captures as u32,
            trashed_captures: outcome.trashed_captures as u32,
            tasks: outcome.tasks as u32,
            collections: outcome.collections as u32,
            events: outcome.events as u32,
            speaker_profiles: outcome.speaker_profiles as u32,
        })
    }

    /// Permanently purges trashed captures older than 30 days
    /// relative to `now_local` (`YYYY-MM-DDTHH:MM:SS`, floating
    /// local — the same shape `trashed_at` is written in, so the
    /// ISO strings compare lexicographically). Each purge is a
    /// tombstone delete through the engine (logged for sync).
    /// Returns the number purged.
    pub fn purge_expired_trash(&self, now_local: String) -> Result<u32, CoreError> {
        const TRASH_RETENTION_DAYS: i64 = 30;
        let now = chrono::NaiveDateTime::parse_from_str(&now_local, "%Y-%m-%dT%H:%M:%S")
            .map_err(|_| failure("invalid timestamp"))?;
        let cutoff = (now - chrono::Duration::days(TRASH_RETENTION_DAYS))
            .format("%Y-%m-%dT%H:%M:%S")
            .to_string();
        let mut inner = self.lock()?;
        let expired: Vec<crate::domain::Capture> = inner
            .db
            .list_trashed_captures(100_000)?
            .into_iter()
            .filter(|c| {
                c.trashed_at
                    .as_ref()
                    .is_some_and(|trashed_at| trashed_at.as_str() < cutoff.as_str())
            })
            .collect();
        let mut purged = 0u32;
        for mut capture in expired {
            let CoreInner { db, engine } = &mut *inner;
            engine.delete_capture(db, &mut capture)?;
            purged += 1;
        }
        Ok(purged)
    }

    /// Permanently purges every trashed capture (tombstone deletes
    /// through the engine). Returns the number purged.
    pub fn empty_trash(&self) -> Result<u32, CoreError> {
        let mut inner = self.lock()?;
        let trashed: Vec<crate::domain::Capture> = inner.db.list_trashed_captures(100_000)?;
        let mut purged = 0u32;
        for mut capture in trashed {
            let CoreInner { db, engine } = &mut *inner;
            engine.delete_capture(db, &mut capture)?;
            purged += 1;
        }
        Ok(purged)
    }

    /// Serialized next outbound `EventBatch` JSON for `peer_device_id`
    /// starting after log `seq` (peer-authored events excluded). An empty
    /// batch means the peer is fully caught up.
    pub fn outbound_batch_json(
        &self,
        peer_device_id: String,
        after_seq: i64,
        limit: u32,
    ) -> Result<String, CoreError> {
        let peer = DeviceId::parse(peer_device_id)?;
        let inner = self.lock()?;
        let events = inner
            .db
            .events_since_except(after_seq, &peer, clamp_limit(limit))?;
        let batch = EventBatch::new(inner.engine.device().clone(), events);
        serde_json::to_string(&batch).map_err(|_| failure("failed to encode batch"))
    }

    /// Applies one inbound `EventBatch` JSON (see `SYNC_PROTOCOL.md` §5).
    /// Failed events are reported, never silently swallowed.
    pub fn apply_batch_json(&self, json: String) -> Result<BatchOutcomeFfi, CoreError> {
        let batch: EventBatch =
            serde_json::from_str(&json).map_err(|_| failure("invalid batch json"))?;
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        let outcome = engine.apply_batch(db, &batch)?;
        Ok(BatchOutcomeFfi {
            applied: outcome.applied as i64,
            duplicate: outcome.duplicate as i64,
            stale: outcome.stale as i64,
            failed: outcome
                .failed
                .iter()
                .map(|f| format!("{}: {}", f.event_id, f.reason))
                .collect(),
        })
    }

    /// Records/updates a paired device (public addressing only).
    pub fn upsert_paired_device(
        &self,
        device_id: String,
        label: String,
        public_key_base64: String,
        node_id: Option<String>,
        server_url: Option<String>,
    ) -> Result<(), CoreError> {
        let device = DeviceId::parse(device_id)?;
        let public = URL_SAFE_NO_PAD
            .decode(public_key_base64)
            .map_err(|_| failure("public key is not valid base64"))?;
        if public.len() != 32 {
            return Err(failure("public key must be 32 bytes"));
        }
        self.lock()?.db.upsert_device(
            &device,
            &label,
            &public,
            node_id.as_deref(),
            server_url.as_deref(),
        )?;
        Ok(())
    }

    /// Removes a paired device (unpair). Returns whether it was paired.
    pub fn remove_paired_device(&self, device_id: String) -> Result<bool, CoreError> {
        let device = DeviceId::parse(device_id)?;
        let mut inner = self.lock()?;
        Ok(inner.db.remove_device(&device)?)
    }

    /// All paired devices, in pairing order.
    pub fn paired_devices(&self) -> Result<Vec<PairedDeviceFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .paired_devices()?
            .iter()
            .map(|d| PairedDeviceFfi {
                device_id: d.device_id.clone(),
                label: d.label.clone(),
                node_id: d.node_id.clone(),
                server_url: d.server_url.clone(),
            })
            .collect())
    }

    // ---- Tape speaker profiles & attributed segments (ADR-0112) ----

    /// Active (`deleted = 0`) saved voice profiles, self first then by name.
    pub fn list_speaker_profiles(&self) -> Result<Vec<SpeakerProfileFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_speaker_profiles()?
            .into_iter()
            .map(|p| SpeakerProfileFfi {
                id: p.id,
                display_name: p.display_name,
                is_self: p.is_self,
                sample_count: p.sample_count,
                updated_at: p.updated_at,
            })
            .collect())
    }

    /// Inserts or updates a saved voice profile. Clears any prior `is_self`
    /// profile in the same transaction when `is_self` is true.
    pub fn upsert_speaker_profile(
        &self,
        id: String,
        display_name: String,
        is_self: bool,
        embedding_bytes: Vec<u8>,
        sample_count: u32,
        now: String,
    ) -> Result<(), CoreError> {
        let mut inner = self.lock()?;
        if let Ok(entity_id) = EntityId::parse(&id) {
            let CoreInner { db, engine, .. } = &mut *inner;
            engine.save_speaker_profile(
                db,
                entity_id,
                &display_name,
                is_self,
                &embedding_bytes,
                sample_count,
                &now,
            )?;
        } else {
            inner.db.upsert_speaker_profile(
                &id,
                &display_name,
                is_self,
                &embedding_bytes,
                sample_count,
                &now,
            )?;
        }
        Ok(())
    }

    /// Trims and updates an active speaker profile's display name.
    pub fn rename_speaker_profile(
        &self,
        id: String,
        new_display_name: String,
        now: String,
    ) -> Result<(), CoreError> {
        let mut inner = self.lock()?;
        if let Ok(entity_id) = EntityId::parse(&id) {
            let CoreInner { db, engine, .. } = &mut *inner;
            engine.rename_speaker_profile(db, &entity_id, &new_display_name, &now)?;
        } else {
            inner
                .db
                .rename_speaker_profile(&id, &new_display_name, &now)?;
        }
        Ok(())
    }

    /// Soft-deletes a speaker profile and zeroes its voiceprint bytes (`X''`).
    pub fn delete_speaker_profile(&self, id: String, now: String) -> Result<(), CoreError> {
        let mut inner = self.lock()?;
        if let Ok(entity_id) = EntityId::parse(&id) {
            let CoreInner { db, engine, .. } = &mut *inner;
            engine.delete_speaker_profile(db, &entity_id, &now)?;
        } else {
            inner.db.delete_speaker_profile(&id, &now)?;
        }
        Ok(())
    }

    /// Replaces all attributed segments for one capture transactionally.
    pub fn replace_tape_segments(
        &self,
        capture_id: String,
        segments: Vec<TapeSegmentFfi>,
    ) -> Result<(), CoreError> {
        let mapped: Vec<crate::diarization::AttributedSegment> = segments
            .into_iter()
            .map(|s| crate::diarization::AttributedSegment {
                seq: s.seq,
                start_ms: s.start_ms,
                end_ms: s.end_ms,
                cluster_id: s.cluster_id,
                speaker_profile_id: s.speaker_profile_id,
                speaker_label: s.speaker_label,
                text: s.text,
            })
            .collect();
        let all_profile_ids_canonical = mapped.iter().all(|s| {
            s.speaker_profile_id
                .as_deref()
                .is_none_or(|pid| EntityId::parse(pid).is_ok())
        });
        let mut inner = self.lock()?;
        if all_profile_ids_canonical && let Ok(entity_id) = EntityId::parse(&capture_id) {
            let CoreInner { db, engine, .. } = &mut *inner;
            engine.replace_tape_segments_synced(db, &entity_id, &mapped)?;
        } else {
            inner.db.replace_tape_segments(&capture_id, &mapped)?;
        }
        Ok(())
    }

    /// Lists attributed segments for one capture ordered by `seq ASC`.
    pub fn list_tape_segments(&self, capture_id: String) -> Result<Vec<TapeSegmentFfi>, CoreError> {
        let inner = self.lock()?;
        Ok(inner
            .db
            .list_tape_segments(&capture_id)?
            .into_iter()
            .map(|s| TapeSegmentFfi {
                seq: s.seq,
                start_ms: s.start_ms,
                end_ms: s.end_ms,
                cluster_id: s.cluster_id,
                speaker_profile_id: s.speaker_profile_id,
                speaker_label: s.speaker_label,
                text: s.text,
            })
            .collect())
    }

    /// Renames a speaker cluster on one capture, re-materializes
    /// `captures.transcript`, and updates the capture's `0009` FTS5 row.
    pub fn rename_tape_speaker(
        &self,
        capture_id: String,
        cluster_id: u32,
        new_label: String,
        profile_id: Option<String>,
    ) -> Result<String, CoreError> {
        let profile_id_canonical = profile_id
            .as_deref()
            .is_none_or(|pid| EntityId::parse(pid).is_ok());
        let mut inner = self.lock()?;
        if profile_id_canonical && let Ok(entity_id) = EntityId::parse(&capture_id) {
            let existing_canonical = inner.db.list_tape_segments(&capture_id)?.iter().all(|s| {
                s.speaker_profile_id
                    .as_deref()
                    .is_none_or(|pid| EntityId::parse(pid).is_ok())
            });
            if existing_canonical {
                let CoreInner { db, engine, .. } = &mut *inner;
                let (transcript, _) = engine.rename_tape_speaker(
                    db,
                    &entity_id,
                    cluster_id,
                    &new_label,
                    profile_id.as_deref(),
                )?;
                return Ok(transcript);
            }
        }
        Ok(inner.db.rename_tape_speaker(
            &capture_id,
            cluster_id,
            &new_label,
            profile_id.as_deref(),
        )?)
    }

    /// Merges one speaker cluster on one capture into another (ADR-0112
    /// Slice 3): source segments take the target's cluster, label, and
    /// profile; `tape_segments`, `captures.transcript`, and the `0009` FTS5
    /// row update in one transaction. Returns the new transcript.
    pub fn merge_tape_speakers(
        &self,
        capture_id: String,
        source_cluster_id: u32,
        target_cluster_id: u32,
    ) -> Result<String, CoreError> {
        let mut inner = self.lock()?;
        if let Ok(entity_id) = EntityId::parse(&capture_id) {
            let existing_canonical = inner.db.list_tape_segments(&capture_id)?.iter().all(|s| {
                s.speaker_profile_id
                    .as_deref()
                    .is_none_or(|pid| EntityId::parse(pid).is_ok())
            });
            if existing_canonical {
                let CoreInner { db, engine, .. } = &mut *inner;
                let (transcript, _) = engine.merge_tape_speakers(
                    db,
                    &entity_id,
                    source_cluster_id,
                    target_cluster_id,
                )?;
                return Ok(transcript);
            }
        }
        Ok(inner
            .db
            .merge_tape_speakers(&capture_id, source_cluster_id, target_cluster_id)?)
    }

    /// Enrolls one voice sample into a speaker profile (ADR-0112 Slice 3).
    /// When `existing_profile_id` names an active profile, the sample merges
    /// into its voiceprint with a running average; otherwise a fresh profile
    /// is created. Returns the profile id.
    pub fn remember_speaker_voice(
        &self,
        existing_profile_id: Option<String>,
        display_name: String,
        is_self: bool,
        embedding_bytes: Vec<u8>,
        now: String,
    ) -> Result<String, CoreError> {
        let mut inner = self.lock()?;
        let trimmed_opt = existing_profile_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let parsed = match trimmed_opt {
            None => Some(EntityId::new()),
            Some(raw) => EntityId::parse(raw).ok(),
        };
        if let Some(entity_id) = parsed {
            let CoreInner { db, engine, .. } = &mut *inner;
            let (id, _) = engine.remember_speaker_voice(
                db,
                Some(&entity_id),
                &display_name,
                is_self,
                &embedding_bytes,
                &now,
            )?;
            Ok(id.to_string())
        } else {
            Ok(inner.db.remember_speaker_voice(
                existing_profile_id.as_deref(),
                &display_name,
                is_self,
                &embedding_bytes,
                &now,
            )?)
        }
    }

    /// Medoid consensus over enrollment voice samples (ADR-0112 Slice 3):
    /// the L2-normalized centroid plus honest inlier/skipped counts. Pure
    /// computation — no database access.
    pub fn select_enrollment_centroid(
        &self,
        candidates: Vec<EnrollmentCandidateFfi>,
        inlier_threshold: Option<f32>,
    ) -> Result<Option<EnrollmentConsensusFfi>, CoreError> {
        let mapped: Vec<crate::diarization::EnrollmentCandidate> = candidates
            .into_iter()
            .map(|c| crate::diarization::EnrollmentCandidate {
                embedding: c.embedding,
                capture_id: c.capture_id,
            })
            .collect();
        Ok(
            crate::diarization::select_enrollment_centroid(&mapped, inlier_threshold).map(|c| {
                EnrollmentConsensusFfi {
                    centroid: c.centroid,
                    inlier_count: c.inlier_count as u32,
                    skipped_count: c.skipped_count as u32,
                }
            }),
        )
    }

    /// Matches speaker clusters to active saved voice profiles, aligns timed
    /// Whisper segments to diarization turns, stores `tape_segments`, and
    /// returns the formatted `[MM:SS] Label: text` transcript (ADR-0112 Slice 2).
    pub fn align_and_store_tape_speakers(
        &self,
        capture_id: String,
        timed_segments: Vec<TimedSegmentFfi>,
        turns: Vec<SpeakerTurnFfi>,
        clusters: Vec<ClusterEmbeddingFfi>,
    ) -> Result<String, CoreError> {
        let mapped_segments: Vec<crate::diarization::TimedTranscriptSegment> = timed_segments
            .into_iter()
            .map(|s| crate::diarization::TimedTranscriptSegment {
                start_ms: s.start_ms,
                end_ms: s.end_ms,
                text: s.text,
            })
            .collect();
        let mapped_turns: Vec<crate::diarization::SpeakerTurn> = turns
            .into_iter()
            .map(|t| crate::diarization::SpeakerTurn {
                start_ms: t.start_ms,
                end_ms: t.end_ms,
                cluster_id: t.cluster_id,
            })
            .collect();
        let mapped_clusters: Vec<crate::diarization::ClusterEmbedding> = clusters
            .into_iter()
            .map(|c| crate::diarization::ClusterEmbedding {
                cluster_id: c.cluster_id,
                embedding: c.embedding,
                speech_ms: c.speech_ms,
            })
            .collect();
        let (mapped_turns, mapped_clusters) =
            crate::diarization::consolidate_micro_clusters(&mapped_turns, &mapped_clusters);

        let mut inner = self.lock()?;
        let profiles = inner.db.list_speaker_profiles()?;
        let profile_refs: Vec<crate::diarization::SpeakerProfileRef> = profiles
            .into_iter()
            .filter_map(|p| {
                let embedding = crate::diarization::decode_embedding(&p.embedding_blob).ok()?;
                Some(crate::diarization::SpeakerProfileRef {
                    id: p.id,
                    display_name: p.display_name,
                    is_self: p.is_self,
                    embedding,
                    sample_count: p.sample_count,
                })
            })
            .collect();
        let matches = crate::diarization::match_clusters_to_profiles(
            &mapped_clusters,
            &profile_refs,
            crate::diarization::DEFAULT_VOICE_MATCH_THRESHOLD,
        );
        let attributed = crate::diarization::align_transcript_with_turns(
            &mapped_segments,
            &mapped_turns,
            &matches,
        );
        inner.db.replace_tape_segments(&capture_id, &attributed)?;
        Ok(crate::diarization::format_attributed_transcript(
            &attributed,
        ))
    }

    /// Targeted tape excerpt for one Ask question (ADR-0113): scores the
    /// stored `tape_segments` turns against the question and renders the
    /// summary plus the best matching turn windows. Honesty rule:
    /// `best_timestamp_ms`/`best_speaker` stay `None` when no turn
    /// scored — the excerpt never invents a seek anchor.
    pub fn select_tape_excerpt_for_ask(
        &self,
        capture_id: String,
        question: String,
        max_chars: u32,
    ) -> Result<TapeAskExcerptFfi, CoreError> {
        let entity = EntityId::parse(&capture_id)?;
        let inner = self.lock()?;
        let capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        let segments = inner.db.list_tape_segments(&capture_id)?;
        let excerpt = crate::tape_ask::select_tape_excerpt_for_ask(
            &question,
            &capture.summary,
            &capture.body,
            capture.transcript.as_deref(),
            &segments,
            max_chars as usize,
        );
        Ok(TapeAskExcerptFfi {
            text: excerpt.text,
            best_timestamp_ms: excerpt.best_timestamp_ms,
            best_speaker: excerpt.best_speaker,
            matched_anchors: excerpt
                .matched_anchors
                .into_iter()
                .map(|anchor| TapeAskAnchorFfi {
                    start_ms: anchor.start_ms,
                    speaker_label: anchor.speaker_label,
                })
                .collect(),
        })
    }

    /// Tape-grounded Ask prompt for one capture (ADR-0113): the full
    /// verbatim transcript when it fits `max_context_chars`, else up to 6
    /// relevant turn windows, plus the last 2 prior session turns.
    pub fn build_tape_ask_prompt(
        &self,
        capture_id: String,
        question: String,
        turns: Vec<TapeAskPriorTurnFfi>,
        max_context_chars: u32,
    ) -> Result<TapeAskPromptFfi, CoreError> {
        let entity = EntityId::parse(&capture_id)?;
        let inner = self.lock()?;
        let capture = inner
            .db
            .capture(&entity)?
            .ok_or_else(|| failure("capture not found"))?;
        let segments = inner.db.list_tape_segments(&capture_id)?;
        let mapped_turns: Vec<crate::tape_ask::TapeAskTurn> = turns
            .into_iter()
            .map(|turn| crate::tape_ask::TapeAskTurn {
                question: turn.question,
                answer: turn.answer,
            })
            .collect();
        // Date-only stamp, matching the vault Ask prompter's `(date)`
        // parenthetical.
        let date = capture
            .created_at
            .as_deref()
            .map(|stamp| stamp.chars().take(10).collect::<String>());
        let prompt = crate::tape_ask::build_tape_ask_prompt(
            &question,
            &capture.title,
            date.as_deref(),
            &capture.summary,
            &capture.body,
            capture.transcript.as_deref(),
            &segments,
            &mapped_turns,
            max_context_chars as usize,
        );
        Ok(TapeAskPromptFfi {
            system_prompt: prompt.system_prompt,
            user_prompt: prompt.user_prompt,
            included_anchors: prompt
                .included_anchors
                .into_iter()
                .map(|anchor| TapeAskAnchorFfi {
                    start_ms: anchor.start_ms,
                    speaker_label: anchor.speaker_label,
                })
                .collect(),
        })
    }
}

/// Inline `[MM:SS]` / `[H:MM:SS]` tape citations of one Ask reply
/// (ADR-0113): unique, in first-appearance order; item (`[1]`), task
/// (`[T2]`), and out-of-range (`[99:99]`) brackets never enter the list.
#[uniffi::export]
pub fn extract_cited_timestamps_ms(reply: String) -> Vec<u64> {
    crate::tape_ask::extract_cited_timestamps_ms(&reply)
}

/// Resolves the playback seek target for a marker pill tap (ADR-0111 /
/// ADR-0113): labeled bookmarks and non-diarized Tapes return `marker_ms`
/// verbatim; bare quick-taps snap to the active/just-ended/imminent turn.
#[uniffi::export]
pub fn resolve_marker_seek_ms(
    marker_ms: u64,
    has_label: bool,
    segments: Vec<TapeSegmentFfi>,
) -> u64 {
    let mapped: Vec<crate::diarization::AttributedSegment> = segments
        .into_iter()
        .map(|s| crate::diarization::AttributedSegment {
            seq: s.seq,
            start_ms: s.start_ms,
            end_ms: s.end_ms,
            cluster_id: s.cluster_id,
            speaker_profile_id: s.speaker_profile_id,
            speaker_label: s.speaker_label,
            text: s.text,
        })
        .collect();
    crate::tape_markers::resolve_marker_seek_ms(marker_ms, has_label, &mapped)
}

/// Rewrites the label of the first `[MM:SS]` / `[H:MM:SS]` marker line
/// matching `marker_ms` (ADR-0111 Invariant 1): the stamp token and all
/// other lines stay verbatim; a blank `new_label` reduces the line to
/// the bare stamp. Returns `body` unchanged when no line matches.
#[uniffi::export]
pub fn update_marker_label_in_body(body: String, marker_ms: u64, new_label: String) -> String {
    crate::tape_markers::update_marker_label_in_body(&body, marker_ms, &new_label)
}
