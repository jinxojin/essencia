//! Domain records shared by Essencia Desktop and Essencia Mobile.
//!
//! Field names and value domains mirror the desktop SQLite schema
//! (`essencia-desktop/migrations/0001..0007`) so the two storages can hold the
//! same rows. Every record additionally carries a [`SyncStamp`]: the HLC of the
//! last write, the device that produced it, and a tombstone flag. That triple
//! is what the sync log uses to resolve concurrent edits; it is additive to the
//! desktop schema (see `migrations/0008_sync_columns.sql`).

use serde::{Deserialize, Serialize};

use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};

/// Per-record sync metadata. Present on every synced entity.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncStamp {
    /// Last write timestamp; the winner in a concurrent-edit race.
    pub hlc: Hlc,
    /// Device that produced `hlc`.
    pub device: DeviceId,
    /// Tombstone marker; deleted rows travel as tombstones, never vanish.
    pub deleted: bool,
}

impl SyncStamp {
    /// Stamp for rows written before the sync columns existed: epoch HLC and
    /// the reserved legacy device, so every peer resolves them identically.
    pub fn legacy() -> Self {
        Self {
            hlc: Hlc::ZERO,
            device: DeviceId::legacy(),
            deleted: false,
        }
    }
}

/// AI-group stamp: who produced the current AI enrichment and when.
///
/// Captures carry two independent stamps (ADR-0005): the user stamp
/// (`SyncStamp`) governs user fields, the AI stamp governs AI fields
/// (`summary`, `transcript`, `image_caption`, `ai_status`,
/// `ai_discarded_image`). Ordering is `(hlc, device)`, exactly
/// like `SyncStamp`, so both groups converge independently under LWW.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub struct AiStamp {
    /// HLC of the AI pass that produced the current AI fields.
    pub hlc: Hlc,
    /// Device that ran the AI pass.
    pub device: DeviceId,
}

impl AiStamp {
    /// Stamp for captures that were never AI-enriched: epoch HLC and the
    /// reserved legacy device, so every peer resolves them identically.
    pub fn legacy() -> Self {
        Self {
            hlc: Hlc::ZERO,
            device: DeviceId::legacy(),
        }
    }

    /// Whether this is the never-enriched stamp.
    pub fn is_legacy(&self) -> bool {
        self.hlc == Hlc::ZERO && self.device == DeviceId::legacy()
    }
}

impl Default for AiStamp {
    fn default() -> Self {
        Self::legacy()
    }
}

/// One link extracted from a capture (AI group; desktop `capture_links`).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct CaptureLink {
    /// Link target.
    #[serde(default)]
    pub url: String,
    /// Link title (AI-extracted, may be empty).
    #[serde(default)]
    pub title: String,
    /// Host domain.
    #[serde(default)]
    pub domain: String,
}

/// Kind of capture in the library.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CaptureKind {
    /// Text note.
    Note,
    /// Voice memo (WAV on disk + optional transcript).
    Voice,
    /// Screenshot / image capture.
    Screenshot,
    /// Saved web page.
    Web,
}

impl CaptureKind {
    /// Wire/SQL value (`note`, `voice`, `screenshot`, `web`).
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Note => "note",
            Self::Voice => "voice",
            Self::Screenshot => "screenshot",
            Self::Web => "web",
        }
    }

    /// Parses the wire/SQL value.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "note" => Some(Self::Note),
            "voice" => Some(Self::Voice),
            "screenshot" => Some(Self::Screenshot),
            "web" => Some(Self::Web),
            _ => None,
        }
    }
}

