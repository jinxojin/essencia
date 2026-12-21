//! REST surface: `GET/POST/PATCH/DELETE /v1/...` handlers and the
//! hand-rolled query parser (ADR-0105, extended by ADR-0106). Zero
//! axum: routing, percent-decoded query parsing, and response helpers
//! live here on `hyper` + `http` + `http-body-util` directly.
//!
//! Scope enforcement (ADR-0106) lives in the shared mutation layer
//! (`crate::mutate`): every mutation op checks its opt-in scope first
//! and returns [`ApiError::ScopeDisabled`], rendered here as `403`
//! with the extra `required_scope` field. Every path answers `405`
//! with its own `Allow` list when the method does not fit the shape.

use std::sync::Arc;

use http::{Method, StatusCode};
use http_body_util::Full;
use hyper::Response;
use hyper::body::Bytes;
use serde::Serialize;

use crate::auth;
use crate::dto::ApiError;
use crate::mutate::{CreateCaptureInput, CreateTaskInput, UpdateCaptureInput, UpdateTaskInput};
use crate::query::{
    CapturesQuery, LocalApiService, MAX_CAPTURE_LIMIT, MAX_COLLECTION_LIMIT, MAX_SEARCH_LIMIT,
    MAX_TASK_LIMIT, MAX_TRASH_LIMIT, SearchQuery, TasksQuery,
};

/// Parse a raw query string into decoded `(name, value)` pairs.
/// Percent escapes (`%20`, `%2F`, ...) and `+` (space) are decoded;
/// malformed escapes pass through literally.
pub fn parse_query(raw: &str) -> Vec<(String, String)> {
    raw.split('&')
        .filter(|pair| !pair.is_empty())
        .filter_map(|pair| {
            let (name, value) = pair.split_once('=').unwrap_or((pair, ""));
            if name.is_empty() {
                return None;
            }
            Some((percent_decode(name), percent_decode(value)))
        })
        .collect()
}

