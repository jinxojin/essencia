//! Read-side queries over the shared workspace (ADR-0105, extended by
//! ADR-0106).
//!
//! [`LocalApiService`] owns the `Arc<Workspace>` + blob directory +
//! enabled scopes (ADR-0106) and exposes the read operations both
//! surfaces share. Every `Workspace::with` call runs inside
//! [`tokio::task::spawn_blocking`]: the workspace lock is synchronous
//! and must never be held across an `.await`. Mutable operations live
//! in [`crate::mutate`]; they fire the observer strictly **after** the
//! workspace lock is released.

use std::path::PathBuf;
use std::sync::Arc;

use serde::Serialize;

use base64::Engine as _;
use tokio::task;

use essencia_core::domain::{CaptureKind, TaskStatus};
use essencia_core::ids::EntityId;
use essencia_core::workspace::Workspace;

use crate::ClientActivityObserver;
use crate::dto::{
    ApiError, BlobMetaDto, CaptureDetailDto, CaptureSummaryDto, CollectionDto, StatsDto, TaskDto,
    TrashedCaptureDto,
};
use crate::mime;
use crate::mutate::{MAX_TAG_CHARS, MutationObserver, is_valid_timestamp};
use crate::scopes::LocalApiScopes;

/// Default page size for `list_captures`.
pub const DEFAULT_CAPTURE_LIMIT: usize = 20;
/// Hard cap for `list_captures` page size.
pub const MAX_CAPTURE_LIMIT: usize = 100;
/// Default page size for `list_tasks`.
pub const DEFAULT_TASK_LIMIT: usize = 50;
/// Hard cap for `list_tasks` page size.
pub const MAX_TASK_LIMIT: usize = 200;
/// Default page size for `search`.
pub const DEFAULT_SEARCH_LIMIT: usize = 20;
/// Hard cap for `search` per scope.
pub const MAX_SEARCH_LIMIT: usize = 50;
/// Default page size for `list_collections` (ADR-0106).
pub const DEFAULT_COLLECTION_LIMIT: usize = 100;
/// Hard cap for `list_collections` page size.
pub const MAX_COLLECTION_LIMIT: usize = 100;
/// Default page size for `list_trashed_captures` (ADR-0106).
pub const DEFAULT_TRASH_LIMIT: usize = 50;
/// Hard cap for `list_trashed_captures` page size.
pub const MAX_TRASH_LIMIT: usize = 100;
/// Hard cap for the `search` query string (`q`, trimmed).
pub const MAX_SEARCH_QUERY_CHARS: usize = 256;

/// Read-only queries against one workspace, plus the ADR-0106 scope
/// set and the optional committed-mutation observer.
pub struct LocalApiService {
    pub(crate) workspace: Arc<Workspace>,
    pub(crate) blob_dir: PathBuf,
    /// Cap for MCP `get_blob` inline base64 payloads.
    pub max_inline_blob_bytes: usize,
    /// Opt-in mutable scopes (ADR-0106); all off by default.
    pub(crate) scopes: LocalApiScopes,
    /// Notified strictly after each committed mutation, once the
    /// workspace lock is released (never on validation errors).
    pub(crate) observer: Option<Arc<dyn MutationObserver>>,
    /// Notified strictly after the Bearer check passes, once per client
    /// request reaching surface dispatch (ADR-0108 phase 1). Receives
    /// only sanitized labels — never tokens, headers, or payloads.
    pub(crate) client_observer: Option<Arc<dyn ClientActivityObserver>>,
}

/// Parsed `GET /v1/captures` parameters.
pub struct CapturesQuery<'a> {
    pub limit: Option<usize>,
    pub cursor: Option<&'a str>,
    pub kind: Option<&'a str>,
    pub tag: Option<&'a str>,
    pub since: Option<&'a str>,
}

/// One page of captures with an exact continuation cursor.
#[derive(Serialize)]
pub struct CapturesPage {
    pub items: Vec<CaptureSummaryDto>,
    pub next_cursor: Option<String>,
    pub has_more: bool,
}

