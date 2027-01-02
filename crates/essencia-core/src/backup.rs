//! Workspace backup rendering (ADR-0036): pure formatters that shape
//! a [`WorkspaceBackup`] into the same file tree the desktop exporter
//! writes — `backup.json` (versioned lossless snapshot), `TASKS.md`,
//! `COLLECTIONS.md`, and one Markdown file per capture under
//! `captures/`. Mobile divergence from the desktop format (recorded
//! in ADR-0036): records are the shared-core domain types (sync
//! stamps included), not the desktop service-layer records, so a
//! mobile `backup.json` round-trips through these same types rather
//! than through the desktop snapshot schema.
//!
//! Format semantics (file names, frontmatter, section layout, slug
//! rules) mirror `essencia-desktop/src/services/export.rs` as studied
//! for parity; the code here is written against the core domain
//! types. No I/O: the shell decides where files land (a timestamped
//! folder under a user-picked location on Android).
//!
//! Media bytes never enter this text tree (ADR-0096): the shell
//! additionally copies the blob files named by
//! [`WorkspaceBackup::media_hashes`] into a `media/` sidecar
//! folder when the user opts in, and verifies them by hash on
//! import. `backup.json` itself is unchanged by that layer.

use std::collections::{HashMap, HashSet};
use std::fmt::Write as _;

use serde::{Deserialize, Serialize};

use crate::diarization::AttributedSegment;
use crate::domain::{
    AiStamp, Capture, CaptureKind, CaptureLink, Collection, CollectionKind, SpaceEvent, SyncStamp,
    SyncedSpeakerProfile, Task, TaskStatus,
};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};

/// Snapshot format version written into `backup.json`.
pub const BACKUP_SNAPSHOT_VERSION: u32 = 1;

/// Lossless JSON snapshot filename inside the backup folder.
pub const BACKUP_JSON_FILENAME: &str = "backup.json";

/// Markdown roll-up filename for every local task.
pub const TASKS_FILENAME: &str = "TASKS.md";

/// Markdown roll-up filename for every local collection.
pub const COLLECTIONS_FILENAME: &str = "COLLECTIONS.md";

/// Subdirectory of the backup folder holding one Markdown file per capture.
pub const CAPTURES_DIR: &str = "captures";

/// Fallback slug used when a title sanitizes down to nothing.
pub const FALLBACK_SLUG: &str = "capture";

/// Hard cap on the sanitized filename slug so filesystems never see
/// name-too-long errors on pathological titles.
pub const MAX_SLUG_CHARS: usize = 64;

/// One whole workspace as the backup renders it.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct WorkspaceBackup {
    /// Active captures (not trashed, not tombstoned).
    pub captures: Vec<Capture>,
    /// Calendar events.
    pub events: Vec<SpaceEvent>,
    /// Tasks.
    pub tasks: Vec<Task>,
    /// Collections.
    pub collections: Vec<Collection>,
    /// Trashed captures (restorable), kept out of the Markdown tree
    /// but preserved losslessly in `backup.json`.
    #[serde(default)]
    pub trashed_captures: Vec<Capture>,
    /// Active Voice ID speaker profiles (`deleted = 0`), lossless in `backup.json`.
    #[serde(default)]
    pub speaker_profiles: Vec<SyncedSpeakerProfile>,
}

/// Versioned JSON export of a [`WorkspaceBackup`] snapshot.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct BackupSnapshot {
    /// Snapshot format version.
    pub version: u32,
    /// The serialized workspace payload.
    pub data: WorkspaceBackup,
}

impl BackupSnapshot {
    /// Wrap workspace data in the current snapshot version.
    pub fn new(data: WorkspaceBackup) -> Self {
        Self {
            version: BACKUP_SNAPSHOT_VERSION,
            data,
        }
    }