/// Percent-decode one component: `%XX` hex escapes and `+` spaces.
fn percent_decode(raw: &str) -> String {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        match bytes[index] {
            b'%' if index + 2 < bytes.len() => match hex_pair(&bytes[index + 1..index + 3]) {
                Some(byte) => {
                    out.push(byte);
                    index += 3;
                }
                None => {
                    out.push(b'%');
                    index += 1;
                }
            },
            b'+' => {
                out.push(b' ');
                index += 1;
            }
            byte => {
                out.push(byte);
                index += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Two ASCII hex digits -> one byte.
fn hex_pair(bytes: &[u8]) -> Option<u8> {
    let high = hex_digit(*bytes.first()?)?;
    let low = hex_digit(*bytes.get(1)?)?;
    Some(high * 16 + low)
}

fn hex_digit(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

/// First value for `name`, if present.
fn param<'a>(query: &'a [(String, String)], name: &str) -> Option<&'a str> {
    query
        .iter()
        .find(|(key, _)| key == name)
        .map(|(_, value)| value.as_str())
}

/// Parse a `limit` param: must be a positive integer, then clamps to
/// the endpoint's cap.
fn parse_limit(raw: &str, max: usize) -> Result<usize, ApiError> {
    let parsed: usize = raw.parse().map_err(|_| ApiError::BadRequest("bad_limit"))?;
    if parsed == 0 {
        return Err(ApiError::BadRequest("bad_limit"));
    }
    Ok(parsed.clamp(1, max))
}

/// `405` + the path's own `Allow` list when `method` does not fit the
/// matched shape; `None` when the method is allowed.
fn method_guard(method: &Method, allow: &[&str]) -> Option<Response<Full<Bytes>>> {
    if allow.contains(&method.as_str()) {
        None
    } else {
        Some(auth::method_not_allowed(&allow.join(", ")))
    }
}

/// Dispatch one already-authenticated `/v1/...` request. The body is
/// already read under the 256 KiB cap for POST/PATCH (empty bytes for
/// GET/DELETE) by the router.
pub async fn route(
    service: Arc<LocalApiService>,
    method: &Method,
    path: &str,
    query: &[(String, String)],
    body: Bytes,
) -> Response<Full<Bytes>> {
    if path == "/v1/health" {
        if let Some(response) = method_guard(method, &["GET"]) {
            return response;
        }
        return health(&service);
    }
    if path == "/v1/stats" {
        if let Some(response) = method_guard(method, &["GET"]) {
            return response;
        }
        return stats(&service).await;
    }
    if path == "/v1/captures" {
        if let Some(response) = method_guard(method, &["GET", "POST"]) {
            return response;
        }
        if *method == Method::GET {
            return list_captures(&service, query).await;
        }
        return create_capture(&service, &body).await;
    }
    if path == "/v1/tasks" {
        if let Some(response) = method_guard(method, &["GET", "POST"]) {
            return response;
        }
        if *method == Method::GET {
            return list_tasks(&service, query).await;
        }
        return create_task(&service, &body).await;
    }
    if path == "/v1/collections" {
        if let Some(response) = method_guard(method, &["GET", "POST"]) {
            return response;
        }
        if *method == Method::GET {
            return list_collections(&service, query).await;
        }
        return create_collection(&service, &body).await;
    }
    if path == "/v1/trash" {
        if let Some(response) = method_guard(method, &["GET"]) {
            return response;
        }
        return list_trashed(&service, query).await;
    }
    if path == "/v1/search" {
        if let Some(response) = method_guard(method, &["GET"]) {
            return response;
        }
        return search(&service, query).await;
    }
    // Nested extras (`/v1/blobs/a/b`, `/v1/captures/a/b`) are not
    // routable shapes: 404, never a path-traversal probe into the
    // blob dir or the id gate.
    if let Some(rest) = path.strip_prefix("/v1/captures/") {
        if let Some(id) = rest.strip_suffix("/restore") {
            if id.contains('/') {
                return error_response(&ApiError::NotFound);
            }
            if let Some(response) = method_guard(method, &["POST"]) {
                return response;
            }
            return restore_capture(&service, id).await;
        }
        if rest.contains('/') {
            return error_response(&ApiError::NotFound);
        }
        if let Some(response) = method_guard(method, &["GET", "PATCH", "DELETE"]) {
            return response;
        }
        match *method {
            Method::GET => return get_capture(&service, rest).await,
            Method::PATCH => return update_capture(&service, rest, &body).await,
            _ => return trash_capture(&service, rest).await,
        }
    }
    if let Some(rest) = path.strip_prefix("/v1/tasks/") {
        if rest.contains('/') {
            return error_response(&ApiError::NotFound);
        }
        if let Some(response) = method_guard(method, &["PATCH", "DELETE"]) {
            return response;
        }
        match *method {
            Method::PATCH => return update_task(&service, rest, &body).await,
            _ => return delete_task(&service, rest).await,
        }
    }
    if let Some(rest) = path.strip_prefix("/v1/collections/") {
        if rest.contains('/') {
            return error_response(&ApiError::NotFound);
        }
        if let Some(response) = method_guard(method, &["PATCH", "DELETE"]) {
            return response;
        }
        match *method {
            Method::PATCH => return rename_collection(&service, rest, &body).await,
            _ => return delete_collection(&service, rest).await,
        }
    }
    if let Some(hash) = path.strip_prefix("/v1/blobs/") {
        if hash.contains('/') {
            return error_response(&ApiError::NotFound);
        }
        if let Some(response) = method_guard(method, &["GET"]) {
            return response;
        }
        return blob(&service, hash).await;
    }
    error_response(&ApiError::NotFound)
}

/// Liveness + scope summary: no workspace access, always `200`. The
/// `read_only` flag and enabled `scopes` let clients see exactly what
/// the server will accept before trying (ADR-0106).
fn health(service: &Arc<LocalApiService>) -> Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::OK,
        &serde_json::json!({
            "status": "ok",
            "read_only": service.scopes.read_only(),
            "scopes": service.scopes.enabled(),
        })
        .to_string(),
    )
}

async fn stats(service: &Arc<LocalApiService>) -> Response<Full<Bytes>> {
    match service.stats().await {
        Ok(stats) => json_value(StatusCode::OK, &stats),
        Err(err) => error_response(&err),
    }
}

async fn list_captures(
    service: &Arc<LocalApiService>,
    query: &[(String, String)],
) -> Response<Full<Bytes>> {
    let limit = match param(query, "limit") {
        Some(raw) => match parse_limit(raw, MAX_CAPTURE_LIMIT) {
            Ok(limit) => Some(limit),
            Err(err) => return error_response(&err),
        },
        None => None,
    };
    if let Some(raw) = param(query, "cursor")
        && essencia_core::ids::EntityId::parse(raw).is_err()
    {
        return error_response(&ApiError::BadRequest("bad_cursor"));
    }
    let parsed = CapturesQuery {
        limit,
        cursor: param(query, "cursor"),
        kind: param(query, "kind"),
        tag: param(query, "tag"),
        since: param(query, "since"),
    };
    match service.list_captures(parsed).await {
        Ok(page) => json_value(StatusCode::OK, &page),
        Err(err) => error_response(&err),
    }
}

async fn get_capture(service: &Arc<LocalApiService>, id: &str) -> Response<Full<Bytes>> {
    match service.get_capture(id).await {
        Ok(detail) => json_value(StatusCode::OK, &detail),
        Err(err) => error_response(&err),
    }
}