/// A capture: note, voice memo, screenshot, or saved page.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Capture {
    /// Stable entity id (UUIDv7).
    pub id: EntityId,
    /// Workspace source; `local` for the device-owned workspace.
    pub source_id: String,
    /// Capture kind.
    pub kind: CaptureKind,
    /// Short title (may be empty; AI fills it on desktop).
    pub title: String,
    /// One-line summary.
    pub summary: String,
    /// Full body text.
    pub body: String,
    /// Floating local timestamp `YYYY-MM-DDTHH:MM:SS`.
    pub created_at: Option<String>,
    /// Path to recorded audio on the owning device.
    pub audio_path: Option<String>,
    /// Human duration label for audio.
    pub audio_duration: Option<String>,
    /// ASR transcript.
    pub transcript: Option<String>,
    /// Vision caption.
    pub image_caption: Option<String>,
    /// Path/key of the image asset (blob hash once synced).
    pub image_asset: Option<String>,
    /// Local AI pipeline status label (`idle`, `queued`, `done`, `error`).
    pub ai_status: String,
    /// Whether the AI pass discarded its image input.
    pub ai_discarded_image: bool,
    /// Normalized tags. USER group (ADR-0005): AI tag proposals are
    /// applied by the desktop as user-stamped saves gated on the user
    /// stamp not having moved; there is no tag union-merge (it would
    /// make tag deletion impossible).
    pub tags: Vec<String>,
    /// AI-group stamp (see [`AiStamp`]); legacy until first enrichment.
    #[serde(default)]
    pub ai_stamp: AiStamp,
    /// Extracted links. USER group (ADR-0005 correction 2026-12-10):
    /// users paste URLs in Quick Capture and share via Android
    /// `ACTION_SEND` without AI running, so AI passes must not
    /// overwrite/drop them. Travels inside the capture payload.
    #[serde(default)]
    pub links: Vec<CaptureLink>,
    /// BLAKE3 hex of the audio blob, when synced (D9) mirroring
    /// `image_asset`. `audio_path` is a device-local locator only and
    /// is stripped from sealed payloads; peers resolve their own path
    /// after fetching+verifying the blob by this hash.
    #[serde(default)]
    pub audio_asset: Option<String>,
    /// Manual collection memberships. USER group; smart membership is
    /// derived live from rules on each device, never synced.
    #[serde(default)]
    pub collection_ids: Vec<EntityId>,
    /// Trash stamp (floating-local `YYYY-MM-DDTHH:MM:SS`, desktop
    /// `deleted_at` verbatim): `Some` = in Trash (hidden, restorable).
    /// Distinct from `stamp.deleted` (sync tombstone, ADR-0005/HANDOFF D8).
    #[serde(default)]
    pub trashed_at: Option<String>,
    /// Structured speaker turns for Tape captures (AI field group; `None`
    /// when absent/legacy so v0.8.0 payloads and existing sync vectors stay
    /// byte-identical, `Some(vec![])` when explicitly cleared on re-transcribe).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tape_segments: Option<Vec<crate::diarization::AttributedSegment>>,
    /// Sync metadata (user stamp).
    pub stamp: SyncStamp,
}

impl Capture {
    /// Minimal local-only note, used by capture entry points and tests.
    pub fn note(title: impl Into<String>, body: impl Into<String>, stamp: SyncStamp) -> Self {
        Self {
            id: EntityId::new(),
            source_id: "local".to_string(),
            kind: CaptureKind::Note,
            title: title.into(),
            summary: String::new(),
            body: body.into(),
            created_at: None,
            audio_path: None,
            audio_duration: None,
            transcript: None,
            image_caption: None,
            image_asset: None,
            ai_status: "idle".to_string(),
            ai_discarded_image: false,
            tags: Vec::new(),
            ai_stamp: AiStamp::legacy(),
            links: Vec::new(),
            audio_asset: None,
            collection_ids: Vec::new(),
            trashed_at: None,
            tape_segments: None,
            stamp,
        }
    }

    /// Minimal local-only voice memo (ADR-0008 speech path): WAV file
    /// on disk at `audio_path` (device-local, stripped from sealed
    /// payloads), transcript fills in later via the AI field group.
    pub fn voice(
        title: impl Into<String>,
        audio_path: impl Into<String>,
        stamp: SyncStamp,
    ) -> Self {
        Self {
            kind: CaptureKind::Voice,
            audio_path: Some(audio_path.into()),
            ..Self::note(title, String::new(), stamp)
        }
    }