    /// Parse a snapshot produced by [`Self::to_json`] or by Essencia
    /// Desktop's `WorkspaceSnapshot` exporter (`backup.json` v1).
    /// Unsupported format versions are rejected here, in the core,
    /// so every shell (FFI included) inherits the same gate.
    pub fn from_json(json: &str) -> Result<Self, serde_json::Error> {
        let snapshot = match serde_json::from_str::<Self>(json) {
            Ok(snapshot) => snapshot,
            Err(mobile_err) => {
                let desktop: DesktopBackupSnapshot = match serde_json::from_str(json) {
                    Ok(snapshot) => snapshot,
                    Err(_) => return Err(mobile_err),
                };
                desktop.try_into().map_err(serde::de::Error::custom)?
            }
        };
        if snapshot.version != BACKUP_SNAPSHOT_VERSION {
            return Err(serde::de::Error::custom(format!(
                "unsupported backup version: {}",
                snapshot.version
            )));
        }
        Ok(snapshot)
    }
}

/// Desktop `WorkspaceSnapshot` serde adapter for cross-platform
/// `backup.json` import. Keeps Mobile's strict [`BackupSnapshot`]
/// serialization and synced domain types unchanged.
#[derive(Deserialize)]
struct DesktopBackupSnapshot {
    version: u32,
    data: DesktopWorkspaceBackup,
}

#[derive(Deserialize)]
struct DesktopWorkspaceBackup {
    captures: Vec<DesktopCapture>,
    #[serde(default)]
    events: Vec<DesktopSpaceEvent>,
    #[serde(default)]
    tasks: Vec<DesktopTask>,
    #[serde(default)]
    collections: Vec<DesktopCollection>,
    #[serde(default)]
    trashed_captures: Vec<DesktopCapture>,
    #[serde(default)]
    speaker_profiles: Vec<DesktopSpeakerProfile>,
}

#[derive(Deserialize)]
struct DesktopCapture {
    id: EntityId,
    source_id: Option<String>,
    kind: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    summary: String,
    #[serde(default)]
    body: String,
    created_at: Option<String>,
    audio_path: Option<String>,
    audio_duration: Option<String>,
    transcript: Option<String>,
    image_caption: Option<String>,
    image_asset: Option<String>,
    audio_asset: Option<String>,
    ai_status: Option<String>,
    #[serde(default)]
    ai_discarded_image: bool,
    #[serde(default)]
    tags: Vec<String>,
    #[serde(default)]
    links: Vec<CaptureLink>,
    #[serde(default)]
    collection_ids: Vec<EntityId>,
    #[serde(default, alias = "deleted_at")]
    trashed_at: Option<String>,
    #[serde(default)]
    tape_segments: Option<Vec<AttributedSegment>>,
    stamp: Option<SyncStamp>,
    ai_stamp: Option<AiStamp>,
}

#[derive(Deserialize)]
struct DesktopTask {
    id: EntityId,
    source_id: Option<String>,
    title: String,
    due_at: Option<String>,
    #[serde(default)]
    due_label: String,
    status: String,
    capture_id: Option<EntityId>,
    stamp: Option<SyncStamp>,
}

#[derive(Deserialize)]
struct DesktopCollection {
    id: EntityId,
    source_id: Option<String>,
    name: String,
    kind: Option<String>,
    smart: Option<bool>,
    rule: Option<String>,
    #[serde(default)]
    capture_ids: Vec<EntityId>,
    stamp: Option<SyncStamp>,
}

#[derive(Deserialize)]
struct DesktopSpaceEvent {
    id: EntityId,
    source_id: Option<String>,
    title: String,
    #[serde(default)]
    time_label: String,
    #[serde(default)]
    location: String,
    stamp: Option<SyncStamp>,
}

#[derive(Deserialize)]
struct DesktopSpeakerProfile {
    id: EntityId,
    display_name: String,
    #[serde(default)]
    is_self: bool,
    #[serde(default)]
    embedding_b64: Option<String>,
    #[serde(default)]
    embedding_blob: Option<Vec<u8>>,
    #[serde(default)]
    sample_count: u32,
    #[serde(default)]
    hlc: String,
    #[serde(default)]
    device_id: String,
    #[serde(default)]
    deleted: bool,
    #[serde(default)]
    updated_at: String,
    stamp: Option<SyncStamp>,
}