/// Parsed `GET /v1/tasks` parameters.
pub struct TasksQuery<'a> {
    pub status: Option<&'a str>,
    pub capture_id: Option<&'a str>,
    pub limit: Option<usize>,
}

/// Parsed `GET /v1/search` parameters.
pub struct SearchQuery<'a> {
    pub q: Option<&'a str>,
    pub scope: Option<&'a str>,
    pub limit: Option<usize>,
}

/// Search results for the `all` scope.
#[derive(Serialize)]
pub struct SearchResult {
    pub captures: Vec<CaptureSummaryDto>,
    pub tasks: Vec<TaskDto>,
}

/// A served blob: sniffed MIME plus the exact stored bytes.
pub struct Blob {
    pub mime_type: &'static str,
    pub bytes: Vec<u8>,
}

impl LocalApiService {
    pub fn new(
        workspace: Arc<Workspace>,
        blob_dir: PathBuf,
        max_inline_blob_bytes: usize,
        scopes: LocalApiScopes,
        observer: Option<Arc<dyn MutationObserver>>,
        client_observer: Option<Arc<dyn ClientActivityObserver>>,
    ) -> Self {
        Self {
            workspace,
            blob_dir,
            max_inline_blob_bytes,
            scopes,
            observer,
            client_observer,
        }
    }

