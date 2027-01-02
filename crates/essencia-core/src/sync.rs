//! The append-only sync log.
//!
//! Every local mutation produces exactly one [`SyncEvent`]. Events are the only
//! thing that travels between devices: a transport ships opaque sealed bytes,
//! so neither a LAN peer, an `iroh` relay, nor a self-hosted node ever sees
//! plaintext entity data or needs to understand the domain model.
//!
//! Ordering and conflict resolution are entirely HLC-based (last-writer-wins on
//! the whole record, with the device id as a deterministic tiebreak). Deletes
//! are tombstones so a delete can never be resurrected by a stale peer.

use serde::{Deserialize, Serialize};

use crate::crypto::{CryptoError, SealedEnvelope, VaultKey, event_aad};
use crate::domain::{Capture, Collection, SpaceEvent, SyncPrefs, SyncedSpeakerProfile, Task};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};

/// Which entity table an event targets.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EntityKind {
    /// `captures` row.
    Capture,
    /// `tasks` row.
    Task,
    /// `events` row.
    SpaceEvent,
    /// `collections` row.
    Collection,
    /// Vault-synced sync preferences singleton (`vault_meta` row).
    SyncPrefs,
    /// `speaker_profiles` row (Voice ID voiceprint + display metadata).
    SpeakerProfile,
}

/// Prefix used when storing `EntityKind::SpeakerProfile` rows inside the
/// immutable `0008` `sync_events` table under `entity_kind = 'collection'`.
pub const SPEAKER_PROFILE_LOG_PREFIX: &str = "speaker_profile:";

impl EntityKind {
    /// Wire/SQL value.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Capture => "capture",
            Self::Task => "task",
            Self::SpaceEvent => "event",
            Self::Collection => "collection",
            Self::SyncPrefs => "sync_prefs",
            Self::SpeakerProfile => "speaker_profile",
        }
    }

    /// Parses the wire/SQL value.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "capture" => Some(Self::Capture),
            "task" => Some(Self::Task),
            "event" => Some(Self::SpaceEvent),
            "collection" => Some(Self::Collection),
            "sync_prefs" => Some(Self::SyncPrefs),
            "speaker_profile" => Some(Self::SpeakerProfile),
            _ => None,
        }
    }
}

/// Encodes `(kind, entity_id)` for storage in migration `0008`'s `sync_events`
/// table, whose `CHECK` constraint only allows `capture`, `task`, `event`, and
/// `collection`.
pub fn encode_log_kind_and_id(kind: EntityKind, entity_id: &str) -> (&'static str, String) {
    match kind {
        EntityKind::SyncPrefs => ("collection", crate::domain::SYNC_PREFS_ENTITY_ID.to_owned()),
        EntityKind::SpeakerProfile => (
            "collection",
            format!("{SPEAKER_PROFILE_LOG_PREFIX}{entity_id}"),
        ),
        other => (other.as_str(), entity_id.to_owned()),
    }
}

/// Inverse of [`encode_log_kind_and_id`] when reading rows back from
/// `sync_events`.
pub fn decode_log_kind_and_id(
    stored_kind: &str,
    stored_entity_id: &str,
) -> Option<(EntityKind, String)> {
    match (stored_kind, stored_entity_id) {
        ("collection", crate::domain::SYNC_PREFS_ENTITY_ID) => Some((
            EntityKind::SyncPrefs,
            crate::domain::SYNC_PREFS_ENTITY_ID.to_owned(),
        )),
        ("collection", id) => match id.strip_prefix(SPEAKER_PROFILE_LOG_PREFIX) {
            Some(bare) => Some((EntityKind::SpeakerProfile, bare.to_owned())),
            None => Some((EntityKind::Collection, id.to_owned())),
        },
        (k, id) => Some((EntityKind::parse(k)?, id.to_owned())),
    }
}

/// What happened to the entity.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Op {
    /// Create or update.
    Upsert,
    /// Tombstone; the peer deletes its local row.
    Delete,
}

