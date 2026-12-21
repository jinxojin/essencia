//! MCP Streamable HTTP endpoint (ADR-0105, extended by ADR-0106):
//! `POST /mcp` only.
//!
//! One JSON-RPC 2.0 surface over the same service as REST. Protocol
//! versions `2026-07-28` (newest: `server/discover`, `resultType:
//! "complete"`) and `2025-11-25` / `2025-03-26` (stateless
//! `initialize`, no `Mcp-Session-Id`, notifications -> `202 Accepted`
//! empty body, `ping` -> `{}`) are served. The version comes from the
//! `MCP-Protocol-Version` header or the `io.modelcontextprotocol/protocolVersion`
//! meta key; an explicit unsupported version is rejected with JSON-RPC
//! `-32022` (UnsupportedProtocolVersionError), and a header/`_meta`
//! disagreement is refused with HTTP `400`.
//!
//! ADR-0106: `tools/list` advertises only the tools whose opt-in scope
//! is enabled (the eight read tools by default); calling a known tool
//! whose scope is off answers `isError: true` with
//! `structuredContent.error = "scope_disabled"` — never `-32601`.
//! `_meta[serverInfo]` carries the enabled scope names.

use std::sync::Arc;

use http::{Method, StatusCode};
use http_body_util::Full;
use hyper::Response;
use hyper::body::Bytes;
use serde_json::{Value, json};

use crate::auth;
use crate::dto::ApiError;
use crate::mutate::{CreateCaptureInput, CreateTaskInput, UpdateCaptureInput, UpdateTaskInput};
use crate::query::{
    CapturesQuery, InlineBlob, LocalApiService, MAX_CAPTURE_LIMIT, MAX_SEARCH_LIMIT,
    MAX_TASK_LIMIT, SearchQuery, TasksQuery,
};
use crate::scopes::Scope;

/// Advertised protocol versions, newest first.
pub const SUPPORTED_PROTOCOL_VERSIONS: [&str; 3] = ["2026-07-28", "2025-11-25", "2025-03-26"];

/// Version assumed when neither header nor `_meta` carries one.
const DEFAULT_PROTOCOL_VERSION: &str = "2026-07-28";

/// `_meta` key carrying the version for clients that cannot send the
/// header (legacy Streamable HTTP drafts).
const PROTOCOL_META_KEY: &str = "io.modelcontextprotocol/protocolVersion";

/// `_meta` key carrying server info on `server/discover` (2026-07-28
/// schema: info lives under `_meta`, not top level).
const SERVER_INFO_META_KEY: &str = "io.modelcontextprotocol/serverInfo";

/// Version echoed by `initialize` when the client sends no supported
/// `params.protocolVersion` (legacy 2025-* clients).
const LEGACY_PROTOCOL_FALLBACK: &str = "2025-11-25";

/// Cache freshness hint (ms) for `server/discover` and `tools/list` (MCP 2026-07-28).
const CATALOG_CACHE_TTL_MS: u64 = 300_000;
/// Bearer-authenticated personal vault: never cache across authorization contexts.
const CATALOG_CACHE_SCOPE: &str = "private";

// JSON-RPC standard error codes.
const PARSE_ERROR: i64 = -32700;
const INVALID_REQUEST: i64 = -32600;
const METHOD_NOT_FOUND: i64 = -32601;
const INVALID_PARAMS: i64 = -32602;
/// UnsupportedProtocolVersionError (2026-07-28 schema).
const UNSUPPORTED_PROTOCOL_VERSION: i64 = -32022;

/// Read-tool annotations (ADR-0105 shape, kept verbatim).
fn read_annotations() -> Value {
    json!({
        "readOnlyHint": true,
        "destructiveHint": false,
        "idempotentHint": true,
        "openWorldHint": false,
    })
}

/// Write-tool annotations: no idempotency claim (a retry creates a
/// second entity), nothing destructive.
fn write_annotations() -> Value {
    json!({
        "readOnlyHint": false,
        "destructiveHint": false,
        "idempotentHint": false,
        "openWorldHint": false,
    })
}

/// Update-tool annotations: idempotent (re-patching is a no-op on an
/// unchanged value), nothing destructive.
fn update_annotations() -> Value {
    json!({
        "readOnlyHint": false,
        "destructiveHint": false,
        "idempotentHint": true,
        "openWorldHint": false,
    })
}