    /// Workspace counters for `GET /v1/stats`.
    pub async fn stats(&self) -> Result<StatsDto, ApiError> {
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let captures_by_kind: std::collections::BTreeMap<String, u32> = db
                        .capture_kind_counts()
                        .map_err(|_| ApiError::Internal)?
                        .into_iter()
                        .collect();
                    let tasks = db.list_tasks(usize::MAX).map_err(|_| ApiError::Internal)?;
                    Ok(StatsDto {
                        core_version: essencia_core::CORE_VERSION.to_string(),
                        schema_version: db.schema_version().map_err(|_| ApiError::Internal)?,
                        captures_total: captures_by_kind.values().map(|&n| n as usize).sum(),
                        captures_by_kind,
                        tasks_pending: tasks
                            .iter()
                            .filter(|t| t.status != TaskStatus::Completed)
                            .count(),
                        tasks_done: tasks
                            .iter()
                            .filter(|t| t.status == TaskStatus::Completed)
                            .count(),
                        collections_total: db
                            .list_collections(usize::MAX)
                            .map_err(|_| ApiError::Internal)?
                            .len(),
                        events_total: db
                            .list_space_events(usize::MAX)
                            .map_err(|_| ApiError::Internal)?
                            .len(),
                    })
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// One page of active captures, newest first, with `kind`/`tag`/
    /// `since` filters applied server-side. The cursor is the last
    /// capture id of the previous page (resolved to its rowid inside
    /// the query), so pages stay disjoint and complete even when a
    /// head insert lands mid-walk. Filters that skip rows do not
    /// consume page budget: the walk collects `limit + 1` matches, so
    /// `has_more`/`next_cursor` are exact.
    pub async fn list_captures(&self, query: CapturesQuery<'_>) -> Result<CapturesPage, ApiError> {
        let limit = query
            .limit
            .unwrap_or(DEFAULT_CAPTURE_LIMIT)
            .clamp(1, MAX_CAPTURE_LIMIT);
        let cursor = match query.cursor {
            Some(raw) => {
                Some(EntityId::parse(raw).map_err(|_| ApiError::BadRequest("bad_cursor"))?)
            }
            None => None,
        };
        // Unknown kinds are rejected up front (400) instead of walking
        // the whole DB and returning an empty page.
        let kind = match query.kind {
            Some(raw) => Some(
                CaptureKind::parse(raw)
                    .ok_or(ApiError::BadRequest("bad_kind"))?
                    .as_str()
                    .to_string(),
            ),
            None => None,
        };
        let tag = match query.tag {
            Some(raw) => {
                if raw.chars().count() > MAX_TAG_CHARS {
                    return Err(ApiError::BadRequest("tag_too_long"));
                }
                let tag = raw.to_lowercase();
                if tag.chars().count() > MAX_TAG_CHARS {
                    return Err(ApiError::BadRequest("tag_too_long"));
                }
                Some(tag)
            }
            None => None,
        };
        let since = match query.since {
            Some(raw) => {
                if !is_valid_timestamp(raw) {
                    return Err(ApiError::BadRequest("bad_since"));
                }
                Some(raw.to_string())
            }
            None => None,
        };
        // Scan at least 64 rows per DB round-trip so heavily filtered
        // pages do not degenerate into one-row-per-query walks.
        let batch = (limit + 1).max(64);
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let mut collected = Vec::new();
                    let mut cursor_row = cursor;
                    loop {
                        let page = db
                            .list_captures_page(batch, cursor_row.as_ref())
                            .map_err(|_| ApiError::Internal)?;
                        if page.is_empty() {
                            break;
                        }
                        let page_len = page.len();
                        let mut overflow = false;
                        for capture in page {
                            // The cursor advances past every scanned row,
                            // filtered or not, so the next page never re-walks.
                            cursor_row = Some(capture.id.clone());
                            if !matches_filters(
                                &capture,
                                kind.as_deref(),
                                tag.as_deref(),
                                since.as_deref(),
                            ) {
                                continue;
                            }
                            if collected.len() == limit {
                                // One match beyond the page is the exact
                                // "more rows follow" sentinel.
                                collected.push(capture);
                                overflow = true;
                                break;
                            }
                            collected.push(capture);
                        }
                        if overflow || page_len < limit + 1 {
                            break;
                        }
                    }
                    let has_more = collected.len() > limit;
                    if has_more {
                        collected.truncate(limit);
                    }
                    let items = collected
                        .iter()
                        .map(CaptureSummaryDto::from_capture)
                        .collect();
                    Ok(CapturesPage {
                        next_cursor: if has_more {
                            collected.last().map(|c| c.id.to_string())
                        } else {
                            None
                        },
                        has_more,
                        items,
                    })
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// One active capture with its extracted tasks. Trashed
    /// (`trashed_at` set) and tombstoned (`stamp.deleted`) captures —
    /// and unknown ids — are all `404`.
    pub async fn get_capture(&self, id: &str) -> Result<CaptureDetailDto, ApiError> {
        let entity = EntityId::parse(id).map_err(|_| ApiError::NotFound)?;
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let capture = db.capture(&entity).map_err(|_| ApiError::Internal)?;
                    let Some(capture) = capture.filter(|c| c.trashed_at.is_none()) else {
                        return Err(ApiError::NotFound);
                    };
                    let tasks = db
                        .tasks_for_capture(&capture.id.to_string())
                        .map_err(|_| ApiError::Internal)?;
                    Ok(CaptureDetailDto::from_capture(&capture, tasks))
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// Active tasks filtered by status (`pending` default, `done`,
    /// `all`), optionally scoped to one capture, newest first. Callers
    /// wrap the result as `{ "items": [...] }` so every surface serves
    /// a JSON object, never a bare array.
    pub async fn list_tasks(&self, query: TasksQuery<'_>) -> Result<Vec<TaskDto>, ApiError> {
        let status = query.status.unwrap_or("pending").to_string();
        let capture_id = match query.capture_id {
            Some(raw) => {
                Some(EntityId::parse(raw).map_err(|_| ApiError::BadRequest("bad_capture_id"))?)
            }
            None => None,
        };
        let limit = query
            .limit
            .unwrap_or(DEFAULT_TASK_LIMIT)
            .clamp(1, MAX_TASK_LIMIT);
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let tasks = db.list_tasks(usize::MAX).map_err(|_| ApiError::Internal)?;
                    let filtered = tasks
                        .into_iter()
                        .filter(|task| match status.as_str() {
                            "all" => true,
                            "done" => task.status == TaskStatus::Completed,
                            "pending" => task.status != TaskStatus::Completed,
                            _ => false,
                        })
                        .filter(|task| match (&capture_id, &task.capture_id) {
                            (Some(want), Some(have)) => want == have,
                            _ => capture_id.is_none(),
                        })
                        .take(limit)
                        .map(|task| TaskDto::from_task(&task))
                        .collect();
                    Ok(filtered)
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// Active collections, newest first (ADR-0106 `list_collections`).
    /// Callers wrap the result as `{ "items": [...] }` so every surface
    /// serves a JSON object, never a bare array.
    pub async fn list_collections(
        &self,
        limit: Option<usize>,
    ) -> Result<Vec<CollectionDto>, ApiError> {
        let limit = limit
            .unwrap_or(DEFAULT_COLLECTION_LIMIT)
            .clamp(1, MAX_COLLECTION_LIMIT);
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let collections = db.list_collections(limit).map_err(|_| ApiError::Internal)?;
                    Ok(collections
                        .iter()
                        .map(CollectionDto::from_collection)
                        .collect())
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// Trashed captures (soft delete, `trashed_at` set), most recently
    /// trashed first (ADR-0106 `list_trashed_captures`). Tombstoned
    /// captures never appear. Callers wrap the result as
    /// `{ "items": [...] }`.
    pub async fn list_trashed_captures(
        &self,
        limit: Option<usize>,
    ) -> Result<Vec<TrashedCaptureDto>, ApiError> {
        let limit = limit
            .unwrap_or(DEFAULT_TRASH_LIMIT)
            .clamp(1, MAX_TRASH_LIMIT);
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let captures = db
                        .list_trashed_captures(limit)
                        .map_err(|_| ApiError::Internal)?;
                    Ok(captures
                        .iter()
                        .map(TrashedCaptureDto::from_capture)
                        .collect())
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// FTS5 capture search plus task-token search. `q` is required;
    /// `scope` selects `all` (default), `captures`, or `tasks`.
    pub async fn search(&self, query: SearchQuery<'_>) -> Result<SearchResult, ApiError> {
        let q = query
            .q
            .map(str::trim)
            .filter(|q| !q.is_empty())
            .ok_or(ApiError::BadRequest("blank_query"))?;
        if q.chars().count() > MAX_SEARCH_QUERY_CHARS {
            return Err(ApiError::BadRequest("query_too_long"));
        }
        let q = q.to_string();
        let scope = query.scope.unwrap_or("all").to_string();
        let limit = query
            .limit
            .unwrap_or(DEFAULT_SEARCH_LIMIT)
            .clamp(1, MAX_SEARCH_LIMIT);
        if !matches!(scope.as_str(), "all" | "captures" | "tasks") {
            return Err(ApiError::BadRequest("bad_scope"));
        }
        let workspace = Arc::clone(&self.workspace);
        task::spawn_blocking(move || {
            workspace
                .with(|db, _| {
                    let mut captures = Vec::new();
                    let mut tasks = Vec::new();
                    if scope == "all" || scope == "captures" {
                        captures = db
                            .search(&q, limit)
                            .map_err(|_| ApiError::Internal)?
                            .iter()
                            .map(CaptureSummaryDto::from_capture)
                            .collect();
                    }
                    if scope == "all" || scope == "tasks" {
                        tasks = db
                            .search_tasks(&q, limit)
                            .map_err(|_| ApiError::Internal)?
                            .iter()
                            .map(TaskDto::from_task)
                            .collect();
                    }
                    Ok(SearchResult { captures, tasks })
                })
                .map_err(|_| ApiError::Internal)?
        })
        .await
        .map_err(|_| ApiError::Internal)?
    }

    /// Shared blob gate for [`Self::resolve_blob`] and
    /// [`Self::stat_blob`]: canonical-hash check (`400` on unknown
    /// hashes), then the active-reference check (`has_active_asset`,
    /// `404` on trash-only references) — both surfaces reject the same
    /// inputs the same way before any file access.
    async fn blob_gate(&self, hash: &str) -> Result<(), ApiError> {
        if !mime::is_valid_blob_hash(hash) {
            return Err(ApiError::BadRequest("bad_blob_hash"));
        }
        let workspace = Arc::clone(&self.workspace);
        let owned_hash = hash.to_string();
        let active = task::spawn_blocking(move || {
            match workspace.with(|db, _| db.has_active_asset(&owned_hash)) {
                Ok(result) => result.map_err(|_| ApiError::Internal),
                Err(_) => Err(ApiError::Internal),
            }
        })
        .await
        .map_err(|_| ApiError::Internal)?
        .map_err(|_| ApiError::Internal)?;
        if !active {
            return Err(ApiError::NotFound);
        }
        Ok(())
    }

    /// Resolve a content-addressed blob: [`Self::blob_gate`], then the
    /// file read. Missing files and trash-only references are `404`.
    pub async fn resolve_blob(&self, hash: &str) -> Result<Blob, ApiError> {
        self.blob_gate(hash).await?;
        let bytes = tokio::fs::read(self.blob_dir.join(hash))
            .await
            .map_err(blob_io_error)?;
        Ok(Blob {
            mime_type: mime::sniff_mime(&bytes),
            bytes,
        })
    }

    /// Blob metadata (size + sniffed MIME) without reading the file —
    /// the MCP `get_blob` metadata mode: filesystem metadata plus a
    /// 12-byte header sniff only, never the full bytes.
    pub async fn blob_meta(&self, hash: &str) -> Result<BlobMetaDto, ApiError> {
        let stat = self.stat_blob(hash).await?;
        Ok(BlobMetaDto {
            hash: hash.to_string(),
            mime_type: stat.mime_type.to_string(),
            size_bytes: stat.size_bytes,
            rest_path: format!("/v1/blobs/{hash}"),
        })
    }

    /// Inline base64 payload for MCP `get_blob`. The size gate runs on
    /// filesystem metadata *before* any full read, so oversized blobs
    /// never enter RAM; they come back as [`InlineBlob::TooLarge`]
    /// carrying the metadata, which the caller renders as `isError:
    /// true` with the REST path as the fallback. The read itself is
    /// also capped at `max_inline_blob_bytes + 1`, so a blob that
    /// grows (or is replaced) between the stat and the read still
    /// cannot pull more than the cap into RAM — the extra byte is
    /// how growth past the cap is detected and reported `TooLarge`.
    pub async fn blob_inline(&self, hash: &str) -> Result<InlineBlob, ApiError> {
        let stat = self.stat_blob(hash).await?;
        let mut meta = BlobMetaDto {
            hash: hash.to_string(),
            mime_type: stat.mime_type.to_string(),
            size_bytes: stat.size_bytes,
            rest_path: format!("/v1/blobs/{hash}"),
        };
        if stat.size_bytes > self.max_inline_blob_bytes {
            return Ok(InlineBlob::TooLarge { meta });
        }
        let bytes = read_blob_capped(self.blob_dir.join(hash), self.max_inline_blob_bytes).await?;
        if bytes.len() > self.max_inline_blob_bytes {
            // Grew past the cap after the stat: report at least the
            // bytes actually seen, never the stale smaller size.
            meta.size_bytes = meta.size_bytes.max(bytes.len());
            return Ok(InlineBlob::TooLarge { meta });
        }
        // The payload actually read is the size truth for `Data`
        // (the file may have shrunk since the stat).
        meta.size_bytes = bytes.len();
        Ok(InlineBlob::Data {
            base64: base64::engine::general_purpose::STANDARD.encode(&bytes),
            meta,
        })
    }

    /// [`Self::blob_gate`] -> filesystem metadata + 12-byte header
    /// sniff. Deliberately never reads the full file: every documented
    /// MIME signature fits in 12 bytes, so the sniff is exact without
    /// touching the payload. The synchronous open+read runs on the
    /// blocking pool — the async worker never stalls on file IO.
    async fn stat_blob(&self, hash: &str) -> Result<BlobStat, ApiError> {
        self.blob_gate(hash).await?;
        let path = self.blob_dir.join(hash);
        let metadata = tokio::fs::metadata(&path).await.map_err(blob_io_error)?;
        let mime_type = task::spawn_blocking(move || -> Result<&'static str, ApiError> {
            let mut header = [0u8; 12];
            let mut file = std::fs::File::open(&path).map_err(blob_io_error)?;
            let read = std::io::Read::read(&mut file, &mut header).map_err(blob_io_error)?;
            Ok(mime::sniff_mime(&header[..read]))
        })
        .await
        .map_err(|_| ApiError::Internal)??;
        Ok(BlobStat {
            mime_type,
            size_bytes: usize::try_from(metadata.len()).unwrap_or(usize::MAX),
        })
    }
}

/// Size + sniffed MIME resolved without reading the payload bytes.
struct BlobStat {
    mime_type: &'static str,
    size_bytes: usize,
}

/// Read at most `cap + 1` bytes of the blob at `path` (the extra
/// byte lets the caller detect a file larger than `cap` without
/// ever holding more than that in RAM). Synchronous IO on the
/// blocking pool, like the header sniff in `stat_blob`.
async fn read_blob_capped(path: PathBuf, cap: usize) -> Result<Vec<u8>, ApiError> {
    task::spawn_blocking(move || {
        use std::io::Read as _;
        let mut file = std::fs::File::open(&path).map_err(blob_io_error)?;
        let mut bytes = Vec::new();
        file.by_ref()
            .take(cap.saturating_add(1) as u64)
            .read_to_end(&mut bytes)
            .map_err(blob_io_error)?;
        Ok(bytes)
    })
    .await
    .map_err(|_| ApiError::Internal)?
}

/// File I/O failure mapping: missing file is `404`, everything else
/// is the opaque `500`.
fn blob_io_error(err: std::io::Error) -> ApiError {
    if err.kind() == std::io::ErrorKind::NotFound {
        ApiError::NotFound
    } else {
        ApiError::Internal
    }
}

/// Outcome of an inline blob request.
pub enum InlineBlob {
    /// Base64 payload within the cap.
    Data { base64: String, meta: BlobMetaDto },
    /// Above the cap: serve via `rest_path` instead.
    TooLarge { meta: BlobMetaDto },
}

/// Whether one capture passes the optional kind/tag/since filters.
/// `tag` is compared case-insensitively against normalized tags;
/// `since` is a floating-local `created_at >= since` text compare
/// (both sides are `YYYY-MM-DDTHH:MM:SS`, so lexicographic order is
/// chronological order).
fn matches_filters(
    capture: &essencia_core::domain::Capture,
    kind: Option<&str>,
    tag: Option<&str>,
    since: Option<&str>,
) -> bool {
    if let Some(kind) = kind
        && capture.kind.as_str() != kind
    {
        return false;
    }
    if let Some(tag) = tag {
        let hit = capture
            .tags
            .iter()
            .any(|existing| existing.to_lowercase() == tag);
        if !hit {
            return false;
        }
    }
    if let Some(since) = since {
        match &capture.created_at {
            Some(created) if created.as_str() >= since => {}
            _ => return false,
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn capped_blob_read_never_exceeds_cap_plus_one() {
        let path = std::env::temp_dir().join(format!(
            "essencia-local-api-capped-read-{}",
            essencia_core::ids::EntityId::new()
        ));
        std::fs::write(&path, vec![7u8; 4096]).unwrap();
        // Over the cap: exactly cap + 1 bytes come back (the growth
        // sentinel), never the whole file.
        let bytes = read_blob_capped(path.clone(), 1024).await.unwrap();
        assert_eq!(bytes.len(), 1025);
        // At/under the cap: the exact bytes.
        let bytes = read_blob_capped(path.clone(), 4096).await.unwrap();
        assert_eq!(bytes.len(), 4096);
        let bytes = read_blob_capped(path.clone(), usize::MAX).await.unwrap();
        assert_eq!(bytes.len(), 4096);
        std::fs::remove_file(&path).unwrap();
        // A missing file stays the 404 mapping.
        assert!(matches!(
            read_blob_capped(path, 1024).await,
            Err(ApiError::NotFound)
        ));
    }
}