impl Op {
    /// Wire/SQL value.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Upsert => "upsert",
            Self::Delete => "delete",
        }
    }

    /// Parses the wire/SQL value.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "upsert" => Some(Self::Upsert),
            "delete" => Some(Self::Delete),
            _ => None,
        }
    }
}

/// One immutable log entry.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncEvent {
    /// Unique event id (UUIDv7), also the idempotency key on peers.
    pub event_id: EntityId,
    /// Target table.
    pub entity_kind: EntityKind,
    /// Target row id (UUID text).
    pub entity_id: String,
    /// Upsert or tombstone.
    pub op: Op,
    /// HLC of the write (user-group stamp for captures).
    pub hlc: Hlc,
    /// AI-group HLC for capture events (ADR-0005 dual-stamp header);
    /// `None` for non-capture kinds and legacy events. The applying
    /// engine trusts this over any AI stamp claimed in the payload,
    /// exactly like `hlc` for the user stamp.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ai_hlc: Option<Hlc>,
    /// Device that produced the AI enrichment (may differ from
    /// `device_id`, the user-stamp author, e.g. desktop-enriched
    /// captures edited on the phone). Paired with `ai_hlc` as the
    /// authoritative AI stamp; `None` on legacy/non-capture events.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ai_device: Option<DeviceId>,
    /// Device that produced the write.
    pub device_id: DeviceId,
    /// Sealed entity payload (JSON plaintext inside).
    pub payload: SealedEnvelope,
    /// Optional ISO timestamp for display/debugging; not used for ordering.
    pub created_at: Option<String>,
}

impl SyncEvent {
    /// Seals a serializable entity into an event.
    pub fn seal<T: Serialize>(
        vault: &VaultKey,
        device: DeviceId,
        hlc: Hlc,
        entity_kind: EntityKind,
        entity_id: impl Into<String>,
        op: Op,
        entity: &T,
    ) -> Result<Self, SyncError> {
        let event_id = EntityId::new();
        let plaintext = serde_json::to_vec(entity).map_err(|_| SyncError::Encode)?;
        let payload = SealedEnvelope::seal(vault, &event_aad(&device, &event_id), &plaintext)?;
        Ok(Self {
            event_id,
            entity_kind,
            entity_id: entity_id.into(),
            op,
            hlc,
            ai_hlc: None,
            ai_device: None,
            device_id: device,
            payload,
            created_at: None,
        })
    }

    /// Opens the sealed payload back into an entity.
    pub fn open<T: for<'de> Deserialize<'de>>(&self, vault: &VaultKey) -> Result<T, SyncError> {
        let plaintext = self
            .payload
            .open(vault, &event_aad(&self.device_id, &self.event_id))?;
        serde_json::from_slice(&plaintext).map_err(|_| SyncError::Decode)
    }

    /// Re-seals this event's payload from `old` vault to `new`
    /// vault (vault merge, ADR-0090): the event id, header stamps,
    /// and plaintext payload are unchanged — only the envelope
    /// (fresh nonce + ciphertext) differs, so peer cursors against
    /// log positions stay valid. Fails without side effects when
    /// the payload does not open under `old`.
    pub fn reseal(&self, old: &VaultKey, new: &VaultKey) -> Result<Self, SyncError> {
        let aad = event_aad(&self.device_id, &self.event_id);
        let plaintext = self.payload.open(old, &aad)?;
        let mut out = self.clone();
        out.payload = SealedEnvelope::seal(new, &aad, &plaintext)?;
        Ok(out)
    }

    /// Convenience: build a capture upsert event. The header carries
    /// both stamps (user `hlc` + `ai_hlc`) so receivers merge per group.
    /// `audio_path` is stripped from the sealed payload (D9): it is a
    /// device-local locator; peers fetch the blob by `audio_asset`.
    pub fn capture_upsert(vault: &VaultKey, capture: &Capture) -> Result<Self, SyncError> {
        let mut wire = capture.clone();
        wire.audio_path = None;
        let capture = &wire;
        let mut event = Self::seal(
            vault,
            capture.stamp.device.clone(),
            capture.stamp.hlc,
            EntityKind::Capture,
            capture.id.to_string(),
            if capture.stamp.deleted {
                Op::Delete
            } else {
                Op::Upsert
            },
            capture,
        )?;
        event.ai_hlc = Some(capture.ai_stamp.hlc);
        event.ai_device = Some(capture.ai_stamp.device.clone());
        Ok(event)
    }

