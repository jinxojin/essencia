//! Mutable operations + scope enforcement (ADR-0106).
//!
//! The ten mutation ops both surfaces share — `create/update/trash/
//! restore_capture`, `create/update/delete_task`,
//! `create/rename/delete_collection` — run through [`LocalApiService`]
//! exactly like the read ops: validated up front, committed inside one
//! [`essence_core::workspace::Workspace::with`] call on a blocking
//! thread, and surfaced as clean DTOs (never sync internals).
//!
//! Two invariants hold here:
//!
//! * **Scope first.** Every op checks its opt-in scope
//!   ([`crate::scopes::Scope`]) before anything else and returns
//!   [`ApiError::ScopeDisabled`] (REST `403`, MCP `isError: true`
//!   `scope_disabled`) when it is off.
//! * **Observer after the lock.** [`MutationObserver::on_mutation`]
//!   fires strictly after `Workspace::with` has returned (mutex
//!   released), only when the closure committed a write — never on
//!   validation errors, scope denials, or idempotent no-ops. Zero
//!   deadlock risk.

use std::sync::Arc;

use serde::Deserialize;
use tokio::task;

use essencia_core::domain::{
    Capture, CaptureKind, CaptureLink, Collection, CollectionKind, SyncStamp, Task, TaskStatus,
};
use essencia_core::engine::SyncEngine;
use essencia_core::ids::EntityId;
use essencia_core::store::Database;

use crate::dto::{ApiError, CaptureDetailDto, CollectionDto, DeletedDto, TaskDto, TrashResultDto};
use crate::query::LocalApiService;
use crate::scopes::Scope;

/// Which entity family a committed mutation touched (drives the
/// Android shell's debounced refresh: capture -> notes + tasks +
/// collections, task -> tasks, collection -> collections + notes).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MutationKind {
    /// A capture was created, updated, restored, or trashed.
    Capture,
    /// A task was created, updated, or deleted.
    Task,
    /// A collection was created, renamed, or deleted.
    Collection,
}

/// Notified once per **committed** mutation, strictly after the
/// workspace lock is released. Implementations must be thread-safe and
/// must never block (the local API runs them on its tokio runtime).
pub trait MutationObserver: Send + Sync {
    /// One mutation committed (validation/scope failures never fire).
    fn on_mutation(&self, kind: MutationKind);
}

/// PATCH field tri-state: JSON `null` clears the field, an omitted key
/// preserves the stored value, any other value overwrites it.
#[derive(Debug, Default)]
pub enum PatchField<T> {
    /// Key absent from the request: preserve.
    #[default]
    Absent,
    /// JSON `null`: clear to the field's empty/default value.
    Clear,
    /// A concrete value: overwrite.
    Set(T),
}

impl<'de, T> Deserialize<'de> for PatchField<T>
where
    T: Deserialize<'de>,
{
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        struct PatchVisitor<T> {
            marker: std::marker::PhantomData<T>,
        }
        impl<'de, T> serde::de::Visitor<'de> for PatchVisitor<T>
        where
            T: Deserialize<'de>,
        {
            type Value = PatchField<T>;

            fn expecting(&self, formatter: &mut std::fmt::Formatter) -> std::fmt::Result {
                formatter.write_str("a value or null")
            }

            // JSON `null` arrives as "none" through `deserialize_option`.
            fn visit_none<E>(self) -> Result<Self::Value, E>
            where
                E: serde::de::Error,
            {
                Ok(PatchField::Clear)
            }

            fn visit_some<D>(self, deserializer: D) -> Result<Self::Value, D::Error>
            where
                D: serde::Deserializer<'de>,
            {
                Ok(PatchField::Set(T::deserialize(deserializer)?))
            }
        }
        deserializer.deserialize_option(PatchVisitor {
            marker: std::marker::PhantomData,
        })
    }
}

/// One link in a `links` argument (`url` required; `title`/`domain`
/// optional — `domain` defaults to the URL's host).
#[derive(Debug, Deserialize)]
pub struct LinkInput {
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub domain: String,
}

/// `create_capture` / `POST /v1/captures` input.
#[derive(Debug, Deserialize)]
pub struct CreateCaptureInput {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default)]
    pub kind: Option<String>,
    #[serde(default)]
    pub tags: Option<Vec<String>>,
    #[serde(default)]
    pub links: Option<Vec<LinkInput>>,
    #[serde(default)]
    pub collection_ids: Option<Vec<String>>,
    #[serde(default)]
    pub created_at: Option<String>,
}

/// `create_task` / `POST /v1/tasks` input.
#[derive(Debug, Deserialize)]
pub struct CreateTaskInput {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub capture_id: Option<String>,
    #[serde(default)]
    pub due_label: Option<String>,
    #[serde(default)]
    pub due_at: Option<String>,
    #[serde(default)]
    pub status: Option<String>,
}

/// `update_capture` / `PATCH /v1/captures/{id}` input: at least one
/// field must be present (`Set` or `Clear`). AI fields and blobs are
/// never touched.
#[derive(Debug, Deserialize)]
pub struct UpdateCaptureInput {
    #[serde(default)]
    pub title: PatchField<String>,
    #[serde(default)]
    pub body: PatchField<String>,
    #[serde(default)]
    pub tags: PatchField<Vec<String>>,
    #[serde(default)]
    pub links: PatchField<Vec<LinkInput>>,
    #[serde(default)]
    pub collection_ids: PatchField<Vec<String>>,
}