/// Delete-tool annotations: destructive by design, idempotent (a
/// repeat delete reports the same tombstone stamp).
fn delete_annotations() -> Value {
    json!({
        "readOnlyHint": false,
        "destructiveHint": true,
        "idempotentHint": true,
        "openWorldHint": false,
    })
}

/// The eight always-advertised read tools (the six v1 tools plus
/// `list_collections` + `list_trashed_captures`, ADR-0106).
fn read_tool_definitions() -> Value {
    let annotations = read_annotations();
    json!([
        {
            "name": "list_captures",
            "description": "List active captures, newest first, with kind/tag/since filters and a cursor for the next page.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                    "cursor": { "type": "string", "description": "next_cursor from a previous page" },
                    "kind": { "type": "string", "enum": ["note", "voice", "screenshot", "web"] },
                    "tag": { "type": "string" },
                    "since": { "type": "string", "description": "floating-local YYYY-MM-DDTHH:MM:SS lower bound on created_at" }
                }
            },
            "annotations": annotations
        },
        {
            "name": "get_capture",
            "description": "One active capture with body, transcript, caption, links, collections, and extracted tasks.",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "list_tasks",
            "description": "Active tasks filtered by status (pending/done/all) and optionally one capture.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "status": { "type": "string", "enum": ["pending", "done", "all"] },
                    "capture_id": { "type": "string" },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 200 }
                }
            },
            "annotations": annotations
        },
        {
            "name": "search",
            "description": "Full-text search over captures and tasks.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "q": { "type": "string" },
                    "scope": { "type": "string", "enum": ["all", "captures", "tasks"] },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50 }
                },
                "required": ["q"]
            },
            "annotations": annotations
        },
        {
            "name": "get_blob",
            "description": "Content-addressed blob metadata, or the bytes inline as base64 for images.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "hash": { "type": "string", "description": "64 lowercase hex BLAKE3 hash" },
                    "inline_base64": { "type": "boolean" }
                },
                "required": ["hash"]
            },
            "annotations": annotations
        },
        {
            "name": "get_stats",
            "description": "Workspace counters: captures by kind, tasks pending/done, collections, events, schema version.",
            "inputSchema": { "type": "object", "properties": {} },
            "annotations": annotations
        },
        {
            "name": "list_collections",
            "description": "Active collections (manual and smart), each with id, name, kind, and rule.",
            "inputSchema": {
                "type": "object",
                "properties": { "limit": { "type": "integer", "minimum": 1, "maximum": 100 } }
            },
            "annotations": annotations
        },
        {
            "name": "list_trashed_captures",
            "description": "Trashed captures (soft delete), most recently trashed first, with their trashed_at stamp.",
            "inputSchema": {
                "type": "object",
                "properties": { "limit": { "type": "integer", "minimum": 1, "maximum": 100 } }
            },
            "annotations": annotations
        },
    ])
}

/// `write`-scope tools (ADR-0106): creation only, manual note/web
/// captures, tasks, and collections.
fn write_tool_definitions() -> Value {
    let annotations = write_annotations();
    json!([
        {
            "name": "create_capture",
            "description": "Create a manual note or web capture (title or body required; kind note/web only).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "title": { "type": "string" },
                    "body": { "type": "string" },
                    "kind": { "type": "string", "enum": ["note", "web"] },
                    "tags": { "type": "array", "items": { "type": "string" } },
                    "links": { "type": "array", "items": { "type": "object", "properties": { "url": { "type": "string" }, "title": { "type": "string" }, "domain": { "type": "string" } } } },
                    "collection_ids": { "type": "array", "items": { "type": "string" } },
                    "created_at": { "type": "string", "description": "floating-local YYYY-MM-DDTHH:MM:SS; defaults to now" }
                }
            },
            "annotations": annotations
        },
        {
            "name": "create_task",
            "description": "Create a task with title (required) and optional capture link, due label/time, status.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "title": { "type": "string" },
                    "capture_id": { "type": "string" },
                    "due_label": { "type": "string" },
                    "due_at": { "type": "string", "description": "floating-local YYYY-MM-DDTHH:MM:SS" },
                    "status": { "type": "string", "enum": ["upcoming", "pending", "done", "completed"] }
                },
                "required": ["title"]
            },
            "annotations": annotations
        },
        {
            "name": "create_collection",
            "description": "Create a manual collection with a name.",
            "inputSchema": {
                "type": "object",
                "properties": { "name": { "type": "string" } },
                "required": ["name"]
            },
            "annotations": annotations
        },
    ])
}

