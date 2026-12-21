//! Clean public DTOs for the local API (ADR-0105).
//!
//! These are the ONLY shapes that leave the process: internal sync
//! fields (`hlc`, `origin_device`, `ai_stamp`, tombstone stamps),
//! vault keys, and the device-local `audio_path` never appear here.
//! Every field is plain serde data.

use std::collections::BTreeMap;

use serde::Serialize;

use essencia_core::domain::{Capture, CaptureLink, Task};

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
            Self::Internal => 500,
        }
    }

    /// Machine code for the JSON body and MCP `isError` payloads.
    pub fn code(&self) -> &'static str {
        match self {
            Self::BadRequest(_) => "bad_request",
            Self::NotFound => "not_found",
            Self::Internal => "internal_error",
        }
    }

    /// Safe human text (never contains internals).
    pub fn message(&self) -> &'static str {
        match self {
            Self::BadRequest(detail) => match *detail {
                "blank_query" => "query parameter 'q' must not be blank",
                "bad_blob_hash" => "blob hash must be 64 lowercase hex characters",
                _ => "bad request",
            },
            Self::NotFound => "resource not found",
            Self::Internal => "internal error",
        }
    }

    /// The exact JSON body sent on the wire.
    pub fn json_body(&self) -> String {
        serde_json::json!({ "error": self.code(), "message": self.message() }).to_string()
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
    }
}