/// `update_task` / `PATCH /v1/tasks/{id}` input: at least one field
/// must be present. JSON `null` clears `due_label`/`due_at`; `title`
/// and `status` cannot be cleared.
#[derive(Debug, Deserialize)]
pub struct UpdateTaskInput {
    #[serde(default)]
    pub title: PatchField<String>,
    #[serde(default)]
    pub status: PatchField<String>,
    #[serde(default)]
    pub due_label: PatchField<String>,
    #[serde(default)]
    pub due_at: PatchField<String>,
}

// Input bounds (ADR-0106): everything a remote client can push into
// the vault is capped before the engine ever sees it. `pub(crate)`
// so the MCP schema catalog (`mcp_schema.rs`) advertises the exact
// same caps as `maxLength`/`maxItems` instead of drifting copies.
pub(crate) const MAX_TITLE_CHARS: usize = 500;
pub(crate) const MAX_BODY_BYTES: usize = 64 * 1024;
const MAX_DERIVED_TITLE_CHARS: usize = 80;
pub(crate) const MAX_TAGS: usize = 32;
pub(crate) const MAX_TAG_CHARS: usize = 64;
pub(crate) const MAX_LINKS: usize = 32;
pub(crate) const MAX_LINK_URL_CHARS: usize = 2048;
pub(crate) const MAX_LINK_TITLE_CHARS: usize = 500;
pub(crate) const MAX_LINK_DOMAIN_CHARS: usize = 253;
pub(crate) const MAX_COLLECTION_IDS: usize = 32;
pub(crate) const MAX_COLLECTION_NAME_CHARS: usize = 120;
pub(crate) const MAX_DUE_LABEL_CHARS: usize = 120;
/// `YYYY-MM-DDTHH:MM:SS` floating-local stamps are exactly this long.
pub(crate) const TIMESTAMP_CHARS: usize = 19;

/// Strict `YYYY-MM-DDTHH:MM:SS` check (floating-local stamps, the
/// same format the engine writes for `trashed_at`): exact length plus
/// a real calendar parse, so impossible dates like `2026-02-31` are
/// rejected (the old hand-rolled range check accepted them).
pub(crate) fn is_valid_timestamp(raw: &str) -> bool {
    raw.len() == TIMESTAMP_CHARS
        && chrono::NaiveDateTime::parse_from_str(raw, "%Y-%m-%dT%H:%M:%S").is_ok()
}

/// The server's floating-local wall clock in the engine's `trashed_at`
/// format (`chrono::Local`, the same clock `SyncEngine::trash_capture`
/// stamps with).
fn local_now() -> String {
    chrono::Local::now()
        .naive_local()
        .format("%Y-%m-%dT%H:%M:%S")
        .to_string()
}

/// Trim to at most `max` characters (char-boundary safe).
fn truncate_chars(raw: &str, max: usize) -> String {
    raw.chars().take(max).collect()
}

/// Trimmed, lowercased, deduped tags; each must be <= 64 chars
/// (overlong input is rejected, never silently truncated), the
/// deduped list capped at 32 (cap applies after dedupe, mirroring
/// `essence_core::domain::normalize_tags`).
fn normalize_tags(raw: &[String]) -> Result<Vec<String>, ApiError> {
    let mut seen: Vec<String> = Vec::new();
    for tag in raw {
        let trimmed = tag.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.chars().count() > MAX_TAG_CHARS {
            return Err(ApiError::BadRequest("tag_too_long"));
        }
        let tag = trimmed.to_lowercase();
        if tag.chars().count() > MAX_TAG_CHARS {
            return Err(ApiError::BadRequest("tag_too_long"));
        }
        if !seen.contains(&tag) {
            seen.push(tag);
        }
    }
    if seen.len() > MAX_TAGS {
        return Err(ApiError::BadRequest("too_many_tags"));
    }
    Ok(seen)
}

/// Naive host extraction for the link display domain
/// (`scheme://host`, up to the first `/`).
fn link_host(url: &str) -> String {
    let without_scheme = url
        .strip_prefix("https://")
        .or_else(|| url.strip_prefix("http://"))
        .unwrap_or(url);
    without_scheme
        .split('/')
        .next()
        .unwrap_or(without_scheme)
        .to_string()
}

/// Links validated and bounded: non-empty trimmed URLs <= 2048 chars,
/// titles <= 500 chars, domains <= 253 chars, at most 32 links; empty
/// titles/domains are trimmed, an empty domain defaults to the URL
/// host (also checked against the same domain bound).
fn normalize_links(raw: &[LinkInput]) -> Result<Vec<CaptureLink>, ApiError> {
    if raw.len() > MAX_LINKS {
        return Err(ApiError::BadRequest("too_many_links"));
    }
    let mut links = Vec::with_capacity(raw.len());
    for link in raw {
        let url = link.url.trim();
        if url.is_empty() || url.chars().count() > MAX_LINK_URL_CHARS {
            return Err(ApiError::BadRequest("bad_link"));
        }
        let title = link.title.trim();
        if title.chars().count() > MAX_LINK_TITLE_CHARS {
            return Err(ApiError::BadRequest("link_title_too_long"));
        }
        let provided_domain = link.domain.trim();
        let domain = if provided_domain.is_empty() {
            link_host(url)
        } else {
            provided_domain.to_string()
        };
        if domain.chars().count() > MAX_LINK_DOMAIN_CHARS {
            return Err(ApiError::BadRequest("link_domain_too_long"));
        }
        links.push(CaptureLink {
            url: url.to_string(),
            title: title.to_string(),
            domain,
        });
    }
    Ok(links)
}