    /// Screenshot/image capture: pixels live in the blob store under
    /// `image_asset` (BLAKE3 content hash, ADR-0012); any caption
    /// arrives later via the AI field group.
    pub fn screenshot(
        title: impl Into<String>,
        image_asset: impl Into<String>,
        stamp: SyncStamp,
    ) -> Self {
        Self {
            kind: CaptureKind::Screenshot,
            image_asset: Some(image_asset.into()),
            ..Self::note(title, String::new(), stamp)
        }
    }
}

/// Task status.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum TaskStatus {
    /// Due in the future or undated.
    Upcoming,
    /// Past its due date and not completed.
    Overdue,
    /// Done.
    Completed,
}

impl TaskStatus {
    /// Wire/SQL value.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Upcoming => "upcoming",
            Self::Overdue => "overdue",
            Self::Completed => "completed",
        }
    }

    /// Parses the wire/SQL value.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "upcoming" => Some(Self::Upcoming),
            "overdue" => Some(Self::Overdue),
            "completed" => Some(Self::Completed),
            _ => None,
        }
    }
}

/// A task extracted (on desktop) or created manually.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Task {
    /// Stable entity id.
    pub id: EntityId,
    /// Workspace source.
    pub source_id: String,
    /// Task text.
    pub title: String,
    /// Floating local due timestamp, if known.
    pub due_at: Option<String>,
    /// Human due label.
    pub due_label: String,
    /// Status.
    pub status: TaskStatus,
    /// Originating capture, if any.
    pub capture_id: Option<EntityId>,
    /// Sync metadata.
    pub stamp: SyncStamp,
}

/// A calendar event extracted from a capture.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpaceEvent {
    /// Stable entity id.
    pub id: EntityId,
    /// Workspace source.
    pub source_id: String,
    /// Event title.
    pub title: String,
    /// Human time label.
    pub time_label: String,
    /// Location text.
    pub location: String,
    /// Sync metadata.
    pub stamp: SyncStamp,
}

/// Collection kind.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CollectionKind {
    /// Explicit membership.
    Manual,
    /// Membership computed from a rule expression.
    Smart,
}

impl CollectionKind {
    /// Wire/SQL value.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Manual => "manual",
            Self::Smart => "smart",
        }
    }

    /// Parses the wire/SQL value.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "manual" => Some(Self::Manual),
            "smart" => Some(Self::Smart),
            _ => None,
        }
    }
}

/// A manual or rule-based collection.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Collection {
    /// Stable entity id.
    pub id: EntityId,
    /// Workspace source.
    pub source_id: String,
    /// Display name.
    pub name: String,
    /// Manual vs smart.
    pub kind: CollectionKind,
    /// Rule expression for smart collections (`tag:ideas`, `#todo`, `voice`...).
    pub rule: Option<String>,
    /// Sync metadata.
    pub stamp: SyncStamp,
}

/// Singleton entity id for the vault-synced sync preferences row.
/// There is exactly one `SyncPrefs` per vault; events for it target
/// this fixed id so HLC LWW converges both devices to one record.
pub const SYNC_PREFS_ENTITY_ID: &str = "sync_prefs";

/// Vault-synced sync preferences: which media kinds travel with a
/// sync session. Both default to `true` (sync everything, the
/// pre-toggle behavior). Persisted in `vault_meta`
/// (`sync.prefs.json` + `sync.prefs.hlc` + `sync.prefs.device`) and
/// logged through `sync_events` as a singleton record, so a toggle
/// on either device converges via HLC last-writer-wins.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncPrefs {
    /// Sync image/screenshot blobs (`image_asset` hashes).
    #[serde(default = "default_true")]
    pub sync_images: bool,
    /// Sync voice-memo audio blobs (`audio_asset` hashes).
    #[serde(default = "default_true")]
    pub sync_audio: bool,
    /// Opt-in iroh relay (n0 relay + DNS/Pkarr discovery + hole-punching)
    /// for VPN / 5G sync. Defaults to `false` (LAN-only mDNS) so payloads
    /// serialized before this field existed deserialize as `false`.
    #[serde(default)]
    pub allow_relay: bool,
    /// Sync metadata for this singleton prefs record.
    pub stamp: SyncStamp,
}

fn default_true() -> bool {
    true
}