/// `update`-scope tools (ADR-0106).
fn update_tool_definitions() -> Value {
    let annotations = update_annotations();
    json!([
        {
            "name": "update_capture",
            "description": "Patch a capture: title/body/tags/links/collection_ids (omitted keys preserved, null clears where allowed). AI fields and blobs are never touched.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string" },
                    "title": { "type": "string" },
                    "body": { "type": "string" },
                    "tags": { "type": "array", "items": { "type": "string" } },
                    "links": { "type": "array", "items": { "type": "object" } },
                    "collection_ids": { "type": "array", "items": { "type": "string" } }
                },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "update_task",
            "description": "Patch a task: title/status/due_label/due_at (null clears due_label/due_at only).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string" },
                    "title": { "type": "string" },
                    "status": { "type": "string", "enum": ["upcoming", "pending", "done", "completed"] },
                    "due_label": { "type": "string" },
                    "due_at": { "type": "string", "description": "floating-local YYYY-MM-DDTHH:MM:SS" }
                },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "rename_collection",
            "description": "Rename a manual or smart collection.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string" },
                    "name": { "type": "string" }
                },
                "required": ["id", "name"]
            },
            "annotations": annotations
        },
        {
            "name": "restore_capture",
            "description": "Restore a trashed capture to the active library (idempotent when already active).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
    ])
}

