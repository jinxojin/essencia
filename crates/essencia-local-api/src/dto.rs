//! Clean public DTOs for the local API (ADR-0105).
//!
//! These are the ONLY shapes that leave the process: internal sync
//! fields (`hlc`, `origin_device`, `ai_stamp`, tombstone stamps),
//! vault keys, and the device-local `audio_path` never appear here.
//! Every field is plain serde data.

use std::collections::BTreeMap;

use serde::Serialize;

use essencia_core::domain::{Capture, CaptureLink, Collection, Task};

/// One capture as lists and search results expose it (no body, no
/// transcript, no blob bytes — just pointers).
#[derive(Serialize)]
pub struct CaptureSummaryDto {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub summary: String,
    pub created_at: Option<String>,
    pub ai_status: String,
    pub tags: Vec<String>,
    pub has_image: bool,
    pub has_audio: bool,
    pub image_blob_hash: Option<String>,
    pub audio_blob_hash: Option<String>,
    pub image_blob_url: Option<String>,
    pub audio_blob_url: Option<String>,
}

impl CaptureSummaryDto {
    pub fn from_capture(capture: &Capture) -> Self {
        Self {
            id: capture.id.to_string(),
            kind: capture.kind.as_str().to_string(),
            title: capture.title.clone(),
            summary: capture.summary.clone(),
            created_at: capture.created_at.clone(),
            ai_status: capture.ai_status.clone(),
            tags: capture.tags.clone(),
            has_image: capture.image_asset.is_some(),
            has_audio: capture.audio_asset.is_some(),
            image_blob_hash: capture.image_asset.clone(),
            audio_blob_hash: capture.audio_asset.clone(),
            image_blob_url: capture
                .image_asset
                .as_deref()
                .map(|hash| format!("/v1/blobs/{hash}")),
            audio_blob_url: capture
                .audio_asset
                .as_deref()
                .map(|hash| format!("/v1/blobs/{hash}")),
        }
    }
}

/// Full capture detail: summary fields plus text/AI fields, extracted
/// links, collection membership, and extracted tasks.
#[derive(Serialize)]
pub struct CaptureDetailDto {
    #[serde(flatten)]
    pub summary: CaptureSummaryDto,
    pub body: String,
    pub transcript: Option<String>,
    pub image_caption: Option<String>,
    pub audio_duration: Option<String>,
    pub ai_discarded_image: bool,
    pub links: Vec<CaptureLink>,
    pub collection_ids: Vec<String>,
    pub tasks: Vec<TaskDto>,
}

impl CaptureDetailDto {
    pub fn from_capture(capture: &Capture, tasks: Vec<Task>) -> Self {
        Self {
            summary: CaptureSummaryDto::from_capture(capture),
            body: capture.body.clone(),
            transcript: capture.transcript.clone(),
            image_caption: capture.image_caption.clone(),
            audio_duration: capture.audio_duration.clone(),
            ai_discarded_image: capture.ai_discarded_image,
            links: capture.links.clone(),
            collection_ids: capture
                .collection_ids
                .iter()
                .map(|id| id.to_string())
                .collect(),
            tasks: tasks.iter().map(TaskDto::from_task).collect(),
        }
    }
}

/// One task (no sync stamp, no source id).
#[derive(Serialize)]
pub struct TaskDto {
    pub id: String,
    pub title: String,
    pub status: String,
    pub due_label: String,
    pub due_at: Option<String>,
    pub capture_id: Option<String>,
}

impl TaskDto {
    pub fn from_task(task: &Task) -> Self {
        Self {
            id: task.id.to_string(),
            title: task.title.clone(),
            status: task.status.as_str().to_string(),
            due_label: task.due_label.clone(),
            due_at: task.due_at.clone(),
            capture_id: task.capture_id.as_ref().map(|id| id.to_string()),
        }
    }
}

