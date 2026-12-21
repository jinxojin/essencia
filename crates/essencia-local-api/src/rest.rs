//! REST surface: `GET /v1/...` handlers and the hand-rolled query
//! parser (ADR-0105). Zero axum: routing, percent-decoded query
//! parsing, and response helpers live here on `hyper` + `http` +
//! `http-body-util` directly.

use std::sync::Arc;

use http::{Method, StatusCode};
use http_body_util::Full;
use hyper::Response;
use hyper::body::Bytes;

use crate::auth;
use crate::dto::ApiError;
use crate::query::{
    CapturesQuery, LocalApiService, MAX_CAPTURE_LIMIT, MAX_SEARCH_LIMIT, MAX_TASK_LIMIT,
    SearchQuery, TasksQuery,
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

/// Dispatch one already-authenticated `GET /v1/...` request.
pub async fn route(
    service: Arc<LocalApiService>,
    method: &Method,
    path: &str,
    query: &[(String, String)],
) -> Response<Full<Bytes>> {
    if method != Method::GET {
        return auth::method_not_allowed("GET");
    }
    if path == "/v1/health" {
        return health();
    }
    if path == "/v1/stats" {
        return stats(&service).await;
    }
    if path == "/v1/captures" {
        return list_captures(&service, query).await;
    }
    if path == "/v1/tasks" {
        return list_tasks(&service, query).await;
    }
    if path == "/v1/search" {
        return search(&service, query).await;
    }
    // Nested extras (`/v1/blobs/a/b`, `/v1/captures/a/b`) are not
    // routable shapes: 404, never a path-traversal probe into the
    // blob dir or the id gate.
    if let Some(id) = path.strip_prefix("/v1/captures/") {
        if id.contains('/') {
            return error_response(&ApiError::NotFound);
        }
        return get_capture(&service, id).await;
    }
    if let Some(hash) = path.strip_prefix("/v1/blobs/") {
        if hash.contains('/') {
            return error_response(&ApiError::NotFound);
        }
        return blob(&service, hash).await;
    }
    error_response(&ApiError::NotFound)
}

/// Liveness: no workspace access, always `200 {"status":"ok"}`.
fn health() -> Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::OK,
        &serde_json::json!({ "status": "ok" }).to_string(),
    )
}

async fn stats(service: &Arc<LocalApiService>) -> Response<Full<Bytes>> {
    match service.stats().await {
        Ok(stats) => match serde_json::to_string(&stats) {
            Ok(body) => auth::json_response(StatusCode::OK, &body),
            Err(_) => error_response(&ApiError::Internal),
        },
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
        Ok(page) => match serde_json::to_string(&page) {
            Ok(body) => auth::json_response(StatusCode::OK, &body),
            Err(_) => error_response(&ApiError::Internal),
        },
        Err(err) => error_response(&err),
    }
}

async fn get_capture(service: &Arc<LocalApiService>, id: &str) -> Response<Full<Bytes>> {
    match service.get_capture(id).await {
        Ok(detail) => match serde_json::to_string(&detail) {
            Ok(body) => auth::json_response(StatusCode::OK, &body),
            Err(_) => error_response(&ApiError::Internal),
        },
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
        Ok(tasks) => match serde_json::to_string(&serde_json::json!({ "items": tasks })) {
            Ok(body) => auth::json_response(StatusCode::OK, &body),
            Err(_) => error_response(&ApiError::Internal),
        },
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
        Ok(result) => match serde_json::to_string(&result) {
            Ok(body) => auth::json_response(StatusCode::OK, &body),
            Err(_) => error_response(&ApiError::Internal),
        },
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

/// Render an [`ApiError`] as the shared `{error, message}` JSON body.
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
}