/// Collection ids: canonical entity ids, deduped, capped at 32. The
/// live-membership check runs inside the workspace lock.
fn checked_collection_ids(raw: &[String]) -> Result<Vec<EntityId>, ApiError> {
    if raw.len() > MAX_COLLECTION_IDS {
        return Err(ApiError::BadRequest("too_many_collections"));
    }
    let mut ids: Vec<EntityId> = Vec::new();
    for entry in raw {
        let id =
            EntityId::parse(entry.trim()).map_err(|_| ApiError::BadRequest("bad_collection_id"))?;
        if !ids.contains(&id) {
            ids.push(id);
        }
    }
    Ok(ids)
}

/// A required, trimmed, non-blank title <= 500 chars.
fn checked_title(raw: &str) -> Result<String, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(ApiError::BadRequest("title_required"));
    }
    if trimmed.chars().count() > MAX_TITLE_CHARS {
        return Err(ApiError::BadRequest("title_too_long"));
    }
    Ok(trimmed.to_string())
}

/// Title resolution for `create_capture`: an explicit title wins;
/// otherwise the body's first **non-empty** line (capped at 80 chars,
/// matching `essence_inference::pipeline::fallback_title`) becomes it;
/// with neither, `title_required`.
fn resolve_title(title: Option<&str>, body: &str) -> Result<String, ApiError> {
    if let Some(raw) = title {
        return checked_title(raw);
    }
    let first_line = body.lines().map(str::trim).find(|line| !line.is_empty());
    match first_line {
        Some(line) => Ok(truncate_chars(line, MAX_DERIVED_TITLE_CHARS)),
        None => Err(ApiError::BadRequest("title_required")),
    }
}

/// A required, trimmed, non-blank collection name <= 120 chars.
fn checked_name(raw: &str) -> Result<String, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(ApiError::BadRequest("name_required"));
    }
    if trimmed.chars().count() > MAX_COLLECTION_NAME_CHARS {
        return Err(ApiError::BadRequest("name_too_long"));
    }
    Ok(trimmed.to_string())
}

/// Optional trimmed due label <= 120 chars; empty is allowed and
/// means "no label".
fn checked_due_label(raw: &str) -> Result<String, ApiError> {
    let trimmed = raw.trim();
    if trimmed.chars().count() > MAX_DUE_LABEL_CHARS {
        return Err(ApiError::BadRequest("due_label_too_long"));
    }
    Ok(trimmed.to_string())
}

/// Task status: `upcoming`/`pending` -> Upcoming, `completed`/`done`
/// -> Completed, absent defaults to Upcoming; anything else —
/// including an explicit empty/blank string, which must not silently
/// flip a completed task back to Upcoming on update — is 400.
fn normalize_status(raw: Option<&str>) -> Result<TaskStatus, ApiError> {
    match raw.map(str::trim) {
        None => Ok(TaskStatus::Upcoming),
        Some("upcoming") | Some("pending") => Ok(TaskStatus::Upcoming),
        Some("completed") | Some("done") => Ok(TaskStatus::Completed),
        Some(_) => Err(ApiError::BadRequest("bad_status")),
    }
}

impl LocalApiService {
    /// Scope gate: `Err(ScopeDisabled)` when the op's opt-in scope is
    /// off. Always the first thing every mutation checks.
    fn require(&self, scope: Scope) -> Result<(), ApiError> {
        if self.scopes.allows(scope) {
            Ok(())
        } else {
            Err(ApiError::ScopeDisabled(scope.as_str()))
        }
    }

    /// Runs one mutation inside the workspace lock and fires the
    /// observer strictly **after** the lock is released — only when
    /// the closure committed a write (`true`), never on validation,
    /// scope, or engine errors. The closure returns `(result,
    /// committed)`.
    async fn run_mutation<T, F>(&self, kind: MutationKind, f: F) -> Result<T, ApiError>
    where
        T: Send + 'static,
        F: FnOnce(&mut Database, &mut SyncEngine) -> Result<(T, bool), ApiError> + Send + 'static,
    {
        let workspace = Arc::clone(&self.workspace);
        let outcome = task::spawn_blocking(move || {
            // Two error layers: the workspace mutex join and the
            // closure's own `ApiError`. Both surface as opaque `500`s
            // except the closure's scope/validation errors, which pass
            // through unchanged.
            match workspace.with(|db, engine| f(db, engine)) {
                Ok(inner) => inner,
                Err(_) => Err(ApiError::Internal),
            }
        })
        .await
        .map_err(|_| ApiError::Internal)?;
        let (value, committed) = outcome?;
        if committed && let Some(observer) = &self.observer {
            observer.on_mutation(kind);
        }
        Ok(value)
    }