/// Workspace-level counters for `GET /v1/stats`.
#[derive(Serialize)]
pub struct StatsDto {
    pub core_version: String,
    pub schema_version: i64,
    pub captures_total: usize,
    pub captures_by_kind: BTreeMap<String, u32>,
    pub tasks_pending: usize,
    pub tasks_done: usize,
    pub collections_total: usize,
    pub events_total: usize,
}

/// Metadata for a served blob (`GET /v1/blobs/{hash}` and the MCP
/// `get_blob` tool).
#[derive(Serialize)]
pub struct BlobMetaDto {
    pub hash: String,
    pub mime_type: String,
    pub size_bytes: usize,
    pub rest_path: String,
}

/// One collection (ADR-0106 `list_collections`): id, name, kind, and
/// the smart-collection rule expression when present.
#[derive(Serialize)]
pub struct CollectionDto {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub rule: Option<String>,
}

impl CollectionDto {
    pub fn from_collection(collection: &Collection) -> Self {
        Self {
            id: collection.id.to_string(),
            name: collection.name.clone(),
            kind: collection.kind.as_str().to_string(),
            rule: collection.rule.clone(),
        }
    }
}

/// One trashed capture (ADR-0106 `list_trashed_captures`): the summary
/// fields plus the floating-local trash stamp.
#[derive(Serialize)]
pub struct TrashedCaptureDto {
    #[serde(flatten)]
    pub summary: CaptureSummaryDto,
    pub trashed_at: Option<String>,
}

impl TrashedCaptureDto {
    pub fn from_capture(capture: &Capture) -> Self {
        Self {
            summary: CaptureSummaryDto::from_capture(capture),
            trashed_at: capture.trashed_at.clone(),
        }
    }
}

/// `DELETE /v1/captures/{id}` result: the capture is in Trash (soft
/// delete, restorable) — never a hard tombstone.
#[derive(Serialize)]
pub struct TrashResultDto {
    pub id: String,
    pub trashed: bool,
    pub trashed_at: Option<String>,
}

/// `DELETE /v1/tasks/{id}` / `DELETE /v1/collections/{id}` result:
/// tombstoned via the sync engine, never hard-deleted.
#[derive(Serialize)]
pub struct DeletedDto {
    pub id: String,
    pub deleted: bool,
}

/// Machine-readable failure shared by both surfaces: rendered as
/// `{"error": "<machine_code>", "message": "<human-safe text>"}`.
/// Messages are static strings this crate controls — never internal
/// error text, paths, or key material.
#[derive(Debug, thiserror::Error)]
pub enum ApiError {
    /// Malformed/unsupported request input.
    #[error("bad request: {0}")]
    BadRequest(&'static str),
    /// Known id/hash with no active row or file behind it.
    #[error("not found")]
    NotFound,
    /// The operation's opt-in scope (ADR-0106) is disabled; carries
    /// the required scope name (`write`, `update`, or `delete`).
    #[error("scope disabled: {0}")]
    ScopeDisabled(&'static str),
    /// Anything else (storage/IO); deliberately opaque.
    #[error("internal error")]
    Internal,
}

impl ApiError {
    /// HTTP status for the REST surface.
    pub fn status(&self) -> u16 {
        match self {
            Self::BadRequest(_) => 400,
            Self::NotFound => 404,
            Self::ScopeDisabled(_) => 403,
            Self::Internal => 500,
        }
    }

    /// Machine code for the JSON body and MCP `isError` payloads.
    pub fn code(&self) -> &'static str {
        match self {
            Self::BadRequest(_) => "bad_request",
            Self::NotFound => "not_found",
            Self::ScopeDisabled(_) => "scope_disabled",
            Self::Internal => "internal_error",
        }
    }

    /// The scope an [`ApiError::ScopeDisabled`] demands, if any.
    pub fn required_scope(&self) -> Option<&'static str> {
        match self {
            Self::ScopeDisabled(scope) => Some(scope),
            _ => None,
        }
    }