async fn list_tasks(
    service: &Arc<LocalApiService>,
    query: &[(String, String)],
) -> Response<Full<Bytes>> {
    let status = param(query, "status");
    if let Some(status) = status
        && !matches!(status, "pending" | "done" | "all")
    {
        return error_response(&ApiError::BadRequest("bad_status"));
    }
    if let Some(raw) = param(query, "capture_id")
        && essencia_core::ids::EntityId::parse(raw).is_err()
    {
        return error_response(&ApiError::BadRequest("bad_capture_id"));
    }
    let limit = match param(query, "limit") {
        Some(raw) => match parse_limit(raw, MAX_TASK_LIMIT) {
            Ok(limit) => Some(limit),
            Err(err) => return error_response(&err),
        },
        None => None,
    };
    let parsed = TasksQuery {
        status,
        capture_id: param(query, "capture_id"),
        limit,
    };
    match service.list_tasks(parsed).await {
        // Always a JSON object (`{ "items": [...] }`), never a bare
        // array — the same envelope the MCP `list_tasks` tool serves.
        Ok(tasks) => json_value(StatusCode::OK, &serde_json::json!({ "items": tasks })),
        Err(err) => error_response(&err),
    }
}

async fn list_collections(
    service: &Arc<LocalApiService>,
    query: &[(String, String)],
) -> Response<Full<Bytes>> {
    let limit = match param(query, "limit") {
        Some(raw) => match parse_limit(raw, MAX_COLLECTION_LIMIT) {
            Ok(limit) => Some(limit),
            Err(err) => return error_response(&err),
        },
        None => None,
    };
    match service.list_collections(limit).await {
        Ok(collections) => json_value(StatusCode::OK, &serde_json::json!({ "items": collections })),
        Err(err) => error_response(&err),
    }
}

async fn list_trashed(
    service: &Arc<LocalApiService>,
    query: &[(String, String)],
) -> Response<Full<Bytes>> {
    let limit = match param(query, "limit") {
        Some(raw) => match parse_limit(raw, MAX_TRASH_LIMIT) {
            Ok(limit) => Some(limit),
            Err(err) => return error_response(&err),
        },
        None => None,
    };
    match service.list_trashed_captures(limit).await {
        Ok(items) => json_value(StatusCode::OK, &serde_json::json!({ "items": items })),
        Err(err) => error_response(&err),
    }
}

async fn search(
    service: &Arc<LocalApiService>,
    query: &[(String, String)],
) -> Response<Full<Bytes>> {
    if let Some(scope) = param(query, "scope")
        && !matches!(scope, "all" | "captures" | "tasks")
    {
        return error_response(&ApiError::BadRequest("bad_scope"));
    }
    let limit = match param(query, "limit") {
        Some(raw) => match parse_limit(raw, MAX_SEARCH_LIMIT) {
            Ok(limit) => Some(limit),
            Err(err) => return error_response(&err),
        },
        None => None,
    };
    let parsed = SearchQuery {
        q: param(query, "q"),
        scope: param(query, "scope"),
        limit,
    };
    match service.search(parsed).await {
        Ok(result) => json_value(StatusCode::OK, &result),
        Err(err) => error_response(&err),
    }
}

/// Blob streaming: exact stored bytes, sniffed MIME, and immutable
/// caching (content-addressed — the bytes behind a hash never change).
async fn blob(service: &Arc<LocalApiService>, hash: &str) -> Response<Full<Bytes>> {
    match service.resolve_blob(hash).await {
        Ok(found) => auth::bytes_response(
            StatusCode::OK,
            found.mime_type,
            Bytes::from(found.bytes),
            "private, max-age=31536000, immutable",
        ),
        Err(err) => error_response(&err),
    }
}

// ---------------------------------------------------------------------
// Mutable handlers (ADR-0106). Scope enforcement happens inside the
// service methods; `scope_disabled` renders as 403 + required_scope.
// ---------------------------------------------------------------------

/// Deserialize a POST/PATCH JSON body; malformed bodies are `400`.
fn json_input<T: serde::de::DeserializeOwned>(body: &Bytes) -> Result<T, Response<Full<Bytes>>> {
    serde_json::from_slice(body).map_err(|_| error_response(&ApiError::BadRequest("bad_json")))
}

async fn create_capture(service: &Arc<LocalApiService>, body: &Bytes) -> Response<Full<Bytes>> {
    let input: CreateCaptureInput = match json_input(body) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.create_capture(input).await {
        Ok(detail) => json_value(StatusCode::CREATED, &detail),
        Err(err) => error_response(&err),
    }
}

async fn create_task(service: &Arc<LocalApiService>, body: &Bytes) -> Response<Full<Bytes>> {
    let input: CreateTaskInput = match json_input(body) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.create_task(input).await {
        Ok(task) => json_value(StatusCode::CREATED, &task),
        Err(err) => error_response(&err),
    }
}

