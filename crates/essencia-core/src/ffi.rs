//! The UniFFI boundary consumed by Kotlin (`essencia-core` → Compose shell).
//!
//! Rules for this module:
//!
//! * Only plain data crosses the boundary — no rusqlite, no generic types, no
//!   `Result<T, rusqlite::Error>`; every failure becomes [`CoreError`].
//! * Key material is returned to the caller exactly once (to be stored in
//!   Android Keystore-wrapped storage) and is never persisted by the core.
//! * [`CoreHandle`] owns the `Database` + `SyncEngine`; its calls are
//!   blocking SQLite work, so Kotlin must invoke them off the main thread.

use std::sync::{Arc, MutexGuard};

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::crypto::{DeviceIdentity, VaultKey};
use crate::domain::{
    Capture, CaptureKind, Collection, CollectionKind, SpaceEvent, SyncStamp, Task, TaskStatus,
};
use crate::engine::EngineError;
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};
use crate::pairing::PairingPayload;
use crate::store::{Database, StoreError};
use crate::sync::EventBatch;
use crate::workspace::{CoreInner, Workspace};

/// FFI-visible error. One variant keeps Kotlin's generated exception simple.
/// The field is `text`, not `message`: UniFFI-generated Kotlin would emit a
/// `val message` hiding `Throwable.message`, which Kotlin 2.2 rejects.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    /// Any core failure, with a human-readable, secret-free message.
    #[error("{text}")]
    Failure {
        /// What went wrong.
        text: String,
    },
}