    /// Safe human text (never contains internals).
    pub fn message(&self) -> &'static str {
        match self {
            Self::BadRequest(detail) => match *detail {
                "blank_query" => "query parameter 'q' must not be blank",
                "bad_blob_hash" => "blob hash must be 64 lowercase hex characters",
                "bad_json" => "request body must be a JSON object",
                "title_required" => "a title or non-empty body is required",
                "title_too_long" => "title must be at most 500 characters",
                "body_too_large" => "body must be at most 64 KiB",
                "bad_kind" => "kind must be one of note or web",
                "too_many_tags" => "at most 32 tags are allowed",
                "tag_too_long" => "each tag must be at most 64 characters",
                "too_many_links" => "at most 32 links are allowed",
                "bad_link" => "link url must be non-empty and at most 2048 characters",
                "link_title_too_long" => "link title must be at most 500 characters",
                "link_domain_too_long" => "link domain must be at most 253 characters",
                "too_many_collections" => "at most 32 collection ids are allowed",
                "bad_collection_id" => "collection ids must reference live collections",
                "bad_created_at" => "created_at must be YYYY-MM-DDTHH:MM:SS",
                "bad_due_at" => "due_at must be YYYY-MM-DDTHH:MM:SS",
                "due_label_too_long" => "due_label must be at most 120 characters",
                "bad_capture_id" => "capture_id must be an entity id",
                "unknown_capture" => "capture_id must reference an active capture",
                "bad_cursor" => "cursor must be an entity id",
                "bad_limit" => "limit must be a positive integer",
                "bad_since" => "since must be YYYY-MM-DDTHH:MM:SS",
                "bad_scope" => "scope must be one of all, captures, tasks",
                "query_too_long" => "query parameter 'q' must be at most 256 characters",
                "name_required" => "name must not be blank",
                "name_too_long" => "name must be at most 120 characters",
                "no_fields" => "at least one field is required",
                "bad_status" => "status must be one of upcoming, pending, done, completed",
                "cannot_delete_smart_collection" => "smart collections cannot be deleted",
                _ => "bad request",
            },
            Self::NotFound => "resource not found",
            Self::ScopeDisabled(scope) => match *scope {
                "write" => "this endpoint requires the write scope to be enabled",
                "update" => "this endpoint requires the update scope to be enabled",
                "delete" => "this endpoint requires the delete scope to be enabled",
                _ => "this endpoint requires an opt-in scope to be enabled",
            },
            Self::Internal => "internal error",
        }
    }

    /// The exact JSON body sent on the wire. Scope errors carry the
    /// extra `required_scope` field (both surfaces render it).
    pub fn json_body(&self) -> String {
        match self.required_scope() {
            Some(scope) => serde_json::json!({
                "error": self.code(),
                "message": self.message(),
                "required_scope": scope,
            })
            .to_string(),
            None => {
                serde_json::json!({ "error": self.code(), "message": self.message() }).to_string()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn error_rendering_is_machine_and_safe() {
        let err = ApiError::BadRequest("blank_query");
        assert_eq!(err.status(), 400);
        assert_eq!(
            err.json_body(),
            r#"{"error":"bad_request","message":"query parameter 'q' must not be blank"}"#
        );
        assert_eq!(ApiError::NotFound.status(), 404);
        assert_eq!(ApiError::Internal.status(), 500);
        assert_eq!(ApiError::Internal.required_scope(), None);
    }

    #[test]
    fn scope_errors_carry_the_required_scope() {
        let err = ApiError::ScopeDisabled("write");
        assert_eq!(err.status(), 403);
        assert_eq!(err.code(), "scope_disabled");
        assert_eq!(err.required_scope(), Some("write"));
        assert_eq!(
            err.json_body(),
            r#"{"error":"scope_disabled","message":"this endpoint requires the write scope to be enabled","required_scope":"write"}"#
        );
        assert_eq!(
            ApiError::ScopeDisabled("delete").message(),
            "this endpoint requires the delete scope to be enabled"
        );
    }
}