    /// Builds an AI-enrichment-only capture event (ADR-0005): the header
    /// `hlc` is the capture's existing user stamp (so receivers keep
    /// their user fields), and `ai_hlc` is the enrichment stamp ticked
    /// by the enriching device (`capture.ai_stamp.hlc` must equal it).
    pub fn capture_ai_upsert(vault: &VaultKey, capture: &Capture) -> Result<Self, SyncError> {
        let mut event = Self::capture_upsert(vault, capture)?;
        event.ai_hlc = Some(capture.ai_stamp.hlc);
        Ok(event)
    }

    /// Convenience: build a task upsert event.
    pub fn task_upsert(vault: &VaultKey, task: &Task) -> Result<Self, SyncError> {
        Self::seal(
            vault,
            task.stamp.device.clone(),
            task.stamp.hlc,
            EntityKind::Task,
            task.id.to_string(),
            if task.stamp.deleted {
                Op::Delete
            } else {
                Op::Upsert
            },
            task,
        )
    }

    /// Convenience: build an event upsert.
    pub fn space_event_upsert(vault: &VaultKey, event: &SpaceEvent) -> Result<Self, SyncError> {
        Self::seal(
            vault,
            event.stamp.device.clone(),
            event.stamp.hlc,
            EntityKind::SpaceEvent,
            event.id.to_string(),
            if event.stamp.deleted {
                Op::Delete
            } else {
                Op::Upsert
            },
            event,
        )
    }

    /// Convenience: build a collection upsert.
    pub fn collection_upsert(vault: &VaultKey, collection: &Collection) -> Result<Self, SyncError> {
        Self::seal(
            vault,
            collection.stamp.device.clone(),
            collection.stamp.hlc,
            EntityKind::Collection,
            collection.id.to_string(),
            if collection.stamp.deleted {
                Op::Delete
            } else {
                Op::Upsert
            },
            collection,
        )
    }

    /// Convenience: build a sync-prefs singleton upsert event.
    pub fn sync_prefs_upsert(vault: &VaultKey, prefs: &SyncPrefs) -> Result<Self, SyncError> {
        Self::seal(
            vault,
            prefs.stamp.device.clone(),
            prefs.stamp.hlc,
            EntityKind::SyncPrefs,
            crate::domain::SYNC_PREFS_ENTITY_ID,
            if prefs.stamp.deleted {
                Op::Delete
            } else {
                Op::Upsert
            },
            prefs,
        )
    }

    /// Convenience: build a speaker-profile upsert or tombstone event.
    /// Tombstones clear `embedding_b64` and `is_self` BEFORE sealing so no
    /// voiceprint bytes ever leave the device on delete.
    pub fn speaker_profile_upsert(
        vault: &VaultKey,
        profile: &SyncedSpeakerProfile,
    ) -> Result<Self, SyncError> {
        let mut clean = profile.clone();
        if clean.stamp.deleted {
            clean.embedding_b64.clear();
            clean.is_self = false;
        }
        let op = if clean.stamp.deleted {
            Op::Delete
        } else {
            Op::Upsert
        };
        Self::seal(
            vault,
            clean.stamp.device.clone(),
            clean.stamp.hlc,
            EntityKind::SpeakerProfile,
            clean.id.as_str(),
            op,
            &clean,
        )
    }
}

/// A transport-level batch (the unit a peer acknowledges).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct EventBatch {
    /// Sender device.
    pub from: DeviceId,
    /// Events in ascending HLC order.
    pub events: Vec<SyncEvent>,
}

impl EventBatch {
    /// Wraps events for transmission.
    pub fn new(from: DeviceId, events: Vec<SyncEvent>) -> Self {
        Self { from, events }
    }

    /// Number of events in the batch.
    pub fn len(&self) -> usize {
        self.events.len()
    }