impl From<crate::pairing::PairingError> for CoreError {
    fn from(error: crate::pairing::PairingError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<crate::crypto::CryptoError> for CoreError {
    fn from(error: crate::crypto::CryptoError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<StoreError> for CoreError {
    fn from(error: StoreError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<EngineError> for CoreError {
    fn from(error: EngineError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<crate::ids::IdError> for CoreError {
    fn from(error: crate::ids::IdError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

/// A freshly generated device identity.
#[derive(Clone, Debug, uniffi::Record)]
pub struct DeviceIdentityFfi {
    /// 16-hex-char device id.
    pub device_id: String,
    /// X25519 public key, URL-safe base64 (safe to show/share in a QR code).
    pub public_key_base64: String,
    /// X25519 secret key, URL-safe base64. Store in platform secure storage.
    pub secret_key_base64: String,
}

/// A decoded pairing payload plus its comparison fingerprint.
#[derive(Clone, Debug, uniffi::Record)]
pub struct PairingPayloadFfi {
    /// Emitting device label.
    pub label: String,
    /// Emitting device id.
    pub device_id: String,
    /// Emitting device's X25519 public key.
    pub public_key_base64: String,
    /// Vault key, URL-safe base64 (persist in secure storage).
    pub vault_key_base64: String,
    /// `iroh` node id when present.
    pub node_id: Option<String>,
    /// Self-hosted node base URL when present.
    pub server_url: Option<String>,
    /// Human-comparable fingerprint, `abcd-ef01`.
    pub fingerprint: String,
}

/// Returns the shared-core semver (shown in About).
#[uniffi::export]
pub fn core_version() -> String {
    crate::CORE_VERSION.to_string()
}

/// Generates a new device identity (first launch, before pairing).
#[uniffi::export]
pub fn generate_device_identity() -> DeviceIdentityFfi {
    let device_id = DeviceId::generate();
    let identity = DeviceIdentity::generate();
    DeviceIdentityFfi {
        device_id: device_id.to_string(),
        public_key_base64: identity.public_base64(),
        secret_key_base64: URL_SAFE_NO_PAD.encode(identity.secret_bytes()),
    }
}

/// Generates a new vault key (the device that creates the vault).
#[uniffi::export]
pub fn generate_vault_key() -> String {
    VaultKey::generate().to_base64()
}

/// Encodes the QR payload a second device scans.
#[uniffi::export]
pub fn encode_pairing_payload(
    label: String,
    device_id: String,
    secret_key_base64: String,
    vault_key_base64: String,
    node_id: Option<String>,
    server_url: Option<String>,
) -> Result<String, CoreError> {
    let secret = URL_SAFE_NO_PAD
        .decode(secret_key_base64)
        .map_err(|_| CoreError::Failure {
            text: "device secret is not valid base64".to_string(),
        })?;
    let secret: [u8; 32] = secret.try_into().map_err(|_| CoreError::Failure {
        text: "device secret must be 32 bytes".to_string(),
    })?;
    let identity = DeviceIdentity::from_secret(secret);
    let vault = VaultKey::from_base64(&vault_key_base64)?;
    let device_id = DeviceId::parse(device_id)?;
    let payload = PairingPayload::new(label, device_id, &identity, &vault, node_id, server_url);
    Ok(payload.encode()?)
}

/// Decodes a scanned QR payload, validating keys and version.
#[uniffi::export]
pub fn decode_pairing_payload(code: String) -> Result<PairingPayloadFfi, CoreError> {
    let payload = PairingPayload::decode(&code)?;
    let fingerprint = payload.fingerprint();
    Ok(PairingPayloadFfi {
        label: payload.label,
        device_id: payload.device_id.to_string(),
        public_key_base64: payload.x25519_public,
        vault_key_base64: payload.vault_key,
        node_id: payload.node_id,
        server_url: payload.server_url,
        fingerprint,
    })
}

/// BLAKE3 hex digest, used to address media blobs before upload.
#[uniffi::export]
pub fn blob_hash(bytes: Vec<u8>) -> String {
    crate::crypto::content_hash(&bytes)
}

/// Plain-data capture record crossing the UniFFI boundary.
/// `kind` is the wire value (`note`/`voice`/`screenshot`/`web`); an empty
/// `id` on save means "mint a new UUIDv7". Stamp fields are informational
/// on the way in (the engine restamps every save) and authoritative on
/// the way out.
#[derive(Clone, Debug, uniffi::Record)]
pub struct CaptureFfi {
    pub id: String,
    pub source_id: String,
    pub kind: String,
    pub title: String,
    pub summary: String,
    pub body: String,
    pub created_at: Option<String>,
    pub audio_path: Option<String>,
    /// BLAKE3 hex of the audio blob (synced); `audio_path` stays local.
    pub audio_asset: Option<String>,
    pub audio_duration: Option<String>,
    pub transcript: Option<String>,
    pub image_caption: Option<String>,
    pub image_asset: Option<String>,
    pub ai_status: String,
    pub ai_discarded_image: bool,
    pub tags: Vec<String>,
    /// AI-group stamp HLC (empty/zero = never enriched).
    pub ai_hlc: String,
    /// AI-group stamp device id.
    pub ai_origin_device: String,
    /// Extracted links (AI group).
    pub links: Vec<CaptureLinkFfi>,
    /// Manual collection memberships (user group).
    pub collection_ids: Vec<String>,
    /// Trash stamp; `None` = active. Distinct from `deleted` (tombstone).
    pub trashed_at: Option<String>,
    pub hlc: String,
    pub origin_device: String,
    pub deleted: bool,
}

/// One extracted link as plain data.
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct CaptureLinkFfi {
    pub url: String,
    pub title: String,
    pub domain: String,
}

impl From<&Capture> for CaptureFfi {
    fn from(capture: &Capture) -> Self {
        Self {
            id: capture.id.to_string(),
            source_id: capture.source_id.clone(),
            kind: capture.kind.as_str().to_string(),
            title: capture.title.clone(),
            summary: capture.summary.clone(),
            body: capture.body.clone(),
            created_at: capture.created_at.clone(),
            audio_path: capture.audio_path.clone(),
            audio_asset: capture.audio_asset.clone(),
            audio_duration: capture.audio_duration.clone(),
            transcript: capture.transcript.clone(),
            image_caption: capture.image_caption.clone(),
            image_asset: capture.image_asset.clone(),
            ai_status: capture.ai_status.clone(),
            ai_discarded_image: capture.ai_discarded_image,
            tags: capture.tags.clone(),
            ai_hlc: capture.ai_stamp.hlc.encode(),
            ai_origin_device: capture.ai_stamp.device.as_str().to_string(),
            links: capture
                .links
                .iter()
                .map(|link| CaptureLinkFfi {
                    url: link.url.clone(),
                    title: link.title.clone(),
                    domain: link.domain.clone(),
                })
                .collect(),
            collection_ids: capture
                .collection_ids
                .iter()
                .map(|id| id.to_string())
                .collect(),
            trashed_at: capture.trashed_at.clone(),
            hlc: capture.stamp.hlc.encode(),
            origin_device: capture.stamp.device.as_str().to_string(),
            deleted: capture.stamp.deleted,
        }
    }
}

impl CaptureFfi {
    fn into_capture(self) -> Result<Capture, CoreError> {
        let id = if self.id.is_empty() {
            EntityId::new()
        } else {
            EntityId::parse(self.id)?
        };
        let kind = CaptureKind::parse(&self.kind).ok_or_else(|| failure("invalid capture kind"))?;
        Ok(Capture {
            id,
            source_id: if self.source_id.is_empty() {
                "local".to_string()
            } else {
                self.source_id
            },
            kind,
            title: self.title,
            summary: self.summary,
            body: self.body,
            created_at: self.created_at,
            audio_path: self.audio_path,
            audio_asset: self.audio_asset,
            audio_duration: self.audio_duration,
            transcript: self.transcript,
            image_caption: self.image_caption,
            image_asset: self.image_asset,
            ai_status: if self.ai_status.is_empty() {
                "idle".to_string()
            } else {
                self.ai_status
            },
            ai_discarded_image: self.ai_discarded_image,
            tags: self.tags,
            ai_stamp: crate::domain::AiStamp {
                hlc: Hlc::decode(&self.ai_hlc).unwrap_or(Hlc::ZERO),
                device: DeviceId::parse(&self.ai_origin_device)
                    .unwrap_or_else(|_| DeviceId::legacy()),
            },
            links: self
                .links
                .into_iter()
                .map(|link| crate::domain::CaptureLink {
                    url: link.url,
                    title: link.title,
                    domain: link.domain,
                })
                .collect(),
            collection_ids: self
                .collection_ids
                .into_iter()
                .map(EntityId::parse)
                .collect::<Result<Vec<_>, _>>()?,
            trashed_at: self.trashed_at,
            stamp: stamp_from(self.hlc, self.origin_device, self.deleted),
        })
    }
}

/// Plain-data task record. `status` is `upcoming`/`overdue`/`completed`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct TaskFfi {
    pub id: String,
    pub source_id: String,
    pub title: String,
    pub due_at: Option<String>,
    pub due_label: String,
    pub status: String,
    pub capture_id: Option<String>,
    pub hlc: String,
    pub origin_device: String,
    pub deleted: bool,
}

impl From<&Task> for TaskFfi {
    fn from(task: &Task) -> Self {
        Self {
            id: task.id.to_string(),
            source_id: task.source_id.clone(),
            title: task.title.clone(),
            due_at: task.due_at.clone(),
            due_label: task.due_label.clone(),
            status: task.status.as_str().to_string(),
            capture_id: task.capture_id.as_ref().map(|id| id.to_string()),
            hlc: task.stamp.hlc.encode(),
            origin_device: task.stamp.device.as_str().to_string(),
            deleted: task.stamp.deleted,
        }
    }
}

impl TaskFfi {
    fn into_task(self) -> Result<Task, CoreError> {
        let id = if self.id.is_empty() {
            EntityId::new()
        } else {
            EntityId::parse(self.id)?
        };
        let status =
            TaskStatus::parse(&self.status).ok_or_else(|| failure("invalid task status"))?;
        let capture_id = match &self.capture_id {
            Some(raw) if !raw.is_empty() => Some(EntityId::parse(raw.clone())?),
            _ => None,
        };
        Ok(Task {
            id,
            source_id: if self.source_id.is_empty() {
                "local".to_string()
            } else {
                self.source_id
            },
            title: self.title,
            due_at: self.due_at,
            due_label: self.due_label,
            status,
            capture_id,
            stamp: stamp_from(self.hlc, self.origin_device, self.deleted),
        })
    }
}

/// Plain-data collection record. `kind` is `manual`/`smart`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct CollectionFfi {
    pub id: String,
    pub source_id: String,
    pub name: String,
    pub kind: String,
    pub rule: Option<String>,
    pub hlc: String,
    pub origin_device: String,
    pub deleted: bool,
}

impl From<&Collection> for CollectionFfi {
    fn from(collection: &Collection) -> Self {
        Self {
            id: collection.id.to_string(),
            source_id: collection.source_id.clone(),
            name: collection.name.clone(),
            kind: collection.kind.as_str().to_string(),
            rule: collection.rule.clone(),
            hlc: collection.stamp.hlc.encode(),
            origin_device: collection.stamp.device.as_str().to_string(),
            deleted: collection.stamp.deleted,
        }
    }
}

/// Active-capture count for one kind (Library filter pills,
/// ADR-0076). Totals come from the store, never from a loaded page.
#[derive(Clone, Debug, uniffi::Record)]
pub struct KindCountFfi {
    pub kind: String,
    pub count: u32,
}

impl CollectionFfi {
    fn into_collection(self) -> Result<Collection, CoreError> {
        let id = if self.id.is_empty() {
            EntityId::new()
        } else {
            EntityId::parse(self.id)?
        };
        let kind =
            CollectionKind::parse(&self.kind).ok_or_else(|| failure("invalid collection kind"))?;
        Ok(Collection {
            id,
            source_id: if self.source_id.is_empty() {
                "local".to_string()
            } else {
                self.source_id
            },
            name: self.name,
            kind,
            rule: self.rule,
            stamp: stamp_from(self.hlc, self.origin_device, self.deleted),
        })
    }
}

/// One rendered backup file: path relative to the backup folder
/// plus its full text contents (ADR-0036).
#[derive(Clone, Debug, uniffi::Record)]
pub struct BackupTextFileFfi {
    pub relative_path: String,
    pub contents: String,
}

/// Rendered workspace backup (ADR-0036): the file tree the shell
/// writes into a timestamped folder, plus the summary counts.
#[derive(Clone, Debug, uniffi::Record)]
pub struct BackupFilesFfi {
    pub files: Vec<BackupTextFileFfi>,
    pub capture_count: u32,
    pub task_count: u32,
    pub collection_count: u32,
    pub event_count: u32,
}

/// Applied-record counts from a backup import (ADR-0075): records
/// the merge rules skipped as stale/duplicates are not counted.
#[derive(Clone, Debug, uniffi::Record)]
pub struct BackupImportFfi {
    pub captures: u32,
    pub trashed_captures: u32,
    pub tasks: u32,
    pub collections: u32,
    pub events: u32,
}

/// Plain-data calendar-event record.
#[derive(Clone, Debug, uniffi::Record)]
pub struct SpaceEventFfi {
    pub id: String,
    pub source_id: String,
    pub title: String,
    pub time_label: String,
    pub location: String,
    pub hlc: String,
    pub origin_device: String,
    pub deleted: bool,
}

impl From<&SpaceEvent> for SpaceEventFfi {
    fn from(event: &SpaceEvent) -> Self {
        Self {
            id: event.id.to_string(),
            source_id: event.source_id.clone(),
            title: event.title.clone(),
            time_label: event.time_label.clone(),
            location: event.location.clone(),
            hlc: event.stamp.hlc.encode(),
            origin_device: event.stamp.device.as_str().to_string(),
            deleted: event.stamp.deleted,
        }
    }
}

impl SpaceEventFfi {
    fn into_space_event(self) -> Result<SpaceEvent, CoreError> {
        let id = if self.id.is_empty() {
            EntityId::new()
        } else {
            EntityId::parse(self.id)?
        };
        Ok(SpaceEvent {
            id,
            source_id: if self.source_id.is_empty() {
                "local".to_string()
            } else {
                self.source_id
            },
            title: self.title,
            time_label: self.time_label,
            location: self.location,
            stamp: stamp_from(self.hlc, self.origin_device, self.deleted),
        })
    }
}

/// A paired peer as shown in Settings (public addressing only).
#[derive(Clone, Debug, uniffi::Record)]
pub struct PairedDeviceFfi {
    pub device_id: String,
    pub label: String,
    pub node_id: Option<String>,
    pub server_url: Option<String>,
}

/// Aggregate outcome of applying one inbound batch.
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct BatchOutcomeFfi {
    pub applied: i64,
    pub duplicate: i64,
    pub stale: i64,
    /// Secret-free `"event_id: reason"` entries for events that failed.
    pub failed: Vec<String>,
}

fn failure(message: &str) -> CoreError {
    CoreError::Failure {
        text: message.to_string(),
    }
}

fn stamp_from(hlc: String, origin_device: String, deleted: bool) -> SyncStamp {
    SyncStamp {
        hlc: Hlc::decode(&hlc).unwrap_or(Hlc::ZERO),
        device: DeviceId::parse(&origin_device).unwrap_or_else(|_| DeviceId::legacy()),
        deleted,
    }
}

/// Desktop `format_duration_ms` parity (app/mod.rs): "MM:SS", or
/// "H:MM:SS" past an hour.
fn format_duration_mm_ss(duration_ms: u64) -> String {
    let total_seconds = duration_ms / 1000;
    let hours = total_seconds / 3600;
    let minutes = (total_seconds / 60) % 60;
    let seconds = total_seconds % 60;
    if hours > 0 {
        format!("{hours}:{minutes:02}:{seconds:02}")
    } else {
        format!("{minutes:02}:{seconds:02}")
    }
}

fn clamp_limit(limit: u32) -> usize {
    if limit == 0 {
        50
    } else {
        (limit as usize).min(500)
    }
}

impl From<crate::workspace::WorkspaceError> for CoreError {
    fn from(error: crate::workspace::WorkspaceError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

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
    ) -> Result<CaptureFfi, CoreError> {
        if audio_path.trim().is_empty() {
            return Err(failure("audio path required for a voice note"));
        }
        let mut capture = Capture::voice(title, audio_path, SyncStamp::legacy());
        capture.audio_duration = Some(format_duration_mm_ss(duration_ms));
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
        Ok(CaptureFfi::from(&capture))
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
        capture.audio_path = Some(audio_path);
        capture.audio_duration = Some(format_duration_mm_ss(duration_ms));
        let CoreInner { db, engine } = &mut *inner;
        engine.save_capture(db, &mut capture)?;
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
        if let Some(old_hash) = stale_blob {
            // Best effort: an orphaned blob is harmless storage
            // waste; a failed delete must not fail the crop.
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

    /// Renders the full workspace backup (ADR-0036): `backup.json`,
    /// `TASKS.md`, `COLLECTIONS.md`, and one Markdown file per active
    /// capture, mirroring the desktop exporter's file tree. Pure
    /// rendering over the store snapshot — the shell owns writing.
    pub fn render_workspace_backup(&self) -> Result<BackupFilesFfi, CoreError> {
        const BACKUP_LIMIT: usize = 100_000;
        let inner = self.lock()?;
        let backup = crate::backup::WorkspaceBackup {
            captures: inner.db.list_captures(BACKUP_LIMIT)?,
            events: inner.db.list_space_events(BACKUP_LIMIT)?,
            tasks: inner.db.list_tasks(BACKUP_LIMIT)?,
            collections: inner.db.list_collections(BACKUP_LIMIT)?,
            trashed_captures: inner.db.list_trashed_captures(BACKUP_LIMIT)?,
        };
        let rendered = backup.files().map_err(|e| failure(&e))?;
        Ok(BackupFilesFfi {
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
        })
    }

    /// Merges a `backup.json` snapshot into the workspace (ADR-0075):
    /// records apply through the peer-apply path under their own
    /// stamps, so newer local rows win and nothing local-only is
    /// deleted. Unsupported snapshot versions are rejected.
    pub fn import_workspace_backup(&self, json: String) -> Result<BackupImportFfi, CoreError> {
        let snapshot = crate::backup::BackupSnapshot::from_json(&json)
            .map_err(|_| failure("not a valid backup.json"))?;
        if snapshot.version != crate::backup::BACKUP_SNAPSHOT_VERSION {
            return Err(failure("unsupported backup version"));
        }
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
}

#[cfg(test)]
mod tests {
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
            .attach_audio_to_capture(saved.id.clone(), "/tmp/voice-1.wav".to_string(), 90_000)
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
                .attach_audio_to_capture(missing, "/tmp/v.wav".to_string(), 1)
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

    fn handle() -> (Arc<CoreHandle>, String, String) {
        let device = generate_device_identity();
        let vault = generate_vault_key();
        let handle = CoreHandle::open_in_memory(device.device_id.clone(), vault.clone()).unwrap();
        (handle, device.device_id, vault)
    }

    #[test]
    fn handle_saves_voice_note_with_desktop_duration_format() {
        let (handle, _device_id, _) = handle();
        let saved = handle
            .save_voice_note(
                "Voice note".into(),
                "/data/audio/voice-1.wav".into(),
                65_000,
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
            .save_voice_note("Long".into(), "/data/audio/long.wav".into(), 3_909_000)
            .unwrap();
        assert_eq!(long.audio_duration.as_deref(), Some("1:05:09"));
        assert!(
            handle
                .save_voice_note("Bad".into(), String::new(), 1000)
                .is_err()
        );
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
    fn handle_rejects_bad_inputs_without_panicking() {
        assert!(CoreHandle::open_in_memory("nope".into(), generate_vault_key()).is_err());
        let (handle, _, _) = handle();
        assert!(handle.apply_batch_json("not json".into()).is_err());
        assert!(handle.get_capture("not-a-uuid".into()).is_err());
        assert!(handle.outbound_batch_json("short".into(), 0, 10).is_err());
    }
}