    /// `create_capture` / `POST /v1/captures` (write): a `note` or
    /// `web` capture. Engine: [`SyncEngine::save_capture`].
    pub async fn create_capture(
        &self,
        input: CreateCaptureInput,
    ) -> Result<CaptureDetailDto, ApiError> {
        self.require(Scope::Write)?;
        let body = input.body.unwrap_or_default();
        if body.len() > MAX_BODY_BYTES {
            return Err(ApiError::BadRequest("body_too_large"));
        }
        let title = resolve_title(input.title.as_deref(), &body)?;
        let kind = match input.kind.as_deref().map(str::trim) {
            None | Some("") => CaptureKind::Note,
            Some("note") => CaptureKind::Note,
            Some("web") => CaptureKind::Web,
            Some(_) => return Err(ApiError::BadRequest("bad_kind")),
        };
        let tags = match input.tags {
            Some(raw) => normalize_tags(&raw)?,
            None => Vec::new(),
        };
        let links = match input.links {
            Some(raw) => normalize_links(&raw)?,
            None => Vec::new(),
        };
        let collection_ids = match input.collection_ids {
            Some(raw) => checked_collection_ids(&raw)?,
            None => Vec::new(),
        };
        let created_at = match input.created_at.as_deref() {
            None => local_now(),
            Some(raw) if is_valid_timestamp(raw) => raw.to_string(),
            Some(_) => return Err(ApiError::BadRequest("bad_created_at")),
        };
        self.run_mutation(MutationKind::Capture, move |db, engine| {
            let mut capture = Capture::note(title, body, SyncStamp::legacy());
            capture.kind = kind;
            capture.created_at = Some(created_at);
            capture.tags = tags;
            capture.links = links;
            for id in &collection_ids {
                if db.collection(id).map_err(|_| ApiError::Internal)?.is_none() {
                    return Err(ApiError::BadRequest("bad_collection_id"));
                }
                capture.collection_ids.push(id.clone());
            }
            engine
                .save_capture(db, &mut capture)
                .map_err(|_| ApiError::Internal)?;
            let tasks = db
                .tasks_for_capture(&capture.id.to_string())
                .map_err(|_| ApiError::Internal)?;
            Ok((CaptureDetailDto::from_capture(&capture, tasks), true))
        })
        .await
    }

    /// `create_task` / `POST /v1/tasks` (write). Engine:
    /// [`SyncEngine::save_task`].
    pub async fn create_task(&self, input: CreateTaskInput) -> Result<TaskDto, ApiError> {
        self.require(Scope::Write)?;
        let title = checked_title(input.title.as_deref().unwrap_or(""))?;
        let status = normalize_status(input.status.as_deref())?;
        let due_label = match input.due_label {
            Some(raw) => Some(checked_due_label(&raw)?),
            None => None,
        };
        let due_at = match input.due_at.as_deref() {
            None => None,
            Some(raw) if is_valid_timestamp(raw) => Some(raw.to_string()),
            Some(_) => return Err(ApiError::BadRequest("bad_due_at")),
        };
        let capture_id = match input.capture_id.as_deref() {
            None => None,
            Some(raw) => Some(
                EntityId::parse(raw.trim()).map_err(|_| ApiError::BadRequest("bad_capture_id"))?,
            ),
        };
        self.run_mutation(MutationKind::Task, move |db, engine| {
            if let Some(capture_id) = &capture_id
                && db
                    .capture(capture_id)
                    .map_err(|_| ApiError::Internal)?
                    .filter(|capture| capture.trashed_at.is_none())
                    .is_none()
            {
                return Err(ApiError::BadRequest("unknown_capture"));
            }
            let mut task = Task {
                id: EntityId::new(),
                source_id: "local".to_string(),
                title,
                due_at,
                due_label: due_label.unwrap_or_default(),
                status,
                capture_id,
                stamp: SyncStamp::legacy(),
            };
            engine
                .save_task(db, &mut task)
                .map_err(|_| ApiError::Internal)?;
            Ok((TaskDto::from_task(&task), true))
        })
        .await
    }

    /// `create_collection` / `POST /v1/collections` (write): always a
    /// manual collection. Engine: [`SyncEngine::save_collection`].
    pub async fn create_collection(&self, name: &str) -> Result<CollectionDto, ApiError> {
        self.require(Scope::Write)?;
        let name = checked_name(name)?;
        self.run_mutation(MutationKind::Collection, move |db, engine| {
            let mut collection = Collection {
                id: EntityId::new(),
                source_id: "local".to_string(),
                name,
                kind: CollectionKind::Manual,
                rule: None,
                stamp: SyncStamp::legacy(),
            };
            engine
                .save_collection(db, &mut collection)
                .map_err(|_| ApiError::Internal)?;
            Ok((CollectionDto::from_collection(&collection), true))
        })
        .await
    }