/// Extract a valid BLAKE3 blob hash from either a bare hash or a
/// host filesystem path (e.g. `/tmp/.../blobs/<hash>`).
fn normalize_blob_hash(raw: Option<&str>) -> Option<String> {
    let seg = raw?.rsplit(['/', '\\']).next()?;
    crate::crypto::is_valid_blob_hash(seg).then(|| seg.to_string())
}

fn convert_desktop_capture(
    raw: DesktopCapture,
    collection_backfill: &HashMap<EntityId, Vec<EntityId>>,
    is_trashed: bool,
) -> Result<Capture, String> {
    let kind = CaptureKind::parse(&raw.kind.to_ascii_lowercase())
        .ok_or_else(|| format!("unknown capture kind: {}", raw.kind))?;
    let mut collection_ids = raw.collection_ids;
    if let Some(extra) = collection_backfill.get(&raw.id) {
        for cid in extra {
            if !collection_ids.contains(cid) {
                collection_ids.push(cid.clone());
            }
        }
    }
    let image_asset = normalize_blob_hash(raw.image_asset.as_deref()).or(raw.image_asset);
    let audio_from_asset = normalize_blob_hash(raw.audio_asset.as_deref());
    let audio_from_path = normalize_blob_hash(raw.audio_path.as_deref());
    let (audio_asset, audio_path) = if let Some(hash) = audio_from_asset {
        let kept_path = if audio_from_path.is_some() {
            None
        } else {
            raw.audio_path
        };
        (Some(hash), kept_path)
    } else if let Some(hash) = audio_from_path {
        (Some(hash), None)
    } else {
        (None, raw.audio_path)
    };
    let trashed_at = if is_trashed {
        raw.trashed_at
            .or_else(|| raw.created_at.clone())
            .or_else(|| Some("1970-01-01T00:00:00".to_string()))
    } else {
        raw.trashed_at
    };
    Ok(Capture {
        id: raw.id,
        source_id: raw.source_id.unwrap_or_else(|| "local".to_string()),
        kind,
        title: raw.title,
        summary: raw.summary,
        body: raw.body,
        created_at: raw.created_at,
        audio_path,
        audio_duration: raw.audio_duration,
        transcript: raw.transcript,
        image_caption: raw.image_caption,
        image_asset,
        ai_status: raw.ai_status.unwrap_or_else(|| "idle".to_string()),
        ai_discarded_image: raw.ai_discarded_image,
        tags: raw.tags,
        ai_stamp: raw.ai_stamp.unwrap_or_else(AiStamp::legacy),
        links: raw.links,
        audio_asset,
        collection_ids,
        trashed_at,
        tape_segments: raw.tape_segments,
        stamp: raw.stamp.unwrap_or_else(SyncStamp::legacy),
    })
}

impl TryFrom<DesktopBackupSnapshot> for BackupSnapshot {
    type Error = String;

