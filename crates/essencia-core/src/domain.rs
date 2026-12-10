//! Domain records shared by Essencia Desktop and Essencia Mobile.
//!
//! Field names and value domains mirror the desktop SQLite schema
//! (`open-essential/migrations/0001..0004`) so the two storages can hold the
//! same rows. Every record additionally carries a [`SyncStamp`]: the HLC of the
//! last write, the device that produced it, and a tombstone flag. That triple
//! is what the sync log uses to resolve concurrent edits; it is additive to the
//! desktop schema (see `migrations/0005_sync_columns.sql`).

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
    /// Normalized tags.
    pub tags: Vec<String>,
    /// Sync metadata.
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
            stamp,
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

/// Maximum tags kept per capture; matches the desktop write-path cap.
pub const MAX_TAGS_PER_CAPTURE: usize = 8;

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
    fn capture_note_defaults_are_desktop_compatible() {
        let capture = Capture::note("Title", "Body", stamp());
        assert_eq!(capture.source_id, "local");
        assert_eq!(capture.ai_status, "idle");
        assert!(!capture.ai_discarded_image);
        assert!(!capture.stamp.deleted);
    }
}
