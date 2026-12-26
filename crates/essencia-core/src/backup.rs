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

use crate::domain::{
    AiStamp, Capture, CaptureKind, CaptureLink, Collection, CollectionKind, SpaceEvent, SyncStamp,
    Task, TaskStatus,
};
use crate::ids::EntityId;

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
    pub fn from_json(json: &str) -> Result<Self, serde_json::Error> {
        match serde_json::from_str::<Self>(json) {
            Ok(snapshot) => Ok(snapshot),
            Err(mobile_err) => {
                let desktop: DesktopBackupSnapshot = match serde_json::from_str(json) {
                    Ok(snapshot) => snapshot,
                    Err(_) => return Err(mobile_err),
                };
                desktop.try_into().map_err(serde::de::Error::custom)
            }
        }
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

        Ok(Self {
            version: desktop.version,
            data: WorkspaceBackup {
                captures,
                events,
                tasks,
                collections,
                trashed_captures,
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
        use crate::ids::DeviceId;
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
        let mut used_slugs: HashMap<String, u32> = HashMap::new();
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

/// Next collision-free slug for `base`: appends `-2`, `-3`, … until unused.
fn unique_slug(used: &mut HashMap<String, u32>, base: String) -> String {
    let count = used.entry(base.clone()).or_insert(0);
    *count += 1;
    if *count == 1 {
        base
    } else {
        format!("{base}-{}", *count)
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
mod tests {
    use super::*;
    use crate::domain::{CaptureKind, CaptureLink, CollectionKind, SyncStamp, TaskStatus};

    fn stamp() -> SyncStamp {
        SyncStamp::legacy()
    }

    fn fixture_capture() -> Capture {
        let mut capture = Capture::note("Team lunch tomorrow", "Kaiya Cafe at 12:30", stamp());
        capture.kind = CaptureKind::Voice;
        capture.summary = "Lunch with the team".to_string();
        capture.transcript = Some("hello world".to_string());
        capture.tags = vec!["food".to_string(), "team".to_string()];
        capture.links = vec![CaptureLink {
            url: "https://example.com/cafe".to_string(),
            title: "Kaiya Cafe".to_string(),
            domain: "example.com".to_string(),
        }];
        capture
    }

    fn fixture_task(capture_id: Option<EntityId>) -> Task {
        Task {
            id: EntityId::new(),
            source_id: "local".to_string(),
            title: "Book the table".to_string(),
            due_at: None,
            due_label: "tomorrow 12:30".to_string(),
            status: TaskStatus::Upcoming,
            capture_id,
            stamp: stamp(),
        }
    }

    #[test]
    fn media_hashes_dedupes_valid_refs_across_active_and_trashed() {
        let img = "a".repeat(64);
        let audio = "b".repeat(64);
        let mut first = fixture_capture();
        first.image_asset = Some(img.clone());
        first.audio_asset = Some(audio.clone());
        let mut second = fixture_capture();
        // Duplicate of the first capture's image: counted once.
        second.image_asset = Some(img.clone());
        // Malformed refs are dropped, never offered to the shell.
        second.audio_asset = Some("../escape".to_string());
        let mut trashed = fixture_capture();
        trashed.image_asset = Some("c".repeat(64));

        let backup = WorkspaceBackup {
            captures: vec![first, second],
            events: Vec::new(),
            tasks: Vec::new(),
            collections: Vec::new(),
            trashed_captures: vec![trashed],
        };

        assert_eq!(backup.media_hashes(), vec![img, audio, "c".repeat(64)],);
        let rendered = backup.files().expect("render backup files");
        assert_eq!(rendered.media_hashes.len(), 3);
    }

    #[test]
    fn sanitize_filename_slugs_titles_safely() {
        assert_eq!(sanitize_filename("Team Lunch!"), "team-lunch");
        assert_eq!(sanitize_filename("../etc/passwd"), "etc-passwd");
        assert_eq!(sanitize_filename("  --A  B-- "), "a-b");
        assert_eq!(sanitize_filename("日本語"), FALLBACK_SLUG);
        assert_eq!(sanitize_filename(""), FALLBACK_SLUG);
        assert_eq!(sanitize_filename(&"x".repeat(100)).len(), MAX_SLUG_CHARS);
    }

    #[test]
    fn capture_markdown_carries_frontmatter_transcript_links_and_tasks() {
        let capture = fixture_capture();
        let task = fixture_task(Some(capture.id.clone()));
        let md = render_capture_markdown(&capture, std::slice::from_ref(&task));
        assert!(md.starts_with("---\n"), "{md}");
        assert!(md.contains("kind: voice"), "{md}");
        assert!(md.contains("title: \"Team lunch tomorrow\""), "{md}");
        assert!(md.contains("tags: [\"food\", \"team\"]"), "{md}");
        assert!(md.contains("> Lunch with the team"), "{md}");
        assert!(md.contains("## Transcript\n\nhello world"), "{md}");
        assert!(
            md.contains("- https://example.com/cafe — Kaiya Cafe (example.com)"),
            "{md}"
        );
        assert!(
            md.contains("- [upcoming] Book the table (due: tomorrow 12:30)"),
            "{md}"
        );
    }

    #[test]
    fn capture_markdown_without_linked_tasks_says_so() {
        let capture = fixture_capture();
        let md = render_capture_markdown(&capture, &[]);
        assert!(md.contains("_No linked tasks._"), "{md}");
    }

    #[test]
    fn tasks_markdown_lists_status_due_and_capture() {
        let capture = fixture_capture();
        let task = fixture_task(Some(capture.id.clone()));
        let md = render_tasks_markdown(&[task]);
        assert!(md.starts_with("# Tasks\n\n1 exported tasks."), "{md}");
        assert!(
            md.contains(&format!(
                "- [upcoming] Book the table — due tomorrow 12:30 (capture: {})",
                capture.id
            )),
            "{md}"
        );
    }

    #[test]
    fn collections_markdown_derives_membership_from_captures() {
        let mut capture = fixture_capture();
        let collection = Collection {
            id: EntityId::new(),
            source_id: "local".to_string(),
            name: "Food".to_string(),
            kind: CollectionKind::Manual,
            rule: None,
            stamp: stamp(),
        };
        capture.collection_ids = vec![collection.id.clone()];
        let md = render_collections_markdown(
            std::slice::from_ref(&collection),
            std::slice::from_ref(&capture),
        );
        assert!(
            md.starts_with("# Collections\n\n1 exported collections."),
            "{md}"
        );
        assert!(md.contains("## Food (manual)"), "{md}");
        assert!(
            md.contains(&format!("- Team lunch tomorrow ({})", capture.id)),
            "{md}"
        );
    }

    #[test]
    fn collection_markdown_renders_heading_rule_sections_and_tasks() {
        let mut capture = fixture_capture();
        capture.created_at = Some("2026-12-20T12:30:00".to_string());
        let task = fixture_task(Some(capture.id.clone()));
        let collection = Collection {
            id: EntityId::new(),
            source_id: "local".to_string(),
            name: "Food".to_string(),
            kind: CollectionKind::Smart,
            rule: Some("tag:food".to_string()),
            stamp: stamp(),
        };
        let md = render_collection_markdown(&collection, std::slice::from_ref(&capture), &[task]);
        assert!(
            md.starts_with("# Food\n\n1 item — smart: tag:food\n\n"),
            "{md}"
        );
        assert!(md.contains("## Team lunch tomorrow"), "{md}");
        assert!(md.contains("voice · 2026-12-20T12:30:00"), "{md}");
        assert!(md.contains("> Lunch with the team"), "{md}");
        assert!(md.contains("### Transcript\n\nhello world"), "{md}");
        assert!(
            md.contains("- https://example.com/cafe — Kaiya Cafe (example.com)"),
            "{md}"
        );
        assert!(
            md.contains("- [upcoming] Book the table (due: tomorrow 12:30)"),
            "{md}"
        );
    }

    #[test]
    fn collection_markdown_empty_state_and_no_due_sentinel() {
        let collection = Collection {
            id: EntityId::new(),
            source_id: "local".to_string(),
            name: "Empty".to_string(),
            kind: CollectionKind::Manual,
            rule: None,
            stamp: stamp(),
        };
        let md = render_collection_markdown(&collection, &[], &[]);
        assert!(md.starts_with("# Empty\n\n0 items\n\n"), "{md}");
        assert!(md.contains("_No members._"), "{md}");

        let mut capture = fixture_capture();
        capture.summary = String::new();
        capture.body = String::new();
        capture.transcript = None;
        capture.links = Vec::new();
        let mut task = fixture_task(Some(capture.id.clone()));
        task.due_label = "No due date".to_string();
        let md = render_collection_markdown(
            &collection,
            std::slice::from_ref(&capture),
            std::slice::from_ref(&task),
        );
        assert!(md.contains("- [upcoming] Book the table\n"), "{md}");
        assert!(!md.contains("(due:"), "{md}");
        // A blank label renders no suffix either.
        task.due_label = "  ".to_string();
        let md = render_collection_markdown(
            &collection,
            std::slice::from_ref(&capture),
            std::slice::from_ref(&task),
        );
        assert!(!md.contains("(due:"), "{md}");
    }

    #[test]
    fn backup_files_layout_and_slug_collisions() {
        let mut first = fixture_capture();
        first.title = "Same Name".to_string();
        let mut second = fixture_capture();
        second.title = "Same Name!".to_string();
        let backup = WorkspaceBackup {
            captures: vec![first, second],
            events: Vec::new(),
            tasks: Vec::new(),
            collections: Vec::new(),
            trashed_captures: Vec::new(),
        };
        let files = backup.files().expect("render backup files");
        let paths: Vec<&str> = files.files.iter().map(|(p, _)| p.as_str()).collect();
        assert_eq!(
            paths,
            [
                BACKUP_JSON_FILENAME,
                TASKS_FILENAME,
                COLLECTIONS_FILENAME,
                "captures/same-name.md",
                "captures/same-name-2.md",
            ]
        );
        assert_eq!(files.capture_count, 2);
        assert_eq!(files.event_count, 0);
    }

    #[test]
    fn backup_json_round_trips_through_snapshot_envelope() {
        let backup = WorkspaceBackup {
            captures: vec![fixture_capture()],
            events: Vec::new(),
            tasks: vec![fixture_task(None)],
            collections: Vec::new(),
            trashed_captures: Vec::new(),
        };
        let json = backup.to_json().expect("serialize backup");
        assert!(json.contains("\"version\": 1"), "{json}");
        let restored = BackupSnapshot::from_json(&json).expect("parse backup");
        assert_eq!(restored.version, BACKUP_SNAPSHOT_VERSION);
        assert_eq!(restored.data, backup);
    }

    #[test]
    fn desktop_workspace_snapshot_parses_and_normalizes() {
        let hash = "9fe7d1add97cbf8fddb4c58585678837ec17e45c965e3f2a16d7b9dccc51f097";
        let desktop_json = format!(
            r#"{{
              "version": 1,
              "data": {{
                "captures": [
                  {{
                    "id": "3fa14600-341d-40c6-8908-a66c0cffcc21",
                    "kind": "Note",
                    "title": "Pay electricity bill",
                    "summary": "Pay bill by tomorrow",
                    "body": "Pay electricity bill by tomorrow 5pm",
                    "audio_duration": null,
                    "image_caption": null,
                    "image_asset": null,
                    "audio_path": null,
                    "transcript": null,
                    "ai_status": "completed",
                    "ai_discarded_image": false,
                    "tags": ["bills"],
                    "links": [],
                    "collection_ids": [],
                    "related_ids": [],
                    "created_label": "just now",
                    "created_at": "2026-12-26T13:06:53",
                    "deleted_at": null
                  }},
                  {{
                    "id": "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee",
                    "kind": "Screenshot",
                    "title": "Coffee receipt",
                    "summary": "Total $14.25",
                    "body": "Save receipt",
                    "image_caption": "Receipt",
                    "image_asset": "/tmp/essencia-qa/blobs/{hash}",
                    "audio_path": "/tmp/essencia-qa/blobs/{hash}",
                    "ai_status": "completed",
                    "ai_discarded_image": false,
                    "tags": ["coffee"],
                    "links": [],
                    "collection_ids": ["ee96c0b6-a48e-4752-b02d-78125a9c988e"],
                    "deleted_at": "2026-12-26T13:10:00"
                  }}
                ],
                "events": [],
                "tasks": [
                  {{
                    "id": "13e15239-702d-40a4-bcbc-3eb01b7f6fd8",
                    "title": "Pay electricity bill",
                    "due_label": "Tomorrow 17:00",
                    "status": "Upcoming",
                    "capture_id": "3fa14600-341d-40c6-8908-a66c0cffcc21",
                    "priority": null,
                    "updated_at": null,
                    "due_at": "2026-12-27T17:00:00"
                  }}
                ],
                "collections": [
                  {{
                    "id": "ee96c0b6-a48e-4752-b02d-78125a9c988e",
                    "name": "December Finance",
                    "smart": false,
                    "rule": null,
                    "capture_ids": [
                      "3fa14600-341d-40c6-8908-a66c0cffcc21",
                      "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee"
                    ]
                  }},
                  {{
                    "id": "00000000-0000-7000-8000-000000000001",
                    "name": "Auto",
                    "smart": true,
                    "rule": "tag:coffee",
                    "capture_ids": []
                  }}
                ],
                "clipboard": null,
                "trashed_captures": [
                  {{
                    "id": "00000000-0000-7000-8000-000000000002",
                    "kind": "Voice",
                    "title": "Old memo",
                    "body": "",
                    "audio_path": "/tmp/essencia-qa/blobs/{hash}",
                    "created_at": "2026-12-25T10:00:00",
                    "deleted_at": null
                  }}
                ],
                "preferences": {{ "theme": "light" }}
              }}
            }}"#
        );

        let parsed = BackupSnapshot::from_json(&desktop_json).expect("parse desktop backup");
        parsed.data.validate_ids().expect("valid ids");
        assert_eq!(parsed.version, BACKUP_SNAPSHOT_VERSION);
        assert_eq!(parsed.data.captures.len(), 2);
        assert_eq!(parsed.data.captures[0].kind, CaptureKind::Note);
        assert_eq!(parsed.data.captures[0].source_id, "local");
        assert_eq!(parsed.data.captures[0].stamp, SyncStamp::legacy());
        assert_eq!(parsed.data.captures[0].ai_stamp, AiStamp::legacy());
        assert_eq!(
            parsed.data.captures[0].collection_ids,
            vec![EntityId::parse("ee96c0b6-a48e-4752-b02d-78125a9c988e").unwrap()]
        );
        assert_eq!(parsed.data.captures[1].kind, CaptureKind::Screenshot);
        assert_eq!(parsed.data.captures[1].image_asset.as_deref(), Some(hash));
        assert_eq!(parsed.data.captures[1].audio_asset.as_deref(), Some(hash));
        assert_eq!(
            parsed.data.captures[1].trashed_at.as_deref(),
            Some("2026-12-26T13:10:00")
        );
        assert_eq!(parsed.data.captures[1].collection_ids.len(), 1);
        assert_eq!(parsed.data.captures[1].audio_path, None);
        assert_eq!(parsed.data.trashed_captures.len(), 1);
        assert_eq!(parsed.data.trashed_captures[0].kind, CaptureKind::Voice);
        assert_eq!(
            parsed.data.trashed_captures[0].audio_asset.as_deref(),
            Some(hash)
        );
        assert_eq!(parsed.data.trashed_captures[0].audio_path, None);
        assert_eq!(
            parsed.data.trashed_captures[0].trashed_at.as_deref(),
            Some("2026-12-25T10:00:00")
        );
        assert_eq!(parsed.data.tasks[0].status, TaskStatus::Upcoming);
        assert_eq!(parsed.data.collections[0].kind, CollectionKind::Manual);
        assert_eq!(parsed.data.collections[1].kind, CollectionKind::Smart);
        assert_eq!(parsed.data.media_hashes(), vec![hash.to_string()]);
    }

    #[cfg(feature = "store")]
    #[test]
    fn desktop_snapshot_imports_idempotently_through_engine() {
        let mut db = crate::store::Database::open_in_memory().expect("open memory db");
        let device = crate::ids::DeviceId::parse("0123456789abcdef").unwrap();
        let vault = crate::crypto::VaultKey::from_bytes([7u8; 32]);
        let mut engine =
            crate::engine::SyncEngine::load(&mut db, device, vault).expect("load engine");
        let hash = "9fe7d1add97cbf8fddb4c58585678837ec17e45c965e3f2a16d7b9dccc51f097";
        let json = format!(
            r#"{{
              "version": 1,
              "data": {{
                "captures": [{{
                  "id": "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee",
                  "kind": "Screenshot",
                  "title": "Receipt",
                  "summary": "Total $14.25",
                  "body": "Coffee",
                  "image_asset": "/tmp/host/blobs/{hash}",
                  "ai_status": "completed",
                  "tags": ["coffee"],
                  "collection_ids": ["ee96c0b6-a48e-4752-b02d-78125a9c988e"],
                  "deleted_at": null
                }}],
                "events": [],
                "tasks": [{{
                  "id": "13e15239-702d-40a4-bcbc-3eb01b7f6fd8",
                  "title": "Pay bill",
                  "due_label": "Tomorrow 17:00",
                  "status": "Upcoming",
                  "capture_id": "9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee",
                  "due_at": "2026-12-27T17:00:00"
                }}],
                "collections": [{{
                  "id": "ee96c0b6-a48e-4752-b02d-78125a9c988e",
                  "name": "December Finance",
                  "smart": false,
                  "rule": null,
                  "capture_ids": ["9cebfe41-1a82-41a1-aa2b-c9a9b358d8ee"]
                }}],
                "trashed_captures": []
              }}
            }}"#
        );
        let snapshot = BackupSnapshot::from_json(&json).expect("parse desktop json");
        snapshot.data.validate_ids().expect("valid ids");
        let first = engine
            .import_backup(&mut db, &snapshot)
            .expect("first import");
        assert_eq!(first.captures, 1);
        assert_eq!(first.tasks, 1);
        assert_eq!(first.collections, 1);
        let second = engine
            .import_backup(&mut db, &snapshot)
            .expect("second import");
        assert_eq!(second.captures, 0);
        assert_eq!(second.tasks, 0);
        assert_eq!(second.collections, 0);
    }

    #[test]
    fn desktop_snapshot_rejects_invalid_json_and_unknown_enum() {
        assert!(BackupSnapshot::from_json(r#"{"foo":"bar"}"#).is_err());
        assert!(BackupSnapshot::from_json(r#"{"version":1,"data":{}}"#).is_err());
        let bad_kind = r#"{"version":1,"data":{"captures":[{"id":"3fa14600-341d-40c6-8908-a66c0cffcc21","kind":"Hologram"}]}}"#;
        assert!(BackupSnapshot::from_json(bad_kind).is_err());
        let bad_status = r#"{"version":1,"data":{"captures":[],"tasks":[{"id":"13e15239-702d-40a4-bcbc-3eb01b7f6fd8","title":"X","status":"Someday"}]}}"#;
        assert!(BackupSnapshot::from_json(bad_status).is_err());
    }
}