    fn try_from(desktop: DesktopBackupSnapshot) -> Result<Self, Self::Error> {
        let mut collection_backfill: HashMap<EntityId, Vec<EntityId>> = HashMap::new();
        let mut collections = Vec::with_capacity(desktop.data.collections.len());
        for col in desktop.data.collections {
            let kind = match col.kind {
                Some(raw_kind) => CollectionKind::parse(&raw_kind.to_ascii_lowercase())
                    .ok_or_else(|| format!("unknown collection kind: {raw_kind}"))?,
                None if col.smart == Some(true) => CollectionKind::Smart,
                None => CollectionKind::Manual,
            };
            for cap_id in col.capture_ids {
                collection_backfill
                    .entry(cap_id)
                    .or_default()
                    .push(col.id.clone());
            }
            collections.push(Collection {
                id: col.id,
                source_id: col.source_id.unwrap_or_else(|| "local".to_string()),
                name: col.name,
                kind,
                rule: col.rule,
                stamp: col.stamp.unwrap_or_else(SyncStamp::legacy),
            });
        }

        let captures = desktop
            .data
            .captures
            .into_iter()
            .map(|c| convert_desktop_capture(c, &collection_backfill, false))
            .collect::<Result<Vec<_>, _>>()?;
        let trashed_captures = desktop
            .data
            .trashed_captures
            .into_iter()
            .map(|c| convert_desktop_capture(c, &collection_backfill, true))
            .collect::<Result<Vec<_>, _>>()?;

        let mut tasks = Vec::with_capacity(desktop.data.tasks.len());
        for task in desktop.data.tasks {
            let status = TaskStatus::parse(&task.status.to_ascii_lowercase())
                .ok_or_else(|| format!("unknown task status: {}", task.status))?;
            tasks.push(Task {
                id: task.id,
                source_id: task.source_id.unwrap_or_else(|| "local".to_string()),
                title: task.title,
                due_at: task.due_at,
                due_label: task.due_label,
                status,
                capture_id: task.capture_id,
                stamp: task.stamp.unwrap_or_else(SyncStamp::legacy),
            });
        }

        let events = desktop
            .data
            .events
            .into_iter()
            .map(|event| SpaceEvent {
                id: event.id,
                source_id: event.source_id.unwrap_or_else(|| "local".to_string()),
                title: event.title,
                time_label: event.time_label,
                location: event.location,
                stamp: event.stamp.unwrap_or_else(SyncStamp::legacy),
            })
            .collect();

        let mut speaker_profiles = Vec::with_capacity(desktop.data.speaker_profiles.len());
        for raw in desktop.data.speaker_profiles {
            let stamp = match raw.stamp {
                Some(mut s) => {
                    if raw.deleted {
                        s.deleted = true;
                    }
                    s
                }
                None => {
                    let hlc = if raw.hlc.trim().is_empty() {
                        Hlc::ZERO
                    } else {
                        Hlc::decode(raw.hlc.trim())
                            .map_err(|_| format!("invalid speaker profile hlc: {}", raw.hlc))?
                    };
                    let device = if raw.device_id.trim().is_empty() {
                        DeviceId::legacy()
                    } else {
                        DeviceId::parse(raw.device_id.trim()).map_err(|_| {
                            format!("invalid speaker profile device id: {}", raw.device_id)
                        })?
                    };
                    SyncStamp {
                        hlc,
                        device,
                        deleted: raw.deleted,
                    }
                }
            };
            let (is_self, embedding_b64) = if stamp.deleted {
                (false, String::new())
            } else {
                let b64 = match raw.embedding_b64 {
                    Some(s) if !s.is_empty() => s,
                    other => raw
                        .embedding_blob
                        .as_deref()
                        .map(SyncedSpeakerProfile::encode_embedding_b64)
                        .or(other)
                        .unwrap_or_default(),
                };
                (raw.is_self, b64)
            };
            speaker_profiles.push(SyncedSpeakerProfile {
                id: raw.id,
                display_name: raw.display_name,
                is_self,
                embedding_b64,
                sample_count: raw.sample_count,
                updated_at: raw.updated_at,
                stamp,
            });
        }

        Ok(Self {
            version: desktop.version,
            data: WorkspaceBackup {
                captures,
                events,
                tasks,
                collections,
                trashed_captures,
                speaker_profiles,
            },
        })
    }
}