impl SyncPrefs {
    /// Factory defaults: sync pictures and voice memos, pinned to the
    /// legacy stamp so any real write wins over an absent record.
    pub fn defaults() -> Self {
        Self {
            sync_images: true,
            sync_audio: true,
            allow_relay: false,
            stamp: SyncStamp::legacy(),
        }
    }
}

impl Default for SyncPrefs {
    fn default() -> Self {
        Self::defaults()
    }
}

/// Maximum tags kept per capture; matches the desktop write-path cap.
pub const MAX_TAGS_PER_CAPTURE: usize = 8;

/// Synced voice profile payload (zero `chrono` dependency for desktop parity).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SyncedSpeakerProfile {
    pub id: EntityId,
    pub display_name: String,
    pub is_self: bool,
    pub embedding_b64: String,
    pub sample_count: u32,
    pub updated_at: String,
    pub stamp: SyncStamp,
}

impl SyncedSpeakerProfile {
    /// Encodes raw embedding bytes using URL-safe base64 without padding.
    pub fn encode_embedding_b64(bytes: &[u8]) -> String {
        use base64::Engine as _;
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes)
    }

    /// Decodes `embedding_b64` back into raw embedding bytes.
    pub fn decode_embedding_bytes(&self) -> Result<Vec<u8>, crate::sync::SyncError> {
        use base64::Engine as _;
        base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(self.embedding_b64.as_bytes())
            .map_err(|_| crate::sync::SyncError::Invalid("invalid speaker embedding encoding"))
    }

    /// Validates a received speaker profile against its event header and
    /// voiceprint invariants.
    pub fn validate(
        &self,
        header_entity_id: &str,
        header_op: crate::sync::Op,
    ) -> Result<(), crate::sync::SyncError> {
        use crate::sync::{Op, SyncError};
        if self.id.as_str() != header_entity_id {
            return Err(SyncError::Invalid("speaker profile id mismatch"));
        }
        if DeviceId::parse(self.stamp.device.as_str()).is_err() {
            return Err(SyncError::Invalid("malformed stamp device id"));
        }
        if header_op == Op::Delete || self.stamp.deleted {
            return Ok(());
        }
        let name_len = self.display_name.trim().chars().count();
        if name_len == 0 || name_len > crate::diarization::MAX_SPEAKER_LABEL_CHARS {
            return Err(SyncError::Invalid("invalid speaker display name"));
        }
        if self.sample_count < 1 {
            return Err(SyncError::Invalid("invalid speaker sample count"));
        }
        let bytes = self.decode_embedding_bytes()?;
        if bytes.len() != crate::diarization::EMBEDDING_BYTES {
            return Err(SyncError::Invalid("invalid speaker embedding length"));
        }
        let vec = crate::diarization::decode_embedding(&bytes)
            .map_err(|_| SyncError::Invalid("invalid speaker embedding"))?;
        if crate::diarization::l2_normalize(&vec).is_none() {
            return Err(SyncError::Invalid("zero-norm speaker embedding"));
        }
        Ok(())
    }
}

/// Canonical tag for Tape/Meeting Mode captures (ADR-0111 §3 invariant
/// tag, Tape Mode slice 1): every new meeting/tape capture carries it, so
/// routing and filtering never depend on AI output. Reads stay compatible
/// with the legacy spelling through [`is_tape_tag`].
pub const TAPE_TAG: &str = "tape";
/// Legacy spelling of the Tape Mode invariant tag (Phase 1 shipped
/// `meeting`). Read-only compatibility: new captures always carry
/// [`TAPE_TAG`], never this one.
pub const TAPE_TAG_LEGACY: &str = "meeting";

/// True when `tag` identifies a Tape/Meeting Mode capture: a
/// case-insensitive match on either the canonical `tape` or the legacy
/// `meeting` spelling.
pub fn is_tape_tag(tag: &str) -> bool {
    tag.eq_ignore_ascii_case(TAPE_TAG) || tag.eq_ignore_ascii_case(TAPE_TAG_LEGACY)
}