/// `delete`-scope tools (ADR-0106): soft delete only — captures go to
/// Trash, tasks/collections are tombstoned through the sync engine.
fn delete_tool_definitions() -> Value {
    let annotations = delete_annotations();
    json!([
        {
            "name": "trash_capture",
            "description": "Move a capture to Trash (soft delete, restorable; idempotent when already trashed).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "delete_task",
            "description": "Tombstone a task through the sync engine (never a hard delete).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "delete_collection",
            "description": "Tombstone a manual collection (smart collections are refused: their membership is derived).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
    ])
}

/// The tools advertised for one scope set: eight read tools always,
/// then the mutation tools of every enabled scope (ADR-0106).
fn tool_definitions(service: &LocalApiService) -> Value {
    let mut tools = read_tool_definitions();
    let mut extra = |value: Value| {
        tools
            .as_array_mut()
            .expect("tool catalog is a JSON array")
            .extend(value.as_array().expect("tool group is an array").clone());
    };
    if service.scopes.allows(Scope::Write) {
        extra(write_tool_definitions());
    }
    if service.scopes.allows(Scope::Update) {
        extra(update_tool_definitions());
    }
    if service.scopes.allows(Scope::Delete) {
        extra(delete_tool_definitions());
    }
    tools
}

/// Handle one `POST /mcp` request. Non-POST methods are refused with
/// `405` + `Allow: POST` before the body is even read.
pub async fn handle(
    service: Arc<LocalApiService>,
    method: &Method,
    protocol_header: Option<&str>,
    body: Bytes,
) -> Response<Full<Bytes>> {
    if method != Method::POST {
        return auth::method_not_allowed("POST");
    }
    let request: Value = match serde_json::from_slice(&body) {
        Ok(value) => value,
        Err(_) => return rpc_error(Value::Null, PARSE_ERROR, "parse error"),
    };
    let Some(object) = request.as_object() else {
        return rpc_error(Value::Null, INVALID_REQUEST, "invalid request");
    };
    // Strict JSON-RPC 2.0 envelope: `jsonrpc` must be the literal
    // "2.0" and `method` must be a string — requests and notifications
    // alike, before anything is accepted.
    if object.get("jsonrpc").and_then(Value::as_str) != Some("2.0") {
        let id = object.get("id").cloned().unwrap_or(Value::Null);
        return rpc_error(id, INVALID_REQUEST, "invalid request");
    }
    let id = object.get("id").cloned().unwrap_or(Value::Null);
    let Some(rpc_method) = object.get("method").and_then(Value::as_str) else {
        return rpc_error(id, INVALID_REQUEST, "invalid request");
    };
    // Notifications (no `id` field) are accepted and answered 202 —
    // only after the envelope validation above.
    if object.get("id").is_none() {
        return auth::accepted();
    }
    let params = object.get("params").cloned().unwrap_or(Value::Null);
    let header_version = protocol_header.map(str::trim).filter(|raw| !raw.is_empty());
    let meta_version = params
        .get("_meta")
        .and_then(|meta| meta.get(PROTOCOL_META_KEY))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|raw| !raw.is_empty());
    // Both version carriers present and disagreeing: refuse with HTTP
    // 400 instead of silently letting one win.
    if let (Some(header), Some(meta)) = (header_version, meta_version)
        && header != meta
    {
        return auth::json_response(
            StatusCode::BAD_REQUEST,
            &serde_json::json!({
                "error": "protocol_version_mismatch",
                "message": "MCP-Protocol-Version header and io.modelcontextprotocol/protocolVersion disagree",
            })
            .to_string(),
        );
    }
    let version = match header_version.or(meta_version) {
        Some(raw) if supported(raw) => raw.to_string(),
        Some(_) => {
            return rpc_error_with_data(
                id,
                UNSUPPORTED_PROTOCOL_VERSION,
                "unsupported MCP-Protocol-Version",
                &json!({ "supportedVersions": SUPPORTED_PROTOCOL_VERSIONS }),
            );
        }
        None => DEFAULT_PROTOCOL_VERSION.to_string(),
    };

    match rpc_method {
        "server/discover" => rpc_result(
            id,
            json!({
                "resultType": "complete",
                "protocolVersion": version,
                "supportedVersions": SUPPORTED_PROTOCOL_VERSIONS,
                "capabilities": { "tools": {} },
                "ttlMs": CATALOG_CACHE_TTL_MS,
                "cacheScope": CATALOG_CACHE_SCOPE,
                "_meta": { SERVER_INFO_META_KEY: server_info(&service.scopes) },
            }),
        ),
        "initialize" => {
            // Legacy 2025-* clients send the requested version in
            // `params`, not the header: echo it back when supported. An
            // explicit header/_meta carrier keeps its negotiated
            // version; with no carrier at all, fall back to the legacy
            // baseline (never to an unsupported guess).
            let requested = params
                .get("protocolVersion")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|raw| supported(raw));
            let explicit_carrier = header_version.is_some() || meta_version.is_some();
            let echoed = requested
                .map(str::to_string)
                .or_else(|| explicit_carrier.then(|| version.clone()))
                .unwrap_or_else(|| LEGACY_PROTOCOL_FALLBACK.to_string());
            rpc_result(
                id,
                json!({
                    "protocolVersion": echoed,
                    "serverInfo": server_info(&service.scopes),
                    "capabilities": { "tools": {} },
                }),
            )
        }
        "ping" => rpc_result(id, json!({})),
        "tools/list" => rpc_result(
            id,
            json!({
                "resultType": "complete",
                "tools": tool_definitions(&service),
                "ttlMs": CATALOG_CACHE_TTL_MS,
                "cacheScope": CATALOG_CACHE_SCOPE,
            }),
        ),
        "tools/call" => call_tool(service, id, &params).await,
        _ => rpc_error(id, METHOD_NOT_FOUND, "method not found"),
    }
}

fn supported(version: &str) -> bool {
    SUPPORTED_PROTOCOL_VERSIONS.contains(&version)
}

/// Server identity + enabled scope names (ADR-0106): clients see what
/// the server will accept from `server/discover` and `initialize`.
fn server_info(scopes: &crate::scopes::LocalApiScopes) -> Value {
    json!({
        "name": "essencia-local-api",
        "version": essencia_core::CORE_VERSION,
        "scopes": scopes.enabled(),
    })
}

fn rpc_result(id: Value, result: Value) -> Response<Full<Bytes>> {
    let body = json!({ "jsonrpc": "2.0", "id": id, "result": result });
    auth::json_response(StatusCode::OK, &body.to_string())
}

fn rpc_error(id: Value, code: i64, message: &str) -> Response<Full<Bytes>> {
    rpc_error_with_data(id, code, message, &Value::Null)
}

/// Like [`rpc_error`] but with the optional `error.data` payload
/// (e.g. `supportedVersions` on `-32022`).
fn rpc_error_with_data(id: Value, code: i64, message: &str, data: &Value) -> Response<Full<Bytes>> {
    let body = if data.is_null() {
        json!({
            "jsonrpc": "2.0",
            "id": id,
            "error": { "code": code, "message": message },
        })
    } else {
        json!({
            "jsonrpc": "2.0",
            "id": id,
            "error": { "code": code, "message": message, "data": data },
        })
    };
    auth::json_response(StatusCode::OK, &body.to_string())
}

