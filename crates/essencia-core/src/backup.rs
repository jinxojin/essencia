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

use crate::domain::{Capture, CaptureLink, Collection, CollectionKind, SpaceEvent, Task};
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

    /// Parse a snapshot produced by [`Self::to_json`].
    pub fn from_json(json: &str) -> Result<Self, serde_json::Error> {
        serde_json::from_str(json)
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
}
