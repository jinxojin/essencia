//! Plain-data FFI records and their domain conversions.

use crate::domain::{
    Capture, CaptureKind, Collection, CollectionKind, SpaceEvent, SyncStamp, Task, TaskStatus,
};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};

use super::CoreError;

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
    /// Extracted links (user group).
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
    pub(crate) fn into_capture(self) -> Result<Capture, CoreError> {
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
            tape_segments: None,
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
    pub(crate) fn into_task(self) -> Result<Task, CoreError> {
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

/// Live member count for one smart collection (inspector parity,
/// ADR-0086): evaluated over the whole workspace in the core via
/// the shared smart-rule interpreter, never over a loaded page.
#[derive(Clone, Debug, uniffi::Record)]
pub struct CollectionCountFfi {
    pub collection_id: String,
    pub count: u32,
}

/// Everything the inspector sheet needs beyond the capture itself
/// (ADR-0086): tasks extracted from this capture, this capture's
/// derived smart-collection memberships, and every smart
/// collection's live member count. (Related captures were cut
/// from the mobile sheet as bloat — see ADR-0086 amendment note
/// in the ADR; the core `derive` ranker stays for desktop.)
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct InspectorContextFfi {
    pub tasks: Vec<TaskFfi>,
    pub smart_collection_ids: Vec<String>,
    pub smart_counts: Vec<CollectionCountFfi>,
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
    pub(crate) fn into_collection(self) -> Result<Collection, CoreError> {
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

/// Derived capture memberships of one smart collection over the
/// whole workspace (Library smart filtering, 2026-12-14).
#[derive(Clone, Debug, uniffi::Record)]
pub struct CollectionMembersFfi {
    pub collection_id: String,
    pub capture_ids: Vec<String>,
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
    /// Distinct media blob hashes referenced by the captures; the
    /// shell copies `blob_dir/<hash>` files under `media/` when
    /// the user includes media in the backup.
    pub media_hashes: Vec<String>,
    pub files: Vec<BackupTextFileFfi>,
    pub capture_count: u32,
    pub task_count: u32,
    pub collection_count: u32,
    pub event_count: u32,
    pub speaker_profile_count: u32,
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
    pub speaker_profiles: u32,
}

/// Size preview for a media-including backup: how many distinct
/// referenced blobs exist under the shell's blob directory, their
/// total bytes, and how many referenced blobs are missing there
/// (reported honestly in Settings instead of failing the export).
#[derive(Clone, Debug, uniffi::Record)]
pub struct BackupMediaSummaryFfi {
    pub file_count: u32,
    pub total_bytes: u64,
    pub missing_count: u32,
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
    pub(crate) fn into_space_event(self) -> Result<SpaceEvent, CoreError> {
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

/// Plain-data vault-synced sync preferences (singleton record).
#[derive(Clone, Debug, uniffi::Record)]
pub struct SyncPrefsFfi {
    /// Sync image/screenshot blobs.
    pub sync_images: bool,
    /// Sync voice-memo audio blobs.
    pub sync_audio: bool,
    /// Opt-in iroh relay for VPN / 5G sync (default false, LAN-only).
    pub allow_relay: bool,
    pub hlc: String,
    pub origin_device: String,
    pub deleted: bool,
}

impl From<&crate::domain::SyncPrefs> for SyncPrefsFfi {
    fn from(prefs: &crate::domain::SyncPrefs) -> Self {
        Self {
            sync_images: prefs.sync_images,
            sync_audio: prefs.sync_audio,
            allow_relay: prefs.allow_relay,
            hlc: prefs.stamp.hlc.encode(),
            origin_device: prefs.stamp.device.as_str().to_string(),
            deleted: prefs.stamp.deleted,
        }
    }
}

/// One remembered sync event that failed to apply and was
/// skipped (ack-past semantics): surfaced in Settings > Sync so
/// the loss is never silent. `reason` is a generic, secret-free
/// label (never payload content).
#[derive(Clone, Debug, uniffi::Record)]
pub struct SyncFailureFfi {
    pub event_id: String,
    pub reason: String,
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

/// One semantic-leg candidate of the hybrid search (ADR-0109 Phase 2):
/// a capture and its raw cosine score against the query vector (already
/// above the noise floor). Powers grounding/debug surfaces that want the
/// score next to the hit.
#[derive(Clone, Debug, uniffi::Record)]
pub struct EmbedCandidateFfi {
    pub capture_id: String,
    pub score: f32,
}

/// Ready-to-embed capture payload produced by Rust so the shell never
/// duplicates `embedding_source_text` or BLAKE3 `content_hash` (ADR-0109).
#[derive(Clone, Debug, uniffi::Record)]
pub struct EmbedInputFfi {
    pub capture_id: String,
    pub content_hash: String,
    pub text: String,
}

/// Embedding-index freshness for one model (ADR-0109 Phase 2), for the
/// Settings > Local Models progress UI. `indexed_count` counts captures
/// whose stored vector is fresh for `model_id`; `total_active_count`
/// counts the active, non-blank captures that are worth embedding.
#[derive(Clone, Debug, uniffi::Record)]
pub struct EmbeddingStatsFfi {
    pub indexed_count: i64,
    pub total_active_count: i64,
}

/// Active local voice profile metadata crossing the UniFFI boundary (ADR-0112).
/// Raw voiceprint embeddings stay inside SQLite and never cross to UI lists.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SpeakerProfileFfi {
    pub id: String,
    pub display_name: String,
    pub is_self: bool,
    pub sample_count: u32,
    pub updated_at: String,
}

/// One speaker-attributed transcript segment crossing the UniFFI boundary.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TapeSegmentFfi {
    pub seq: u32,
    pub start_ms: u64,
    pub end_ms: u64,
    pub cluster_id: u32,
    pub speaker_profile_id: Option<String>,
    pub speaker_label: String,
    pub text: String,
}

/// One timestamped Whisper segment crossing the UniFFI boundary (ADR-0112 Slice 2).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TimedSegmentFfi {
    pub start_ms: u64,
    pub end_ms: u64,
    pub text: String,
}

/// One diarized speaker turn produced by `sherpa-onnx` on Android.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SpeakerTurnFfi {
    pub start_ms: u64,
    pub end_ms: u64,
    pub cluster_id: u32,
}

/// One L2-normalized speaker cluster centroid extracted on Android.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ClusterEmbeddingFfi {
    pub cluster_id: u32,
    pub embedding: Vec<f32>,
    pub speech_ms: u64,
}

/// One enrollment voice sample crossing the UniFFI boundary (ADR-0112 Slice
/// 3): a 256-dim voiceprint plus the voice capture it came from.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct EnrollmentCandidateFfi {
    pub embedding: Vec<f32>,
    pub capture_id: String,
}

/// Enrollment consensus outcome crossing the UniFFI boundary: the
/// L2-normalized centroid plus honest inlier/skipped counts for the UI.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct EnrollmentConsensusFfi {
    pub centroid: Vec<f32>,
    pub inlier_count: u32,
    pub skipped_count: u32,
}