impl WorkspaceBackup {
    /// Rejects snapshots whose ids do not parse (ADR-0075): domain
    /// ids deserialize transparently, so a hand-edited or corrupt
    /// `backup.json` could otherwise smuggle a malformed entity id
    /// into the store — where the row-to-record conversion would
    /// then fail every subsequent list. Checked for every record id,
    /// task capture references, and stamp device ids, before any
    /// record is applied.
    pub fn validate_ids(&self) -> Result<(), String> {
        fn entity(id: &EntityId) -> Result<(), String> {
            EntityId::parse(id.as_str())
                .map(|_| ())
                .map_err(|_| "invalid backup: malformed entity id".to_string())
        }
        fn device(device: &DeviceId) -> Result<(), String> {
            DeviceId::parse(device.to_string())
                .map(|_| ())
                .map_err(|_| "invalid backup: malformed device id".to_string())
        }
        for capture in self.captures.iter().chain(&self.trashed_captures) {
            entity(&capture.id)?;
            device(&capture.stamp.device)?;
            device(&capture.ai_stamp.device)?;
            for collection_id in &capture.collection_ids {
                entity(collection_id)?;
            }
            if let Some(segments) = &capture.tape_segments {
                crate::diarization::validate_tape_segments(segments)
                    .map_err(|err| format!("invalid backup: {err}"))?;
            }
        }
        for profile in &self.speaker_profiles {
            entity(&profile.id)?;
            device(&profile.stamp.device)?;
            let op = if profile.stamp.deleted {
                crate::sync::Op::Delete
            } else {
                crate::sync::Op::Upsert
            };
            profile
                .validate(profile.id.as_str(), op)
                .map_err(|err| format!("invalid backup: {err}"))?;
        }
        for task in &self.tasks {
            entity(&task.id)?;
            device(&task.stamp.device)?;
            if let Some(capture_id) = &task.capture_id {
                entity(capture_id)?;
            }
        }
        for collection in &self.collections {
            entity(&collection.id)?;
            device(&collection.stamp.device)?;
        }
        for event in &self.events {
            entity(&event.id)?;
            device(&event.stamp.device)?;
        }
        Ok(())
    }

    /// Every distinct media blob hash referenced by active or
    /// trashed captures (`image_asset` + `audio_asset`), first-seen
    /// order, malformed values dropped. The backup tree itself
    /// stays text-only (these hashes ride inside `backup.json`);
    /// the shell copies the referenced blob files — blobs are
    /// content-addressed, so files are named by hash under a
    /// `media/` folder and verified on import. Trashed captures
    /// are included: their records travel in `backup.json`, so
    /// their media must too or they would restore broken.
    pub fn media_hashes(&self) -> Vec<String> {
        let mut seen: HashSet<String> = HashSet::new();
        let mut hashes = Vec::new();
        for capture in self.captures.iter().chain(&self.trashed_captures) {
            for asset in [capture.image_asset.as_ref(), capture.audio_asset.as_ref()]
                .into_iter()
                .flatten()
            {
                if crate::crypto::is_valid_blob_hash(asset) && seen.insert(asset.clone()) {
                    hashes.push(asset.clone());
                }
            }
        }
        hashes
    }

    /// Serialize to the pretty-printed lossless `backup.json` payload
    /// (human-inspectable; round-trips via [`BackupSnapshot::from_json`]).
    pub fn to_json(&self) -> Result<String, String> {
        serde_json::to_string_pretty(&BackupSnapshot::new(self.clone()))
            .map_err(|err| format!("serialize backup.json failed: {err}"))
    }

    /// Render the full backup file tree as `(relative path, contents)`
    /// pairs plus the counts the shell reports back to the user.
    pub fn files(&self) -> Result<BackupFiles, String> {
        let mut files = vec![
            (BACKUP_JSON_FILENAME.to_string(), self.to_json()?),
            (
                TASKS_FILENAME.to_string(),
                render_tasks_markdown(&self.tasks),
            ),
            (
                COLLECTIONS_FILENAME.to_string(),
                render_collections_markdown(&self.collections, &self.captures),
            ),
        ];
        let mut used_slugs: HashSet<String> = HashSet::new();
        for capture in &self.captures {
            let linked: Vec<Task> = self
                .tasks
                .iter()
                .filter(|t| t.capture_id.as_ref() == Some(&capture.id))
                .cloned()
                .collect();
            let slug = unique_slug(&mut used_slugs, sanitize_filename(&capture.title));
            files.push((
                format!("{CAPTURES_DIR}/{slug}.md"),
                render_capture_markdown(capture, &linked),
            ));
        }
        Ok(BackupFiles {
            media_hashes: self.media_hashes(),
            files,
            capture_count: self.captures.len(),
            task_count: self.tasks.len(),
            collection_count: self.collections.len(),
            event_count: self.events.len(),
            speaker_profile_count: self.speaker_profiles.len(),
        })
    }
}