/// A tool result payload: pretty JSON text block + structuredContent.
fn tool_result(result: &Value) -> Value {
    json!({
        "resultType": "complete",
        "content": [{ "type": "text", "text": serde_json::to_string_pretty(result).unwrap_or_else(|_| result.to_string()) }],
        "structuredContent": result,
        "isError": false,
    })
}

/// Dispatch one `tools/call`.
async fn call_tool(
    service: Arc<LocalApiService>,
    id: Value,
    params: &Value,
) -> Response<Full<Bytes>> {
    let Some(name) = params.get("name").and_then(Value::as_str) else {
        return rpc_error(id, INVALID_PARAMS, "invalid params");
    };
    // `arguments` is optional; an explicit JSON `null` means "none".
    // Anything else that is not an object is a hard -32602.
    let args = match params.get("arguments") {
        None | Some(Value::Null) => json!({}),
        Some(other) if other.is_object() => other.clone(),
        Some(_) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match name {
        "list_captures" => list_captures(service, id, &args).await,
        "get_capture" => get_capture(service, id, &args).await,
        "list_tasks" => list_tasks(service, id, &args).await,
        "search" => search(service, id, &args).await,
        "get_blob" => get_blob(service, id, &args).await,
        "get_stats" => get_stats(service, id).await,
        "list_collections" => list_collections_tool(service, id, &args).await,
        "list_trashed_captures" => list_trashed_captures_tool(service, id, &args).await,
        // Mutation tools (ADR-0106): the shared service methods enforce
        // the scopes, so a disabled scope answers isError + scope_disabled
        // here (never -32601 — the tool is known and callable).
        "create_capture" => create_capture_tool(service, id, &args).await,
        "create_task" => create_task_tool(service, id, &args).await,
        "create_collection" => create_collection_tool(service, id, &args).await,
        "update_capture" => update_capture_tool(service, id, &args).await,
        "update_task" => update_task_tool(service, id, &args).await,
        "rename_collection" => rename_collection_tool(service, id, &args).await,
        "restore_capture" => restore_capture_tool(service, id, &args).await,
        "trash_capture" => trash_capture_tool(service, id, &args).await,
        "delete_task" => delete_task_tool(service, id, &args).await,
        "delete_collection" => delete_collection_tool(service, id, &args).await,
        _ => rpc_error(id, INVALID_PARAMS, "invalid params"),
    }
}

async fn list_captures(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let limit = match arg_usize(args, "limit") {
        Err(()) | Ok(Some(0)) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(Some(limit)) => Some(limit.clamp(1, MAX_CAPTURE_LIMIT)),
        Ok(None) => None,
    };
    let cursor = match arg_str(args, "cursor") {
        Ok(cursor) => cursor,
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    if let Some(cursor) = cursor
        && essencia_core::ids::EntityId::parse(cursor).is_err()
    {
        return rpc_error(id, INVALID_PARAMS, "invalid params");
    }
    let kind = match arg_str(args, "kind") {
        Ok(kind) => kind,
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let tag = match arg_str(args, "tag") {
        Ok(tag) => tag,
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let since = match arg_str(args, "since") {
        Ok(since) => since,
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    // Unknown kinds are refused up front (-32602) instead of walking
    // the whole DB and returning an empty page.
    if let Some(kind) = kind
        && essencia_core::domain::CaptureKind::parse(kind).is_none()
    {
        return rpc_error(id, INVALID_PARAMS, "invalid params");
    }
    let query = CapturesQuery {
        limit,
        cursor,
        kind,
        tag,
        since,
    };
    match service.list_captures(query).await {
        Ok(page) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&page).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn get_capture(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let capture_id = match arg_str(args, "id") {
        Ok(Some(capture_id)) => capture_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.get_capture(capture_id).await {
        Ok(detail) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&detail).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn list_tasks(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let status = match arg_str(args, "status") {
        Ok(Some(status)) if matches!(status, "pending" | "done" | "all") => Some(status),
        Ok(Some(_)) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(None) => None,
    };
    let capture_id = match arg_str(args, "capture_id") {
        Ok(Some(raw)) => {
            if essencia_core::ids::EntityId::parse(raw).is_err() {
                return rpc_error(id, INVALID_PARAMS, "invalid params");
            }
            Some(raw)
        }
        Ok(None) => None,
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let limit = match arg_usize(args, "limit") {
        Err(()) | Ok(Some(0)) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(Some(limit)) => Some(limit.clamp(1, MAX_TASK_LIMIT)),
        Ok(None) => None,
    };
    let query = TasksQuery {
        status,
        capture_id,
        limit,
    };
    match service.list_tasks(query).await {
        // structuredContent must always be a JSON object: wrap the
        // task list as `{ "items": [...] }` (never a bare array).
        Ok(tasks) => rpc_result(id, tool_result(&json!({ "items": tasks }))),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn search(service: Arc<LocalApiService>, id: Value, args: &Value) -> Response<Full<Bytes>> {
    let q = match arg_str(args, "q") {
        Ok(Some(q)) => q,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let scope = match arg_str(args, "scope") {
        Ok(Some(scope)) if matches!(scope, "all" | "captures" | "tasks") => Some(scope),
        Ok(Some(_)) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(None) => None,
    };
    let limit = match arg_usize(args, "limit") {
        Err(()) | Ok(Some(0)) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(Some(limit)) => Some(limit.clamp(1, MAX_SEARCH_LIMIT)),
        Ok(None) => None,
    };
    let query = SearchQuery {
        q: Some(q),
        scope,
        limit,
    };
    match service.search(query).await {
        Ok(result) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&result).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

/// `get_blob`: metadata by default; `inline_base64: true` embeds the
/// bytes (image content block for `image/*`); oversized payloads come
/// back `isError: true` with the REST path.
async fn get_blob(service: Arc<LocalApiService>, id: Value, args: &Value) -> Response<Full<Bytes>> {
    let hash = match arg_str(args, "hash") {
        Ok(Some(hash)) => hash,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let inline = match arg_bool(args, "inline_base64") {
        Ok(inline) => inline.unwrap_or(false),
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    if !inline {
        return match service.blob_meta(hash).await {
            Ok(meta) => rpc_result(
                id,
                tool_result(&serde_json::to_value(&meta).unwrap_or(Value::Null)),
            ),
            Err(err) => tool_error_response(id, &err),
        };
    }
    match service.blob_inline(hash).await {
        Ok(InlineBlob::Data { base64, meta }) => {
            let meta_value = serde_json::to_value(&meta).unwrap_or(Value::Null);
            let content = if meta.mime_type.starts_with("image/") {
                json!([
                    { "type": "image", "data": base64, "mimeType": meta.mime_type },
                    { "type": "text", "text": serde_json::to_string_pretty(&meta_value).unwrap_or_else(|_| meta_value.to_string()) },
                ])
            } else {
                let mut with_bytes = meta_value.clone();
                if let Some(object) = with_bytes.as_object_mut() {
                    object.insert("base64".to_string(), Value::String(base64));
                }
                json!([{
                    "type": "text",
                    "text": serde_json::to_string_pretty(&with_bytes).unwrap_or_else(|_| with_bytes.to_string()),
                }])
            };
            rpc_result(
                id,
                json!({
                    "resultType": "complete",
                    "content": content,
                    "structuredContent": meta_value,
                    "isError": false,
                }),
            )
        }
        Ok(InlineBlob::TooLarge { meta }) => {
            let meta_value = serde_json::to_value(&meta).unwrap_or(Value::Null);
            let message = format!(
                "blob exceeds the inline limit; fetch it via REST {}",
                meta.rest_path
            );
            rpc_result(
                id,
                json!({
                    "resultType": "complete",
                    "content": [{ "type": "text", "text": message }],
                    "structuredContent": {
                        "error": "blob_too_large",
                        "message": message,
                        "rest_path": meta.rest_path,
                        "meta": meta_value,
                    },
                    "isError": true,
                }),
            )
        }
        Err(err) => tool_error_response(id, &err),
    }
}

async fn get_stats(service: Arc<LocalApiService>, id: Value) -> Response<Full<Bytes>> {
    match service.stats().await {
        Ok(stats) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&stats).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn list_collections_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let limit = match arg_usize(args, "limit") {
        Err(()) | Ok(Some(0)) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(value) => value,
    };
    match service.list_collections(limit).await {
        Ok(collections) => rpc_result(id, tool_result(&json!({ "items": collections }))),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn list_trashed_captures_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let limit = match arg_usize(args, "limit") {
        Err(()) | Ok(Some(0)) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
        Ok(value) => value,
    };
    match service.list_trashed_captures(limit).await {
        Ok(items) => rpc_result(id, tool_result(&json!({ "items": items }))),
        Err(err) => tool_error_response(id, &err),
    }
}

/// Typed-input tools: a structurally wrong `arguments` payload (e.g.
/// `tags: "x"`) is a hard `-32602`, never a silent default.
fn deserialize_args<T: serde::de::DeserializeOwned>(
    id: &Value,
    args: &Value,
) -> Result<T, Response<Full<Bytes>>> {
    serde_json::from_value(args.clone())
        .map_err(|_| rpc_error(id.clone(), INVALID_PARAMS, "invalid params"))
}

async fn create_capture_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let input: CreateCaptureInput = match deserialize_args(&id, args) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.create_capture(input).await {
        Ok(detail) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&detail).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn create_task_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let input: CreateTaskInput = match deserialize_args(&id, args) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.create_task(input).await {
        Ok(task) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&task).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn create_collection_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let name = match arg_str(args, "name") {
        Ok(Some(name)) => name,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.create_collection(name).await {
        Ok(collection) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&collection).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn update_capture_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let capture_id = match arg_str(args, "id") {
        Ok(Some(capture_id)) => capture_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let input: UpdateCaptureInput = match deserialize_args(&id, args) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.update_capture(capture_id, input).await {
        Ok(detail) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&detail).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn update_task_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let task_id = match arg_str(args, "id") {
        Ok(Some(task_id)) => task_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let input: UpdateTaskInput = match deserialize_args(&id, args) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.update_task(task_id, input).await {
        Ok(task) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&task).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn rename_collection_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let collection_id = match arg_str(args, "id") {
        Ok(Some(collection_id)) => collection_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    let name = match arg_str(args, "name") {
        Ok(Some(name)) => name,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.rename_collection(collection_id, name).await {
        Ok(collection) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&collection).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn restore_capture_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let capture_id = match arg_str(args, "id") {
        Ok(Some(capture_id)) => capture_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.restore_capture(capture_id).await {
        Ok(detail) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&detail).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn trash_capture_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let capture_id = match arg_str(args, "id") {
        Ok(Some(capture_id)) => capture_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.trash_capture(capture_id).await {
        Ok(result) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&result).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn delete_task_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let task_id = match arg_str(args, "id") {
        Ok(Some(task_id)) => task_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.delete_task(task_id).await {
        Ok(result) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&result).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

async fn delete_collection_tool(
    service: Arc<LocalApiService>,
    id: Value,
    args: &Value,
) -> Response<Full<Bytes>> {
    let collection_id = match arg_str(args, "id") {
        Ok(Some(collection_id)) => collection_id,
        Ok(None) | Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    match service.delete_collection(collection_id).await {
        Ok(result) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&result).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
}

/// Map an [`ApiError`] onto an `isError: true` tool result. Scope
/// errors add `required_scope` (same field as the REST body).
fn tool_error_response(id: Value, err: &ApiError) -> Response<Full<Bytes>> {
    let mut structured = json!({ "error": err.code(), "message": err.message() });
    if let Some(scope) = err.required_scope()
        && let Some(object) = structured.as_object_mut()
    {
        object.insert("required_scope".to_string(), json!(scope));
    }
    let result = json!({
        "resultType": "complete",
        "content": [{ "type": "text", "text": err.message() }],
        "structuredContent": structured,
        "isError": true,
    });
    rpc_result(id, result)
}

/// Strict argument readers: a present value of the wrong type is a
/// hard `-32602` (`Err`), never a silent "absent". JSON `null` counts
/// as absent (consistent with optional `arguments`).
fn arg_str<'a>(args: &'a Value, name: &str) -> Result<Option<&'a str>, ()> {
    match args.get(name) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(value)) => Ok(Some(value)),
        Some(_) => Err(()),
    }
}

fn arg_usize(args: &Value, name: &str) -> Result<Option<usize>, ()> {
    match args.get(name) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::Number(number)) => number
            .as_u64()
            .and_then(|value| usize::try_from(value).ok())
            .map(Some)
            .ok_or(()),
        Some(_) => Err(()),
    }
}

fn arg_bool(args: &Value, name: &str) -> Result<Option<bool>, ()> {
    match args.get(name) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::Bool(value)) => Ok(Some(*value)),
        Some(_) => Err(()),
    }
}