    /// `update_capture` / `PATCH /v1/captures/{id}` (update): at least
    /// one of title/body/tags/links/collection_ids. AI fields and blobs
    /// are preserved (the stored row is the base; the engine's
    /// dual-stamp guard is the backstop). Engine:
    /// [`SyncEngine::save_capture`].
    pub async fn update_capture(
        &self,
        id: &str,
        input: UpdateCaptureInput,
    ) -> Result<CaptureDetailDto, ApiError> {
        self.require(Scope::Update)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        let title = match input.title {
            PatchField::Set(raw) => Some(checked_title(&raw)?),
            PatchField::Clear => return Err(ApiError::BadRequest("title_required")),
            PatchField::Absent => None,
        };
        let body = match input.body {
            PatchField::Set(raw) => {
                if raw.len() > MAX_BODY_BYTES {
                    return Err(ApiError::BadRequest("body_too_large"));
                }
                Some(raw)
            }
            PatchField::Clear => Some(String::new()),
            PatchField::Absent => None,
        };
        let tags = match input.tags {
            PatchField::Set(raw) => Some(normalize_tags(&raw)?),
            PatchField::Clear => Some(Vec::new()),
            PatchField::Absent => None,
        };
        let links = match input.links {
            PatchField::Set(raw) => Some(normalize_links(&raw)?),
            PatchField::Clear => Some(Vec::new()),
            PatchField::Absent => None,
        };
        let collection_ids = match input.collection_ids {
            PatchField::Set(raw) => Some(checked_collection_ids(&raw)?),
            PatchField::Clear => Some(Vec::new()),
            PatchField::Absent => None,
        };
        if title.is_none()
            && body.is_none()
            && tags.is_none()
            && links.is_none()
            && collection_ids.is_none()
        {
            return Err(ApiError::BadRequest("no_fields"));
        }
        self.run_mutation(MutationKind::Capture, move |db, engine| {
            let mut capture = db
                .capture(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            // Trash and tombstones are not patchable: 404, same as reads.
            if capture.trashed_at.is_some() {
                return Err(ApiError::NotFound);
            }
            if let Some(title) = title {
                capture.title = title;
            }
            if let Some(body) = body {
                capture.body = body;
            }
            if let Some(tags) = tags {
                capture.tags = tags;
            }
            if let Some(links) = links {
                capture.links = links;
            }
            if let Some(ids) = collection_ids {
                // Replace, never append: every id is validated into a
                // fresh list (`checked_collection_ids` already deduped,
                // order-preserving) and assigned wholesale, so an empty
                // or null patch clears the memberships.
                let mut validated: Vec<EntityId> = Vec::with_capacity(ids.len());
                for id in ids {
                    if db
                        .collection(&id)
                        .map_err(|_| ApiError::Internal)?
                        .is_none()
                    {
                        return Err(ApiError::BadRequest("bad_collection_id"));
                    }
                    validated.push(id);
                }
                capture.collection_ids = validated;
            }
            engine
                .save_capture(db, &mut capture)
                .map_err(|_| ApiError::Internal)?;
            let tasks = db
                .tasks_for_capture(&capture.id.to_string())
                .map_err(|_| ApiError::Internal)?;
            Ok((CaptureDetailDto::from_capture(&capture, tasks), true))
        })
        .await
    }

    /// `update_task` / `PATCH /v1/tasks/{id}` (update): at least one of
    /// title/status/due_label/due_at; JSON `null` clears due_label/due_at.
    /// Engine: [`SyncEngine::save_task`].
    pub async fn update_task(&self, id: &str, input: UpdateTaskInput) -> Result<TaskDto, ApiError> {
        self.require(Scope::Update)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        let title = match input.title {
            PatchField::Set(raw) => Some(checked_title(&raw)?),
            PatchField::Clear => return Err(ApiError::BadRequest("title_required")),
            PatchField::Absent => None,
        };
        let status = match input.status {
            PatchField::Set(raw) => Some(normalize_status(Some(&raw))?),
            PatchField::Clear => return Err(ApiError::BadRequest("bad_status")),
            PatchField::Absent => None,
        };
        let due_label = match input.due_label {
            PatchField::Set(raw) => Some(checked_due_label(&raw)?),
            PatchField::Clear => Some(String::new()),
            PatchField::Absent => None,
        };
        // Option-in-Option: None = absent, Some(None) = clear,
        // Some(Some(value)) = set.
        let due_at = match input.due_at {
            PatchField::Set(raw) if is_valid_timestamp(&raw) => Some(Some(raw)),
            PatchField::Set(_) => return Err(ApiError::BadRequest("bad_due_at")),
            PatchField::Clear => Some(None),
            PatchField::Absent => None,
        };
        if title.is_none() && status.is_none() && due_label.is_none() && due_at.is_none() {
            return Err(ApiError::BadRequest("no_fields"));
        }
        self.run_mutation(MutationKind::Task, move |db, engine| {
            let mut task = db
                .task(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            if let Some(title) = title {
                task.title = title;
            }
            if let Some(status) = status {
                task.status = status;
            }
            if let Some(due_label) = due_label {
                task.due_label = due_label;
            }
            if let Some(due_at) = due_at {
                task.due_at = due_at;
            }
            engine
                .save_task(db, &mut task)
                .map_err(|_| ApiError::Internal)?;
            Ok((TaskDto::from_task(&task), true))
        })
        .await
    }

    /// `rename_collection` / `PATCH /v1/collections/{id}` (update).
    /// Engine: [`SyncEngine::save_collection`].
    pub async fn rename_collection(&self, id: &str, name: &str) -> Result<CollectionDto, ApiError> {
        self.require(Scope::Update)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        let name = checked_name(name)?;
        self.run_mutation(MutationKind::Collection, move |db, engine| {
            let mut collection = db
                .collection(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            collection.name = name;
            engine
                .save_collection(db, &mut collection)
                .map_err(|_| ApiError::Internal)?;
            Ok((CollectionDto::from_collection(&collection), true))
        })
        .await
    }

    /// `restore_capture` / `POST /v1/captures/{id}/restore` (update):
    /// idempotent when the capture is already active (no write, no
    /// observer event). Engine: [`SyncEngine::restore_capture`].
    pub async fn restore_capture(&self, id: &str) -> Result<CaptureDetailDto, ApiError> {
        self.require(Scope::Update)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        self.run_mutation(MutationKind::Capture, move |db, engine| {
            let mut capture = db
                .capture(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            if capture.trashed_at.is_none() {
                // Idempotent: already active — no write, no observer.
                let tasks = db
                    .tasks_for_capture(&capture.id.to_string())
                    .map_err(|_| ApiError::Internal)?;
                return Ok((CaptureDetailDto::from_capture(&capture, tasks), false));
            }
            engine
                .restore_capture(db, &mut capture)
                .map_err(|_| ApiError::Internal)?;
            let tasks = db
                .tasks_for_capture(&capture.id.to_string())
                .map_err(|_| ApiError::Internal)?;
            Ok((CaptureDetailDto::from_capture(&capture, tasks), true))
        })
        .await
    }

    /// `trash_capture` / `DELETE /v1/captures/{id}` (delete): soft
    /// delete only — idempotent when already trashed (reports the
    /// existing stamp, no write, no observer event). Engine:
    /// [`SyncEngine::trash_capture`].
    pub async fn trash_capture(&self, id: &str) -> Result<TrashResultDto, ApiError> {
        self.require(Scope::Delete)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        self.run_mutation(MutationKind::Capture, move |db, engine| {
            let mut capture = db
                .capture(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            if capture.trashed_at.is_some() {
                return Ok((
                    TrashResultDto {
                        id: capture.id.to_string(),
                        trashed: true,
                        trashed_at: capture.trashed_at.clone(),
                    },
                    false,
                ));
            }
            engine
                .trash_capture(db, &mut capture)
                .map_err(|_| ApiError::Internal)?;
            Ok((
                TrashResultDto {
                    id: capture.id.to_string(),
                    trashed: true,
                    trashed_at: capture.trashed_at.clone(),
                },
                true,
            ))
        })
        .await
    }

    /// `delete_task` / `DELETE /v1/tasks/{id}` (delete): tombstone via
    /// the engine, never a hard delete. Engine:
    /// [`SyncEngine::delete_task`].
    pub async fn delete_task(&self, id: &str) -> Result<DeletedDto, ApiError> {
        self.require(Scope::Delete)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        self.run_mutation(MutationKind::Task, move |db, engine| {
            let mut task = db
                .task(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            engine
                .delete_task(db, &mut task)
                .map_err(|_| ApiError::Internal)?;
            Ok((
                DeletedDto {
                    id: task.id.to_string(),
                    deleted: true,
                },
                true,
            ))
        })
        .await
    }

    /// `delete_collection` / `DELETE /v1/collections/{id}` (delete):
    /// tombstone via the engine; smart collections are refused (400
    /// `cannot_delete_smart_collection` — their membership is derived,
    /// never deleted). Engine: [`SyncEngine::save_collection`] with
    /// `stamp.deleted = true`.
    pub async fn delete_collection(&self, id: &str) -> Result<DeletedDto, ApiError> {
        self.require(Scope::Delete)?;
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        self.run_mutation(MutationKind::Collection, move |db, engine| {
            let mut collection = db
                .collection(&entity)
                .map_err(|_| ApiError::Internal)?
                .ok_or(ApiError::NotFound)?;
            if collection.kind == CollectionKind::Smart {
                return Err(ApiError::BadRequest("cannot_delete_smart_collection"));
            }
            collection.stamp.deleted = true;
            engine
                .save_collection(db, &mut collection)
                .map_err(|_| ApiError::Internal)?;
            Ok((
                DeletedDto {
                    id: collection.id.to_string(),
                    deleted: true,
                },
                true,
            ))
        })
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn patch_fields_distinguish_absent_null_and_value() {
        #[derive(Deserialize)]
        struct Patch {
            #[serde(default)]
            title: PatchField<String>,
            #[serde(default)]
            tags: PatchField<Vec<String>>,
        }
        let absent: Patch = serde_json::from_str("{}").unwrap();
        assert!(matches!(absent.title, PatchField::Absent));
        assert!(matches!(absent.tags, PatchField::Absent));

        let cleared: Patch = serde_json::from_str(r#"{"title":null,"tags":null}"#).unwrap();
        assert!(matches!(cleared.title, PatchField::Clear));
        assert!(matches!(cleared.tags, PatchField::Clear));

        let set: Patch = serde_json::from_str(r#"{"title":"x","tags":["a"]}"#).unwrap();
        assert!(matches!(set.title, PatchField::Set(t) if t == "x"));
        assert!(matches!(set.tags, PatchField::Set(t) if t == vec!["a".to_string()]));
    }

    #[test]
    fn timestamp_validator_is_strict_ascii() {
        assert!(is_valid_timestamp("2026-12-21T09:30:00"));
        assert!(is_valid_timestamp("1999-01-01T00:00:00"));
        assert!(!is_valid_timestamp("2026-12-21"));
        assert!(!is_valid_timestamp("2026-12-21T09:30"));
        assert!(!is_valid_timestamp("2026-13-21T09:30:00"), "month 13");
        assert!(!is_valid_timestamp("2026-12-32T09:30:00"), "day 32");
        assert!(!is_valid_timestamp("2026-12-21T24:00:00"), "hour 24");
        assert!(!is_valid_timestamp("2026-12-21T09:60:00"), "minute 60");
        // chrono parses a ":60" second as the ISO-8601 leap-second
        // notation — accepted (the engine's own clock never emits it).
        assert!(
            is_valid_timestamp("2026-12-21T09:30:60"),
            "leap-second form"
        );
        assert!(!is_valid_timestamp("2026-12-21t09:30:00"), "lowercase t");
        assert!(
            !is_valid_timestamp("2026/12/21T09:30:00"),
            "slash separators"
        );
        assert!(
            !is_valid_timestamp("2026-12-21T09:30:00 "),
            "trailing space"
        );
        assert!(
            !is_valid_timestamp("٢٠٢٦-12-21T09:30:00"),
            "non-ascii digits"
        );
    }

    #[test]
    fn timestamp_validator_rejects_impossible_calendar_dates() {
        // Regression: the old hand-rolled day<=31 check accepted these.
        assert!(
            !is_valid_timestamp("2026-02-31T00:00:00"),
            "february 31 never exists"
        );
        assert!(
            !is_valid_timestamp("2026-02-29T00:00:00"),
            "2026 is not a leap year"
        );
        assert!(
            !is_valid_timestamp("2026-04-31T00:00:00"),
            "april 31 never exists"
        );
        assert!(
            is_valid_timestamp("2024-02-29T00:00:00"),
            "2024 is a leap year"
        );
        assert!(is_valid_timestamp("2026-12-31T23:59:59"));
    }

    #[test]
    fn tags_are_trimmed_lowercased_deduped_and_capped() {
        let tags = normalize_tags(&[
            " Ideas ".to_string(),
            "ideas".to_string(),
            "".to_string(),
            "  Rust  ".to_string(),
        ])
        .unwrap();
        assert_eq!(tags, vec!["ideas", "rust"]);
        // Cap applies after dedupe.
        let many: Vec<String> = (0..40).map(|n| format!("tag{n}")).collect();
        assert!(matches!(
            normalize_tags(&many),
            Err(ApiError::BadRequest("too_many_tags"))
        ));
        // Exactly 64 chars is accepted; 65 is rejected, never truncated.
        let accepted = normalize_tags(&["a".repeat(MAX_TAG_CHARS)]).unwrap();
        assert_eq!(accepted[0].chars().count(), MAX_TAG_CHARS);
        assert!(matches!(
            normalize_tags(&["a".repeat(MAX_TAG_CHARS + 1)]),
            Err(ApiError::BadRequest("tag_too_long"))
        ));
    }

    #[test]
    fn links_reject_overlong_title_and_domain() {
        let long_title = normalize_links(&[LinkInput {
            url: "https://example.com".to_string(),
            title: "t".repeat(MAX_LINK_TITLE_CHARS + 1),
            domain: String::new(),
        }]);
        assert!(matches!(
            long_title,
            Err(ApiError::BadRequest("link_title_too_long"))
        ));
        let long_domain = normalize_links(&[LinkInput {
            url: "https://example.com".to_string(),
            title: String::new(),
            domain: "d".repeat(MAX_LINK_DOMAIN_CHARS + 1),
        }]);
        assert!(matches!(
            long_domain,
            Err(ApiError::BadRequest("link_domain_too_long"))
        ));
        // A long URL host that becomes the derived domain is checked too.
        let long_host_url = format!("https://{}.com", "h".repeat(MAX_LINK_DOMAIN_CHARS));
        let derived = normalize_links(&[LinkInput {
            url: long_host_url,
            title: String::new(),
            domain: String::new(),
        }]);
        assert!(matches!(
            derived,
            Err(ApiError::BadRequest("link_domain_too_long"))
        ));
        // Bounds are inclusive.
        let accepted = normalize_links(&[LinkInput {
            url: "https://example.com".to_string(),
            title: "t".repeat(MAX_LINK_TITLE_CHARS),
            domain: "d".repeat(MAX_LINK_DOMAIN_CHARS),
        }])
        .unwrap();
        assert_eq!(accepted.len(), 1);
    }

    #[test]
    fn due_label_is_trimmed_and_bounded() {
        assert_eq!(checked_due_label("  Tomorrow  ").unwrap(), "Tomorrow");
        assert_eq!(checked_due_label("   ").unwrap(), "");
        assert_eq!(
            checked_due_label(&"x".repeat(MAX_DUE_LABEL_CHARS))
                .unwrap()
                .chars()
                .count(),
            MAX_DUE_LABEL_CHARS
        );
        assert!(matches!(
            checked_due_label(&"x".repeat(MAX_DUE_LABEL_CHARS + 1)),
            Err(ApiError::BadRequest("due_label_too_long"))
        ));
    }

    #[test]
    fn links_borrow_the_url_host_when_domain_is_empty() {
        let links = normalize_links(&[LinkInput {
            url: " https://Example.com/a/b ".to_string(),
            title: String::new(),
            domain: String::new(),
        }])
        .unwrap();
        assert_eq!(links.len(), 1);
        assert_eq!(links[0].url, "https://Example.com/a/b");
        assert_eq!(links[0].domain, "Example.com");
        // Blank and oversized URLs are refused.
        let blank = normalize_links(&[LinkInput {
            url: "  ".to_string(),
            title: String::new(),
            domain: String::new(),
        }]);
        assert!(matches!(blank, Err(ApiError::BadRequest("bad_link"))));
    }

    #[test]
    fn title_resolution_falls_back_to_the_body_first_line() {
        assert_eq!(
            resolve_title(Some("  Real Title  "), "ignored").unwrap(),
            "Real Title"
        );
        assert_eq!(
            resolve_title(None, "first line\nsecond").unwrap(),
            "first line"
        );
        assert_eq!(
            resolve_title(None, &"x".repeat(100))
                .unwrap()
                .chars()
                .count(),
            MAX_DERIVED_TITLE_CHARS
        );
        assert!(matches!(
            resolve_title(None, "   \n   "),
            Err(ApiError::BadRequest("title_required"))
        ));
        assert!(matches!(
            resolve_title(Some("   "), "   "),
            Err(ApiError::BadRequest("title_required"))
        ));
    }

    #[test]
    fn title_resolution_skips_leading_blank_lines() {
        // Regression: the old check inspected only the raw first line,
        // so a leading blank line failed the whole title.
        assert_eq!(resolve_title(None, "\nReal Title").unwrap(), "Real Title");
        assert_eq!(
            resolve_title(None, "\n\n   \n  Real Title  \nbody").unwrap(),
            "Real Title"
        );
    }

    #[tokio::test]
    async fn update_capture_replaces_collection_ids_instead_of_appending() {
        use crate::scopes::LocalApiScopes;
        use essencia_core::crypto::VaultKey;
        use essencia_core::ids::DeviceId;
        use essencia_core::store::Database;
        use essencia_core::workspace::Workspace;

        let workspace = Workspace::new(
            Database::open_in_memory().unwrap(),
            DeviceId::generate(),
            VaultKey::generate(),
        )
        .unwrap();
        let collection_a = EntityId::new();
        let collection_b = EntityId::new();
        let mut capture = Capture::note("Seed", "body", SyncStamp::legacy());
        capture.collection_ids.push(collection_a.clone());
        workspace
            .with(|db, _engine| {
                for (id, name) in [
                    (collection_a.clone(), "A".to_string()),
                    (collection_b.clone(), "B".to_string()),
                ] {
                    db.upsert_collection(&Collection {
                        id,
                        source_id: "local".to_string(),
                        name,
                        kind: CollectionKind::Manual,
                        rule: None,
                        stamp: SyncStamp::legacy(),
                    })
                    .unwrap();
                }
                db.upsert_capture(&capture).unwrap();
            })
            .unwrap();
        let capture_id = capture.id.to_string();
        let service = LocalApiService::new(
            Arc::clone(&workspace),
            std::env::temp_dir(),
            0,
            LocalApiScopes {
                write: false,
                update: true,
                delete: false,
            },
            None,
            None,
        );
        let patch = |json: &str| -> UpdateCaptureInput { serde_json::from_str(json).unwrap() };

        // Set replaces the seeded [a]: no append, dedup preserved.
        let detail = service
            .update_capture(
                &capture_id,
                patch(&format!(
                    r#"{{"collection_ids":["{}","{}","{}"]}}"#,
                    collection_a, collection_b, collection_a
                )),
            )
            .await
            .unwrap();
        assert_eq!(
            detail.collection_ids,
            vec![collection_a.to_string(), collection_b.to_string()]
        );
        // A narrower set replaces wholesale.
        let detail = service
            .update_capture(
                &capture_id,
                patch(&format!(r#"{{"collection_ids":["{}"]}}"#, collection_b)),
            )
            .await
            .unwrap();
        assert_eq!(detail.collection_ids, vec![collection_b.to_string()]);
        // An empty array clears.
        let detail = service
            .update_capture(&capture_id, patch(r#"{"collection_ids":[]}"#))
            .await
            .unwrap();
        assert!(detail.collection_ids.is_empty());
        // Re-seed, then JSON null clears through the PatchField::Clear path.
        service
            .update_capture(
                &capture_id,
                patch(&format!(r#"{{"collection_ids":["{}"]}}"#, collection_a)),
            )
            .await
            .unwrap();
        let detail = service
            .update_capture(&capture_id, patch(r#"{"collection_ids":null}"#))
            .await
            .unwrap();
        assert!(detail.collection_ids.is_empty());
        // An unknown id is still refused, leaving the stored set intact.
        assert!(matches!(
            service
                .update_capture(&capture_id, patch(r#"{"collection_ids":["nope"]}"#))
                .await,
            Err(ApiError::BadRequest("bad_collection_id"))
        ));
        let stored = workspace
            .with(|db, _engine| db.capture(&EntityId::parse(&capture_id).unwrap()).unwrap())
            .unwrap()
            .unwrap();
        assert!(stored.collection_ids.is_empty());
    }

    #[test]
    fn status_normalization_covers_aliases() {
        assert_eq!(normalize_status(None).unwrap(), TaskStatus::Upcoming);
        assert_eq!(
            normalize_status(Some("pending")).unwrap(),
            TaskStatus::Upcoming
        );
        assert_eq!(
            normalize_status(Some("done")).unwrap(),
            TaskStatus::Completed
        );
        assert_eq!(
            normalize_status(Some("completed")).unwrap(),
            TaskStatus::Completed
        );
        assert!(matches!(
            normalize_status(Some("someday")),
            Err(ApiError::BadRequest("bad_status"))
        ));
        // An explicit empty/blank status is invalid, not the absent
        // default: on update it must not silently reopen a task.
        for blank in ["", "   "] {
            assert!(matches!(
                normalize_status(Some(blank)),
                Err(ApiError::BadRequest("bad_status"))
            ));
        }
    }
}