/// Trims, drops empties, case-insensitively dedupes, and caps a tag list.
///
/// First-seen spelling wins, and the cap is applied after dedupe so a burst of
/// duplicate tags can never crowd out distinct ones.
pub fn normalize_tags<I, S>(tags: I) -> Vec<String>
where
    I: IntoIterator<Item = S>,
    S: AsRef<str>,
{
    let mut seen: Vec<String> = Vec::new();
    for tag in tags {
        let trimmed = tag.as_ref().trim().trim_start_matches('#').trim();
        if trimmed.is_empty() {
            continue;
        }
        let lower = trimmed.to_lowercase();
        if seen
            .iter()
            .any(|existing: &String| existing.to_lowercase() == lower)
        {
            continue;
        }
        seen.push(trimmed.to_string());
        if seen.len() == MAX_TAGS_PER_CAPTURE {
            break;
        }
    }
    seen
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stamp() -> SyncStamp {
        SyncStamp {
            hlc: Hlc::new(10, 0),
            device: DeviceId::parse("0123456789abcdef").unwrap(),
            deleted: false,
        }
    }

    #[test]
    fn kinds_round_trip_through_sql_values() {
        for kind in [
            CaptureKind::Note,
            CaptureKind::Voice,
            CaptureKind::Screenshot,
            CaptureKind::Web,
        ] {
            assert_eq!(CaptureKind::parse(kind.as_str()), Some(kind));
        }
        for status in [
            TaskStatus::Upcoming,
            TaskStatus::Overdue,
            TaskStatus::Completed,
        ] {
            assert_eq!(TaskStatus::parse(status.as_str()), Some(status));
        }
        assert_eq!(CollectionKind::parse("smart"), Some(CollectionKind::Smart));
        assert!(CaptureKind::parse("gif").is_none());
    }

    #[test]
    fn tags_are_trimmed_deduped_and_capped() {
        let raw = vec![
            " #Ideas ".to_string(),
            "ideas".to_string(),
            "".to_string(),
            "rust".to_string(),
            "Rust".to_string(),
        ];
        assert_eq!(normalize_tags(raw), vec!["Ideas", "rust"]);
    }

    #[test]
    fn tag_cap_applies_after_dedupe() {
        let raw: Vec<String> = (0..40).map(|n| format!("tag{}", n % 20)).collect();
        let tags = normalize_tags(raw);
        assert_eq!(tags.len(), MAX_TAGS_PER_CAPTURE);
    }

    #[test]
    fn sync_prefs_without_allow_relay_deserializes_as_false() {
        // Payloads written before `allow_relay` existed carry no such key.
        let legacy = r#"{
            "sync_images": true,
            "sync_audio": false,
            "stamp": {
                "hlc": {"wall_ms": 10, "counter": 0},
                "device": "0123456789abcdef",
                "deleted": false
            }
        }"#;
        let prefs: SyncPrefs = serde_json::from_str(legacy).unwrap();
        assert!(!prefs.allow_relay);
        assert!(prefs.sync_images && !prefs.sync_audio);
        assert!(!SyncPrefs::defaults().allow_relay);
        // And the new field round-trips when present.
        let mut on = prefs.clone();
        on.allow_relay = true;
        let raw = serde_json::to_string(&on).unwrap();
        let back: SyncPrefs = serde_json::from_str(&raw).unwrap();
        assert!(back.allow_relay);
    }

    #[test]
    fn capture_note_defaults_are_desktop_compatible() {
        let capture = Capture::note("Title", "Body", stamp());
        assert_eq!(capture.source_id, "local");
        assert_eq!(capture.ai_status, "idle");
        assert!(!capture.ai_discarded_image);
        assert!(!capture.stamp.deleted);
    }

    #[test]
    fn tape_tag_matches_both_spellings_case_insensitively() {
        assert!(is_tape_tag("tape"));
        assert!(is_tape_tag("TAPE"));
        assert!(is_tape_tag("Tape"));
        assert!(is_tape_tag("meeting"));
        assert!(is_tape_tag("MEETING"));
        assert!(!is_tape_tag("meetings"));
        assert!(!is_tape_tag("tape-meeting"));
        assert!(!is_tape_tag(""));
        assert_eq!(TAPE_TAG, "tape");
        assert_eq!(TAPE_TAG_LEGACY, "meeting");
    }
}