/// One matched tape turn anchor crossing the UniFFI boundary (ADR-0113):
/// a real `tape_segments` turn start plus its speaker label — never an
/// invented seek offset.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TapeAskAnchorFfi {
    pub start_ms: u64,
    pub speaker_label: String,
}

/// One targeted tape excerpt for the Ask Vault (ADR-0113): rendered
/// summary + relevant turn lines, the best real anchor when any turn
/// matched, and the top matched anchors for the seek pills.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TapeAskExcerptFfi {
    pub text: String,
    pub best_timestamp_ms: Option<u64>,
    pub best_speaker: Option<String>,
    pub matched_anchors: Vec<TapeAskAnchorFfi>,
}

/// One prior question/answer pair of the Ask Vault session crossing the
/// boundary for the tape prompt builder (ADR-0113).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TapeAskPriorTurnFfi {
    pub question: String,
    pub answer: String,
}

/// The rendered tape-grounded Ask prompt (ADR-0113): system grounding
/// rules with inline `[MM:SS]` citations plus the budgeted user turn and
/// its anchors.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TapeAskPromptFfi {
    pub system_prompt: String,
    pub user_prompt: String,
    pub included_anchors: Vec<TapeAskAnchorFfi>,
}

pub(crate) fn failure(message: &str) -> CoreError {
    CoreError::Failure {
        text: message.to_string(),
    }
}

pub(crate) fn stamp_from(hlc: String, origin_device: String, deleted: bool) -> SyncStamp {
    SyncStamp {
        hlc: Hlc::decode(&hlc).unwrap_or(Hlc::ZERO),
        device: DeviceId::parse(&origin_device).unwrap_or_else(|_| DeviceId::legacy()),
        deleted,
    }
}

/// Desktop `format_duration_ms` parity (app/mod.rs): "MM:SS", or
/// "H:MM:SS" past an hour.
pub(crate) fn format_duration_mm_ss(duration_ms: u64) -> String {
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

pub(crate) fn clamp_limit(limit: u32) -> usize {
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