async fn create_collection(service: &Arc<LocalApiService>, body: &Bytes) -> Response<Full<Bytes>> {
    #[derive(serde::Deserialize)]
    struct Body {
        #[serde(default)]
        name: Option<String>,
    }
    let input: Body = match json_input(body) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service
        .create_collection(input.name.as_deref().unwrap_or(""))
        .await
    {
        Ok(collection) => json_value(StatusCode::CREATED, &collection),
        Err(err) => error_response(&err),
    }
}

async fn update_capture(
    service: &Arc<LocalApiService>,
    id: &str,
    body: &Bytes,
) -> Response<Full<Bytes>> {
    let input: UpdateCaptureInput = match json_input(body) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.update_capture(id, input).await {
        Ok(detail) => json_value(StatusCode::OK, &detail),
        Err(err) => error_response(&err),
    }
}

async fn update_task(
    service: &Arc<LocalApiService>,
    id: &str,
    body: &Bytes,
) -> Response<Full<Bytes>> {
    let input: UpdateTaskInput = match json_input(body) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service.update_task(id, input).await {
        Ok(task) => json_value(StatusCode::OK, &task),
        Err(err) => error_response(&err),
    }
}

async fn rename_collection(
    service: &Arc<LocalApiService>,
    id: &str,
    body: &Bytes,
) -> Response<Full<Bytes>> {
    #[derive(serde::Deserialize)]
    struct Body {
        #[serde(default)]
        name: Option<String>,
    }
    let input: Body = match json_input(body) {
        Ok(input) => input,
        Err(response) => return response,
    };
    match service
        .rename_collection(id, input.name.as_deref().unwrap_or(""))
        .await
    {
        Ok(collection) => json_value(StatusCode::OK, &collection),
        Err(err) => error_response(&err),
    }
}

async fn restore_capture(service: &Arc<LocalApiService>, id: &str) -> Response<Full<Bytes>> {
    match service.restore_capture(id).await {
        Ok(detail) => json_value(StatusCode::OK, &detail),
        Err(err) => error_response(&err),
    }
}

async fn trash_capture(service: &Arc<LocalApiService>, id: &str) -> Response<Full<Bytes>> {
    match service.trash_capture(id).await {
        Ok(result) => json_value(StatusCode::OK, &result),
        Err(err) => error_response(&err),
    }
}

async fn delete_task(service: &Arc<LocalApiService>, id: &str) -> Response<Full<Bytes>> {
    match service.delete_task(id).await {
        Ok(result) => json_value(StatusCode::OK, &result),
        Err(err) => error_response(&err),
    }
}

async fn delete_collection(service: &Arc<LocalApiService>, id: &str) -> Response<Full<Bytes>> {
    match service.delete_collection(id).await {
        Ok(result) => json_value(StatusCode::OK, &result),
        Err(err) => error_response(&err),
    }
}

/// Serialize a DTO and answer with it; serialization failure is the
/// opaque `500`.
fn json_value(status: StatusCode, value: &impl Serialize) -> Response<Full<Bytes>> {
    match serde_json::to_string(value) {
        Ok(body) => auth::json_response(status, &body),
        Err(_) => error_response(&ApiError::Internal),
    }
}

/// Render an [`ApiError`] as the shared `{error, message}` JSON body
/// (scope errors add `required_scope`).
fn error_response(err: &ApiError) -> Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::from_u16(err.status()).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR),
        &err.json_body(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn query_parsing_decodes_escapes_and_plus() {
        let pairs = parse_query("q=hello%20world&tag=a+b&since=2026-12-01T00%3A00%3A00");
        assert_eq!(
            pairs,
            vec![
                ("q".to_string(), "hello world".to_string()),
                ("tag".to_string(), "a b".to_string()),
                ("since".to_string(), "2026-12-01T00:00:00".to_string()),
            ]
        );
        assert!(parse_query("").is_empty());
        assert!(parse_query("&&").is_empty());
        // Malformed escapes stay literal rather than erroring.
        assert_eq!(
            parse_query("q=100%"),
            vec![("q".to_string(), "100%".to_string())]
        );
    }

    #[test]
    fn method_guard_matches_the_path_allow_list() {
        assert!(method_guard(&Method::GET, &["GET", "POST"]).is_none());
        assert!(method_guard(&Method::POST, &["GET", "POST"]).is_none());
        let rejected = method_guard(&Method::DELETE, &["GET", "POST"]).expect("405 expected");
        assert_eq!(rejected.status(), StatusCode::METHOD_NOT_ALLOWED);
        assert_eq!(rejected.headers()[http::header::ALLOW], "GET, POST");
    }
}