    /// Whether the batch is empty.
    pub fn is_empty(&self) -> bool {
        self.events.is_empty()
    }
}

/// Decides whether an incoming write should overwrite the local one.
///
/// Last writer wins on HLC; ties break on device id so both peers reach the
/// same verdict without another round trip. Tombstones are ordinary records
/// here — a newer edit after a delete resurrects the row by design.
pub fn should_apply(
    local: Option<&crate::domain::SyncStamp>,
    incoming: &crate::domain::SyncStamp,
) -> bool {
    match local {
        None => true,
        Some(local) => (incoming.hlc, &incoming.device) > (local.hlc, &local.device),
    }
}

/// Deterministic tie-break for the single `is_self = 1` speaker profile slot
/// across devices: highest `(hlc, device, id)` wins.
pub fn incoming_wins_self_slot(
    existing_self: Option<(&crate::domain::SyncStamp, &str)>,
    incoming_stamp: &crate::domain::SyncStamp,
    incoming_id: &str,
) -> bool {
    match existing_self {
        None => true,
        Some((_, existing_id)) if existing_id == incoming_id => true,
        Some((existing, existing_id)) => {
            (incoming_stamp.hlc, &incoming_stamp.device, incoming_id)
                > (existing.hlc, &existing.device, existing_id)
        }
    }
}

/// Sync failures.
#[derive(Debug, thiserror::Error)]
pub enum SyncError {
    /// Entity serialization failed.
    #[error("failed to encode sync event")]
    Encode,
    /// Entity deserialization failed (wrong shape or vault).
    #[error("failed to decode sync event")]
    Decode,
    /// Sealing/opening failed.
    #[error(transparent)]
    Crypto(#[from] CryptoError),
    /// The event failed ingest validation (malformed or
    /// non-canonical ids, header/payload mismatch, bad blob
    /// hashes). The message is a fixed, secret-free label.
    #[error("invalid sync event: {0}")]
    Invalid(&'static str),
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::{Capture, SyncStamp};

    fn stamp(hlc: u64, counter: u32, device: &str) -> SyncStamp {
        SyncStamp {
            hlc: Hlc::new(hlc, counter),
            device: DeviceId::parse(device).unwrap(),
            deleted: false,
        }
    }

    #[test]
    fn capture_event_round_trips_through_the_vault() {
        let vault = VaultKey::generate();
        let device = DeviceId::generate();
        let capture = Capture::note(
            "Camera idea",
            "shoot the mural",
            stamp(5, 0, device.as_str()),
        );
        let event = SyncEvent::capture_upsert(&vault, &capture).unwrap();
        let decoded: Capture = event.open(&vault).unwrap();
        assert_eq!(decoded, capture);
        assert_eq!(event.op, Op::Upsert);
        assert_eq!(event.entity_kind, EntityKind::Capture);
    }

    #[test]
    fn a_different_vault_cannot_open_the_event() {
        let vault = VaultKey::generate();
        let other = VaultKey::generate();
        let device = DeviceId::generate();
        let capture = Capture::note("a", "b", stamp(1, 0, device.as_str()));
        let event = SyncEvent::capture_upsert(&vault, &capture).unwrap();
        assert!(event.open::<Capture>(&other).is_err());
    }

    #[test]
    fn last_writer_wins_and_device_id_breaks_ties() {
        let low = stamp(10, 0, "0000000000000001");
        let high = stamp(10, 1, "0000000000000001");
        let same_clock_lower_device = stamp(10, 1, "0000000000000002");
        assert!(should_apply(Some(&low), &high));
        assert!(!should_apply(Some(&high), &low));
        assert!(should_apply(Some(&high), &same_clock_lower_device));
        assert!(!should_apply(Some(&same_clock_lower_device), &high));
        assert!(should_apply(None, &low));
    }

    #[test]
    fn tombstones_are_just_newer_records() {
        let deleted = SyncStamp {
            hlc: Hlc::new(20, 0),
            device: DeviceId::parse("0000000000000001").unwrap(),
            deleted: true,
        };
        let live = stamp(19, 0, "0000000000000002");
        assert!(should_apply(Some(&live), &deleted));
    }
}
