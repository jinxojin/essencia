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
use crate::query::{
    CapturesQuery, InlineBlob, LocalApiService, MAX_CAPTURE_LIMIT, MAX_SEARCH_LIMIT,
    MAX_TASK_LIMIT, SearchQuery, TasksQuery,
};
use crate::sanitize_client_label;

#[path = "mcp_schema.rs"]
mod mcp_schema;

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

/// Client label used when neither `params.clientInfo.name` nor the
/// `User-Agent` header yields one (ADR-0108 phase 1).
const MCP_CLIENT_FALLBACK: &str = "MCP client";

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

/// Handle one `POST /mcp` request. Non-POST methods are refused with
/// `405` + `Allow: POST` before the body is even read. `user_agent` is
/// the raw request header, read by the router only after the Origin +
/// Bearer guards passed (this function is post-auth by construction);
/// it is sanitized at the observer fire point (ADR-0108 phase 1).
pub async fn handle(
    service: Arc<LocalApiService>,
    method: &Method,
    protocol_header: Option<&str>,
    user_agent: Option<&str>,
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

    // Post-auth client activity (ADR-0108 phase 1): one notification
    // per dispatched MCP request, strictly after envelope +
    // protocol-version validation — parse/envelope/protocol errors and
    // all pre-auth failures never fire. `initialize` prefers the
    // client-declared name; everything else uses the User-Agent.
    if let Some(observer) = &service.client_observer {
        let name = if rpc_method == "initialize" {
            params
                .get("clientInfo")
                .and_then(|info| info.get("name"))
                .and_then(Value::as_str)
                .map(|raw| sanitize_client_label(raw, MCP_CLIENT_FALLBACK))
                .unwrap_or_else(|| {
                    sanitize_client_label(user_agent.unwrap_or(""), MCP_CLIENT_FALLBACK)
                })
        } else {
            sanitize_client_label(user_agent.unwrap_or(""), MCP_CLIENT_FALLBACK)
        };
        observer.on_client_activity(&name, "mcp");
    }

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
                "tools": mcp_schema::tool_definitions(&service),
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
    match dispatch_tool(service, id, params).await {
        Ok(response) | Err(response) => response,
    }
}