/// Per-kind counts of records an import actually applied (ADR-0075):
/// stale (local-newer) and duplicate records are excluded — they are
/// no-ops under the merge rules, not imports.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct BackupImportOutcome {
    /// Active captures applied.
    pub captures: usize,
    /// Trashed captures applied (restored into Trash).
    pub trashed_captures: usize,
    /// Tasks applied.
    pub tasks: usize,
    /// Collections applied.
    pub collections: usize,
    /// Calendar events applied.
    pub events: usize,
    /// Voice ID speaker profiles applied.
    pub speaker_profiles: usize,
}

/// The rendered backup tree plus its summary counts.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BackupFiles {
    /// Distinct valid media blob hashes referenced by the captures
    /// (see [`WorkspaceBackup::media_hashes`]); the shell copies
    /// these blob files under `media/` when media is included.
    pub media_hashes: Vec<String>,
    /// `(relative path inside the backup folder, contents)` in write
    /// order: `backup.json`, `TASKS.md`, `COLLECTIONS.md`, then one
    /// `captures/<slug>.md` per active capture.
    pub files: Vec<(String, String)>,
    /// Number of Markdown capture files rendered.
    pub capture_count: usize,
    /// Number of tasks in `TASKS.md`.
    pub task_count: usize,
    /// Number of collections in `COLLECTIONS.md`.
    pub collection_count: usize,
    /// Number of events embedded in `backup.json`.
    pub event_count: usize,
    /// Number of active speaker profiles embedded in `backup.json`.
    pub speaker_profile_count: usize,
}

/// Stable ASCII slug for a human title: lowercase alphanumeric plus
/// `-`/`_`, trimmed of edge separators, capped at
/// [`MAX_SLUG_CHARS`], falling back to [`FALLBACK_SLUG`] when nothing
/// survives. Path separators and every non-ASCII byte are dropped,
/// so the result can never traverse a path.
pub fn sanitize_filename(raw: &str) -> String {
    let mut slug = String::with_capacity(raw.len().min(MAX_SLUG_CHARS));
    let mut pending_dash = false;
    for ch in raw.chars() {
        if ch.is_ascii_alphanumeric() {
            if pending_dash && !slug.is_empty() && slug.len() < MAX_SLUG_CHARS {
                slug.push('-');
            }
            if slug.len() >= MAX_SLUG_CHARS {
                break;
            }
            slug.push(ch.to_ascii_lowercase());
            pending_dash = false;
        } else if !slug.is_empty() {
            pending_dash = true;
        }
    }
    let trimmed = slug.trim_matches('-');
    if trimmed.is_empty() {
        FALLBACK_SLUG.to_owned()
    } else {
        trimmed.to_owned()
    }
}

/// Next collision-free slug for `base`: appends `-2`, `-3`, … until
/// the *final* slug is unused. Tracking final slugs (not per-base
/// counts) matters when a later title sanitizes to an already-issued
/// suffixed slug: titles `foo`, `foo`, `foo-2` must not emit
/// `foo-2` twice and overwrite one capture's Markdown with another's.
/// Suffixed candidates stay within [`MAX_SLUG_CHARS`] by truncating
/// the base (and any trailing `-` the truncation exposes).
fn unique_slug(used: &mut HashSet<String>, base: String) -> String {
    if used.insert(base.clone()) {
        return base;
    }
    let mut suffix = 2u32;
    loop {
        let tail = format!("-{suffix}");
        let keep = MAX_SLUG_CHARS.saturating_sub(tail.len());
        let head = base[..keep.min(base.len())].trim_end_matches('-');
        let candidate = format!("{head}{tail}");
        if used.insert(candidate.clone()) {
            return candidate;
        }
        suffix += 1;
    }
}