async fn dispatch_tool(
    service: Arc<LocalApiService>,
    id: Value,
    params: &Value,
) -> Result<Response<Full<Bytes>>, Response<Full<Bytes>>> {
    let Some(name) = params.get("name").and_then(Value::as_str) else {
        return Err(rpc_error(id, INVALID_PARAMS, "invalid params"));
    };
    // `arguments` is optional; an explicit JSON `null` means "none".
    // Anything else that is not an object is a hard -32602.
    let args = match params.get("arguments") {
        None | Some(Value::Null) => json!({}),
        Some(other) if other.is_object() => other.clone(),
        Some(_) => return Err(rpc_error(id, INVALID_PARAMS, "invalid params")),
    };
    match name {
        "list_captures" => Ok(list_captures(service, id, &args).await),
        "get_capture" => Ok(finish_tool(
            id.clone(),
            service
                .get_capture(required_str(&id, &args, "id")?)
                .await,
        )),
        "list_tasks" => Ok(list_tasks(service, id, &args).await),
        "search" => Ok(search(service, id, &args).await),
        "get_blob" => Ok(get_blob(service, id, &args).await),
        "get_stats" => Ok(finish_tool(id, service.stats().await)),
        "list_collections" => Ok(finish_tool(
            id.clone(),
            service
                .list_collections(arg_limit(&id, &args)?)
                .await
                .map(|collections| json!({ "items": collections })),
        )),
        "list_trashed_captures" => Ok(finish_tool(
            id.clone(),
            service
                .list_trashed_captures(arg_limit(&id, &args)?)
                .await
                .map(|items| json!({ "items": items })),
        )),
        // Mutation tools (ADR-0106): the shared service methods enforce
        // the scopes, so a disabled scope answers isError + scope_disabled
        // here (never -32601 — the tool is known and callable).
        "create_capture" => Ok(finish_tool(
            id.clone(),
            service
                .create_capture(deserialize_args(&id, &args)?)
                .await,
        )),
        "create_task" => Ok(finish_tool(
            id.clone(),
            service.create_task(deserialize_args(&id, &args)?).await,
        )),
        "create_collection" => Ok(finish_tool(
            id.clone(),
            service
                .create_collection(required_str(&id, &args, "name")?)
                .await,
        )),
        "update_capture" => {
            let capture_id = required_str(&id, &args, "id")?;
            let input = deserialize_args(&id, &args)?;
            Ok(finish_tool(
                id,
                service.update_capture(capture_id, input).await,
            ))
        }
        "update_task" => {
            let task_id = required_str(&id, &args, "id")?;
            let input = deserialize_args(&id, &args)?;
            Ok(finish_tool(id, service.update_task(task_id, input).await))
        }
        "rename_collection" => {
            let collection_id = required_str(&id, &args, "id")?;
            let name = required_str(&id, &args, "name")?;
            Ok(finish_tool(
                id,
                service.rename_collection(collection_id, name).await,
            ))
        }
        "restore_capture" => Ok(finish_tool(
            id.clone(),
            service
                .restore_capture(required_str(&id, &args, "id")?)
                .await,
        )),
        "trash_capture" => Ok(finish_tool(
            id.clone(),
            service
                .trash_capture(required_str(&id, &args, "id")?)
                .await,
        )),
        "delete_task" => Ok(finish_tool(
            id.clone(),
            service
                .delete_task(required_str(&id, &args, "id")?)
                .await,
        )),
        "delete_collection" => Ok(finish_tool(
            id.clone(),
            service
                .delete_collection(required_str(&id, &args, "id")?)
                .await,
        )),
        _ => Err(rpc_error(id, INVALID_PARAMS, "invalid params")),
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
    finish_tool(id, service.list_captures(query).await)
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
    // structuredContent must always be a JSON object: wrap the
    // task list as `{ "items": [...] }` (never a bare array).
    finish_tool(
        id,
        service
            .list_tasks(query)
            .await
            .map(|tasks| json!({ "items": tasks })),
    )
}

async fn search(service: Arc<LocalApiService>, id: Value, args: &Value) -> Response<Full<Bytes>> {
    let q = match required_str(&id, args, "q") {
        Ok(value) => value,
        Err(response) => return response,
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
    finish_tool(id, service.search(query).await)
}

/// `get_blob`: metadata by default; `inline_base64: true` embeds the
/// bytes (image content block for `image/*`); oversized payloads come
/// back `isError: true` with the REST path.
async fn get_blob(service: Arc<LocalApiService>, id: Value, args: &Value) -> Response<Full<Bytes>> {
    let hash = match required_str(&id, args, "hash") {
        Ok(value) => value,
        Err(response) => return response,
    };
    let inline = match arg_bool(args, "inline_base64") {
        Ok(inline) => inline.unwrap_or(false),
        Err(()) => return rpc_error(id, INVALID_PARAMS, "invalid params"),
    };
    if !inline {
        return finish_tool(id, service.blob_meta(hash).await);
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

fn arg_limit(id: &Value, args: &Value) -> Result<Option<usize>, Response<Full<Bytes>>> {
    match arg_usize(args, "limit") {
        Err(()) | Ok(Some(0)) => Err(rpc_error(id.clone(), INVALID_PARAMS, "invalid params")),
        Ok(value) => Ok(value),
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

/// Required string argument: absent, JSON `null`, or a wrong-typed
/// value is the same hard `-32602` every handler answered inline
/// before this helper existed.
fn required_str<'a>(
    id: &Value,
    args: &'a Value,
    name: &str,
) -> Result<&'a str, Response<Full<Bytes>>> {
    match arg_str(args, name) {
        Ok(Some(value)) => Ok(value),
        Ok(None) | Err(()) => Err(rpc_error(id.clone(), INVALID_PARAMS, "invalid params")),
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

/// Wrap one tool outcome into its response: `Ok` payloads become the
/// standard complete tool result (pretty text block + structuredContent),
/// `ApiError`s become the `isError: true` response — the exact match
/// every handler repeated inline before this helper existed.
fn finish_tool<T: serde::Serialize>(
    id: Value,
    outcome: Result<T, ApiError>,
) -> Response<Full<Bytes>> {
    match outcome {
        Ok(value) => rpc_result(
            id,
            tool_result(&serde_json::to_value(&value).unwrap_or(Value::Null)),
        ),
        Err(err) => tool_error_response(id, &err),
    }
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