/// YAML-safe double-quoted scalar (the frontmatter form that never
/// needs block/fold reasoning): escapes `\`, `"`, and controls.
fn yaml_quote(value: &str) -> String {
    let mut out = String::with_capacity(value.len() + 2);
    out.push('"');
    for c in value.chars() {
        match c {
            '\\' | '"' => {
                out.push('\\');
                out.push(c);
            }
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                let _ = write!(out, "\\u{c:04x}", c = c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn link_line(link: &CaptureLink) -> String {
    if link.title.is_empty() {
        format!("- {}", link.url)
    } else {
        format!("- {} — {} ({})", link.url, link.title, link.domain)
    }
}

/// One capture as a Markdown file: YAML frontmatter (id, kind, title,
/// created_at, tags) followed by the summary, body, transcript
/// section, extracted links, and the tasks linked to this capture.
pub fn render_capture_markdown(capture: &Capture, linked_tasks: &[Task]) -> String {
    let mut out = String::from("---\n");
    let _ = writeln!(out, "id: {}", yaml_quote(&capture.id.to_string()));
    let _ = writeln!(out, "kind: {}", capture.kind.as_str());
    let _ = writeln!(out, "title: {}", yaml_quote(&capture.title));
    if let Some(created_at) = &capture.created_at {
        let _ = writeln!(out, "created_at: {}", yaml_quote(created_at));
    }
    let _ = write!(out, "tags: [");
    for (index, tag) in capture.tags.iter().enumerate() {
        if index > 0 {
            out.push_str(", ");
        }
        out.push_str(&yaml_quote(tag));
    }
    let _ = writeln!(out, "]");
    out.push_str("---\n\n");

    let _ = writeln!(out, "# {}", capture.title);
    let _ = writeln!(out);
    if !capture.summary.is_empty() {
        let _ = writeln!(out, "> {}", capture.summary);
        let _ = writeln!(out);
    }
    if !capture.body.is_empty() {
        let _ = writeln!(out, "{}", capture.body);
        let _ = writeln!(out);
    }
    if let Some(transcript) = &capture.transcript {
        let _ = writeln!(out, "## Transcript");
        let _ = writeln!(out);
        let _ = writeln!(out, "{transcript}");
        let _ = writeln!(out);
    }
    if !capture.links.is_empty() {
        let _ = writeln!(out, "## Links");
        let _ = writeln!(out);
        for link in &capture.links {
            let _ = writeln!(out, "{}", link_line(link));
        }
        let _ = writeln!(out);
    }
    let _ = writeln!(out, "## Tasks");
    let _ = writeln!(out);
    if linked_tasks.is_empty() {
        let _ = writeln!(out, "_No linked tasks._");
    } else {
        for task in linked_tasks {
            let due = if task.due_label.is_empty() {
                String::new()
            } else {
                format!(" (due: {})", task.due_label)
            };
            let _ = writeln!(out, "- [{}] {}{due}", task.status.as_str(), task.title);
        }
    }
    out
}

/// Markdown roll-up of every task: status glyph, title, due label,
/// and linked capture id.
pub fn render_tasks_markdown(tasks: &[Task]) -> String {
    let mut out = String::from("# Tasks\n\n");
    let _ = writeln!(out, "{} exported tasks.", tasks.len());
    let _ = writeln!(out);
    for task in tasks {
        let due = if task.due_label.is_empty() {
            String::new()
        } else {
            format!(" — due {}", task.due_label)
        };
        let capture = task
            .capture_id
            .as_ref()
            .map(|id| format!(" (capture: {id})"))
            .unwrap_or_default();
        let _ = writeln!(
            out,
            "- [{}] {}{}{}",
            task.status.as_str(),
            task.title,
            due,
            capture
        );
    }
    out
}

/// ` (due: …)` suffix for a task line: blank and the pipeline's
/// "No due date" sentinel (`NO_DUE_LABEL`, case-insensitive) render
/// no suffix at all.
fn task_due_suffix(due_label: &str) -> String {
    let trimmed = due_label.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("no due date") {
        String::new()
    } else {
        format!(" (due: {trimmed})")
    }
}

/// One collection as a single Markdown file (the Library Collection
/// Share sheet): heading, subtitle (the rule for smart collections),
/// an empty-state note, then each member capture's title, meta line,
/// summary, body, transcript, links, and its linked tasks. Text
/// only — media blobs are never bundled. Membership resolution is
/// the caller's job (stored ids for manual, the rule for smart).
pub fn render_collection_markdown(
    collection: &Collection,
    members: &[Capture],
    tasks: &[Task],
) -> String {
    let mut out = String::from("# ");
    out.push_str(&collection.name);
    out.push_str("\n\n");
    let count = members.len();
    let noun = if count == 1 { "item" } else { "items" };
    let mut subtitle = format!("{count} {noun}");
    let smart_rule = if collection.kind == CollectionKind::Smart {
        collection
            .rule
            .as_deref()
            .map(str::trim)
            .filter(|rule| !rule.is_empty())
    } else {
        None
    };
    if let Some(rule) = smart_rule {
        subtitle.push_str(&format!(" — smart: {rule}"));
    }
    let _ = writeln!(out, "{subtitle}");
    let _ = writeln!(out);
    if members.is_empty() {
        let _ = writeln!(out, "_No members._");
        return out;
    }
    for capture in members {
        let _ = writeln!(out, "## {}", capture.title);
        let _ = writeln!(out);
        let mut meta = capture.kind.as_str().to_string();
        if let Some(created_at) = &capture.created_at {
            meta.push_str(&format!(" · {created_at}"));
        }
        let _ = writeln!(out, "{meta}");
        let _ = writeln!(out);
        if !capture.summary.is_empty() {
            let _ = writeln!(out, "> {}", capture.summary);
            let _ = writeln!(out);
        }
        if !capture.body.is_empty() {
            let _ = writeln!(out, "{}", capture.body);
            let _ = writeln!(out);
        }
        if let Some(transcript) = &capture.transcript {
            let _ = writeln!(out, "### Transcript");
            let _ = writeln!(out);
            let _ = writeln!(out, "{transcript}");
            let _ = writeln!(out);
        }
        if !capture.links.is_empty() {
            let _ = writeln!(out, "### Links");
            let _ = writeln!(out);
            for link in &capture.links {
                let _ = writeln!(out, "{}", link_line(link));
            }
            let _ = writeln!(out);
        }
        let linked: Vec<&Task> = tasks
            .iter()
            .filter(|task| task.capture_id.as_ref() == Some(&capture.id))
            .collect();
        if !linked.is_empty() {
            let _ = writeln!(out, "### Tasks");
            let _ = writeln!(out);
            for task in linked {
                let _ = writeln!(
                    out,
                    "- [{}] {}{}",
                    task.status.as_str(),
                    task.title,
                    task_due_suffix(&task.due_label)
                );
            }
            let _ = writeln!(out);
        }
    }
    out
}

/// Markdown roll-up of every collection (manual or smart) with its
/// members, resolved to capture titles where available. Membership is
/// derived from the captures' `collection_ids` (the core stores
/// membership on the capture side).
pub fn render_collections_markdown(collections: &[Collection], captures: &[Capture]) -> String {
    let titles: HashMap<EntityId, &str> = captures
        .iter()
        .map(|c| (c.id.clone(), c.title.as_str()))
        .collect();
    let mut out = String::from("# Collections\n\n");
    let _ = writeln!(out, "{} exported collections.", collections.len());
    let _ = writeln!(out);
    for collection in collections {
        let _ = writeln!(out, "## {} ({})", collection.name, collection.kind.as_str());
        let _ = writeln!(out);
        if let Some(rule) = &collection.rule {
            let _ = writeln!(out, "Rule: {rule}");
            let _ = writeln!(out);
        }
        let members: Vec<&Capture> = captures
            .iter()
            .filter(|c| c.collection_ids.contains(&collection.id))
            .collect();
        if members.is_empty() {
            let _ = writeln!(out, "_No members._");
        } else {
            for capture in members {
                let title = titles.get(&capture.id).copied().unwrap_or_default();
                let title = if title.is_empty() {
                    capture.id.to_string()
                } else {
                    title.to_string()
                };
                let _ = writeln!(out, "- {title} ({})", capture.id);
            }
        }
        let _ = writeln!(out);
    }
    out
}

#[cfg(test)]
#[path = "backup_tests.rs"]
mod tests;
