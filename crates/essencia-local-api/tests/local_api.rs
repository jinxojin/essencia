//! End-to-end TCP tests for the local API + MCP endpoint (ADR-0105).
//!
//! Every test binds a real listener on `127.0.0.1:0` and speaks real
//! HTTP/1.1 over `tokio::net::TcpStream` (hyper client handshake) —
//! no mocked transports, no `reqwest`.

use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;

use base64::Engine as _;
use http::{Method, StatusCode, header};
use http_body_util::{BodyExt, Full};
use hyper::body::Bytes;
use hyper::client::conn::http1;
use hyper_util::rt::TokioIo;
use serde_json::{Value, json};
use tokio::net::TcpStream;

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, CaptureKind, SyncStamp, Task, TaskStatus};
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::workspace::Workspace;
use essencia_local_api::{
    ClientActivityObserver, LocalApiConfig, LocalApiError, LocalApiServer,
    mutate::{MutationKind, MutationObserver},
    sanitize_client_label,
    scopes::LocalApiScopes,
};

const TOKEN: &str = "test-token-1234567890";

/// One capture row; when `blob` is given, its content hash becomes the
/// capture's `image_asset` (the caller writes the file itself).
fn fixture(title: &str, body: &str, kind: CaptureKind, blob: Option<Vec<u8>>) -> Capture {
    let mut capture = Capture::note(title, body, SyncStamp::legacy());
    capture.kind = kind;
    if let Some(bytes) = &blob {
        capture.image_asset = Some(essencia_core::crypto::content_hash(bytes));
    }
    capture
}

/// A fresh in-memory workspace.
fn workspace() -> Arc<Workspace> {
    Workspace::new(
        essencia_core::store::Database::open_in_memory().unwrap(),
        DeviceId::generate(),
        VaultKey::generate(),
    )
    .unwrap()
}

fn save(ws: &Arc<Workspace>, capture: &Capture) {
    ws.with(|db, _| db.upsert_capture(capture))
        .expect("workspace lock")
        .expect("upsert capture");
}

fn save_task(ws: &Arc<Workspace>, task: &Task) {
    ws.with(|db, _| db.upsert_task(task))
        .expect("workspace lock")
        .expect("upsert task");
}

fn task(title: &str, due_label: &str, status: TaskStatus, capture_id: Option<EntityId>) -> Task {
    Task {
        id: EntityId::new(),
        source_id: "local".to_string(),
        title: title.to_string(),
        due_at: None,
        due_label: due_label.to_string(),
        status,
        capture_id,
        stamp: SyncStamp::legacy(),
    }
}

/// Unique temp blob directory, removed on drop.
struct TempBlobDir(PathBuf);

impl TempBlobDir {
    fn new() -> Self {
        let dir = std::env::temp_dir().join(format!(
            "essencia-local-api-test-{}-{}",
            std::process::id(),
            EntityId::new()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        Self(dir)
    }

    fn path(&self) -> PathBuf {
        self.0.clone()
    }

    fn write(&self, hash: &str, bytes: &[u8]) {
        std::fs::write(self.0.join(hash), bytes).unwrap();
    }
}

impl Drop for TempBlobDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Minimal PNG magic + payload (sniffable, arbitrary bytes).
fn png_blob() -> Vec<u8> {
    let mut bytes = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    bytes.extend_from_slice(b"png-payload-bytes");
    bytes
}

/// Minimal WAV magic + payload.
fn wav_blob() -> Vec<u8> {
    let mut bytes = b"RIFFAAAAWAVE".to_vec();
    bytes.extend_from_slice(b"fmt -chunk-data");
    bytes
}

/// Start a server over `ws` with the default token.
async fn start(ws: Arc<Workspace>, blob_dir: PathBuf) -> LocalApiServer {
    start_scoped(
        ws,
        blob_dir,
        TOKEN,
        2 * 1024 * 1024,
        LocalApiScopes::default(),
        None,
    )
    .await
}

async fn start_with(
    ws: Arc<Workspace>,
    blob_dir: PathBuf,
    token: &str,
    max_inline: usize,
) -> LocalApiServer {
    start_scoped(
        ws,
        blob_dir,
        token,
        max_inline,
        LocalApiScopes::default(),
        None,
    )
    .await
}

/// Full harness: scopes + observer explicit (ADR-0106 tests).
async fn start_scoped(
    ws: Arc<Workspace>,
    blob_dir: PathBuf,
    token: &str,
    max_inline: usize,
    scopes: LocalApiScopes,
    observer: Option<Arc<dyn MutationObserver>>,
) -> LocalApiServer {
    let config = LocalApiConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        bearer_token: token.to_string(),
        blob_dir,
        max_inline_blob_bytes: max_inline,
        scopes,
        observer,
        client_observer: None,
    };
    LocalApiServer::start(ws, config).await.unwrap()
}

/// Start a server with a client-activity observer registered (ADR-0108
/// phase 1 tests); scopes stay at the v1 read-only default.
async fn start_with_client_observer(
    ws: Arc<Workspace>,
    blob_dir: PathBuf,
    client_observer: Arc<dyn ClientActivityObserver>,
) -> LocalApiServer {
    let config = LocalApiConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        bearer_token: TOKEN.to_string(),
        blob_dir,
        max_inline_blob_bytes: 2 * 1024 * 1024,
        scopes: LocalApiScopes::default(),
        observer: None,
        client_observer: Some(client_observer),
    };
    LocalApiServer::start(ws, config).await.unwrap()
}

/// REST helper: one request with a JSON body on the given method.
async fn json_request(
    addr: SocketAddr,
    method: Method,
    path: &str,
    body: Value,
) -> hyper::Response<Full<Bytes>> {
    request(
        addr,
        hyper::Request::builder()
            .method(method)
            .uri(path)
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Full::new(Bytes::from(body.to_string())))
            .unwrap(),
    )
    .await
}

/// REST helper: a bodyless request on the given method.
async fn bare_request(
    addr: SocketAddr,
    method: Method,
    path: &str,
) -> hyper::Response<Full<Bytes>> {
    request(
        addr,
        hyper::Request::builder()
            .method(method)
            .uri(path)
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .body(Full::new(Bytes::new()))
            .unwrap(),
    )
    .await
}

/// One real HTTP/1.1 request over a fresh TCP connection.
async fn request(
    addr: SocketAddr,
    req: hyper::Request<Full<Bytes>>,
) -> hyper::Response<Full<Bytes>> {
    let stream = TcpStream::connect(addr).await.expect("connect");
    let (mut conn, drive) = http1::handshake(TokioIo::new(stream))
        .await
        .expect("handshake");
    // The connection future must be driven concurrently with the send.
    let drive = tokio::spawn(async {
        let _ = drive.await;
    });
    let response = conn.send_request(req).await.expect("send");
    let (parts, body) = response.into_parts();
    let bytes = body.collect().await.unwrap().to_bytes();
    drop(conn);
    let _ = drive.await;
    hyper::Response::from_parts(parts, Full::new(bytes))
}

/// GET with the default bearer token.
async fn get(addr: SocketAddr, path: &str) -> hyper::Response<Full<Bytes>> {
    request(
        addr,
        hyper::Request::get(path)
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .body(Full::new(Bytes::new()))
            .unwrap(),
    )
    .await
}

/// GET without any Authorization header.
async fn get_anon(addr: SocketAddr, path: &str) -> hyper::Response<Full<Bytes>> {
    request(
        addr,
        hyper::Request::get(path)
            .body(Full::new(Bytes::new()))
            .unwrap(),
    )
    .await
}

/// POST /mcp with the default token; optional protocol header + extra
/// headers; body is the raw JSON text.
async fn mcp_post(
    addr: SocketAddr,
    body: &str,
    protocol: Option<&str>,
) -> hyper::Response<Full<Bytes>> {
    let mut builder = hyper::Request::post("/mcp")
        .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
        .header(header::CONTENT_TYPE, "application/json");
    if let Some(protocol) = protocol {
        builder = builder.header("MCP-Protocol-Version", protocol);
    }
    request(
        addr,
        builder
            .body(Full::new(Bytes::from(body.to_string())))
            .unwrap(),
    )
    .await
}

fn body_json(response: &hyper::Response<Full<Bytes>>) -> Value {
    let bytes = response.body().clone().into_inner().unwrap_or_default();
    if bytes.is_empty() {
        return Value::Null;
    }
    serde_json::from_slice(&bytes).unwrap()
}

fn body_text(response: &hyper::Response<Full<Bytes>>) -> Vec<u8> {
    response
        .body()
        .clone()
        .into_inner()
        .map(|bytes| bytes.to_vec())
        .unwrap_or_default()
}

// ---------------------------------------------------------------------
// Auth & security
// ---------------------------------------------------------------------

#[tokio::test]
async fn every_route_requires_a_bearer_token() {
    let ws = workspace();
    let blobs = TempBlobDir::new();
    let server = start(ws, blobs.path()).await;
    let addr = server.local_addr();

    let hash = "a".repeat(64);
    let routes = [
        "/v1/health",
        "/v1/stats",
        "/v1/captures",
        "/v1/captures/01980000-0000-7000-8000-000000000000",
        "/v1/tasks",
        "/v1/search?q=x",
        &format!("/v1/blobs/{hash}"),
    ];
    for route in routes {
        let anonymous = get_anon(addr, route).await;
        assert_eq!(anonymous.status(), StatusCode::UNAUTHORIZED, "anon {route}");
        assert_eq!(
            anonymous.headers()[header::WWW_AUTHENTICATE],
            "Bearer realm=\"essencia-local-api\""
        );
        let wrong = request(
            addr,
            hyper::Request::get(route)
                .header(header::AUTHORIZATION, "Bearer wrong-token-wrong-token")
                .body(Full::new(Bytes::new()))
                .unwrap(),
        )
        .await;
        assert_eq!(wrong.status(), StatusCode::UNAUTHORIZED, "wrong {route}");
    }
    // MCP is gated too.
    let mcp = mcp_post(addr, r#"{"jsonrpc":"2.0","id":1,"method":"ping"}"#, None).await;
    assert_eq!(mcp.status(), StatusCode::OK);
    let anon_mcp = request(
        addr,
        hyper::Request::post("/mcp")
            .body(Full::new(Bytes::from_static(b"{}")))
            .unwrap(),
    )
    .await;
    assert_eq!(anon_mcp.status(), StatusCode::UNAUTHORIZED);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn browser_origin_is_refused_before_anything_else() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    let response = request(
        addr,
        hyper::Request::get("/v1/health")
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .header(header::ORIGIN, "http://evil.example")
            .body(Full::new(Bytes::new()))
            .unwrap(),
    )
    .await;
    assert_eq!(response.status(), StatusCode::FORBIDDEN);
    assert_eq!(body_json(&response)["error"], "forbidden_origin");
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn short_bearer_token_is_rejected_at_startup() {
    let ws = workspace();
    let config = LocalApiConfig::new(
        "127.0.0.1:0".parse().unwrap(),
        "fifteen-chars!!",
        TempBlobDir::new().path(),
    );
    let result = LocalApiServer::start(Arc::clone(&ws), config).await;
    assert!(matches!(result, Err(LocalApiError::InvalidToken)));
    // Exactly 16 characters is the floor and must be accepted.
    let ok = LocalApiConfig::new(
        "127.0.0.1:0".parse().unwrap(),
        "sixteen-chars!!!",
        TempBlobDir::new().path(),
    );
    let server = LocalApiServer::start(Arc::clone(&ws), ok).await.unwrap();
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn responses_carry_hardening_headers() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    let response = get(addr, "/v1/health").await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        response.headers()[header::X_CONTENT_TYPE_OPTIONS],
        "nosniff"
    );
    assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
    assert_eq!(response.headers()[header::CONTENT_TYPE], "application/json");
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn oversized_mcp_body_is_413() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    let pad = "x".repeat(300 * 1024);
    let body = format!(r#"{{"jsonrpc":"2.0","id":1,"method":"ping","params":{{"pad":"{pad}"}}}}"#);
    let response = mcp_post(addr, &body, None).await;
    assert_eq!(response.status(), StatusCode::PAYLOAD_TOO_LARGE);
    assert_eq!(body_json(&response)["error"], "payload_too_large");
    server.shutdown().await.unwrap();
}

// ---------------------------------------------------------------------
// REST parity
// ---------------------------------------------------------------------

#[tokio::test]
async fn health_and_stats_reflect_the_workspace() {
    let ws = workspace();
    save(&ws, &fixture("note one", "body", CaptureKind::Note, None));
    let mut shot = fixture("shot", "", CaptureKind::Screenshot, None);
    shot.kind = CaptureKind::Screenshot;
    save(&ws, &shot);
    save_task(
        &ws,
        &task("pending task", "today", TaskStatus::Upcoming, None),
    );
    save_task(
        &ws,
        &task("done task", "today", TaskStatus::Completed, None),
    );

    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    let health = get(addr, "/v1/health").await;
    assert_eq!(health.status(), StatusCode::OK);
    assert_eq!(body_json(&health)["status"], "ok");

    let stats = get(addr, "/v1/stats").await;
    assert_eq!(stats.status(), StatusCode::OK);
    let stats = body_json(&stats);
    assert_eq!(stats["core_version"], essencia_core::CORE_VERSION);
    assert_eq!(stats["schema_version"], 10);
    assert_eq!(stats["captures_total"], 2);
    assert_eq!(stats["captures_by_kind"]["note"], 1);
    assert_eq!(stats["captures_by_kind"]["screenshot"], 1);
    assert_eq!(stats["tasks_pending"], 1);
    assert_eq!(stats["tasks_done"], 1);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn capture_pagination_is_disjoint_across_head_insert() {
    let ws = workspace();
    let mut ids = Vec::new();
    for i in 0..5 {
        let capture = fixture(&format!("cap-{i}"), "b", CaptureKind::Note, None);
        ids.push(capture.id.clone());
        save(&ws, &capture);
    }
    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    let page1 = get(addr, "/v1/captures?limit=2").await;
    assert_eq!(page1.status(), StatusCode::OK);
    let page1 = body_json(&page1);
    let items1: Vec<String> = page1["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(items1.len(), 2);
    assert_eq!(page1["has_more"], true);
    let cursor = page1["next_cursor"].as_str().unwrap().to_string();
    assert_eq!(items1[0], ids[4].to_string());
    assert_eq!(items1[1], ids[3].to_string());

    // A head insert must not shift the in-flight walk.
    save(&ws, &fixture("fresh-head", "b", CaptureKind::Note, None));
    let page2 = get(addr, &format!("/v1/captures?limit=2&cursor={cursor}")).await;
    let page2 = body_json(&page2);
    let items2: Vec<String> = page2["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(items2, vec![ids[2].to_string(), ids[1].to_string()]);
    assert_eq!(page2["has_more"], true);

    let page3 = get(
        addr,
        &format!(
            "/v1/captures?limit=2&cursor={}",
            page2["next_cursor"].as_str().unwrap()
        ),
    )
    .await;
    let page3 = body_json(&page3);
    let items3: Vec<String> = page3["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(items3, vec![ids[0].to_string()]);
    assert_eq!(page3["has_more"], false);
    assert!(page3["next_cursor"].is_null());

    // Whole walk: disjoint, complete, newest first.
    let walked: Vec<String> = items1.into_iter().chain(items2).chain(items3).collect();
    let unique: std::collections::HashSet<&String> = walked.iter().collect();
    assert_eq!(unique.len(), walked.len(), "no duplicates");
    for id in &ids {
        assert!(walked.contains(&id.to_string()), "{id} walked");
    }
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn capture_filters_kind_tag_and_since() {
    let ws = workspace();
    let mut note = fixture("tagged note", "b", CaptureKind::Note, None);
    note.tags = vec!["Ideas".to_string()];
    note.created_at = Some("2026-12-01T00:00:00".to_string());
    save(&ws, &note);
    let mut shot = fixture("shot", "", CaptureKind::Screenshot, None);
    shot.kind = CaptureKind::Screenshot;
    shot.created_at = Some("2026-12-05T00:00:00".to_string());
    save(&ws, &shot);
    let mut voice = fixture("voice", "", CaptureKind::Voice, None);
    voice.kind = CaptureKind::Voice;
    voice.created_at = Some("2026-12-10T00:00:00".to_string());
    save(&ws, &voice);

    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    let by_kind = get(addr, "/v1/captures?kind=screenshot").await;
    let by_kind = body_json(&by_kind);
    assert_eq!(by_kind["items"].as_array().unwrap().len(), 1);
    assert_eq!(by_kind["items"][0]["kind"], "screenshot");

    // Tag filter is case-insensitive.
    let by_tag = get(addr, "/v1/captures?tag=ideas").await;
    let by_tag = body_json(&by_tag);
    assert_eq!(by_tag["items"].as_array().unwrap().len(), 1);
    assert_eq!(by_tag["items"][0]["title"], "tagged note");

    // `since` is a floating-local lower bound.
    let since = get(addr, "/v1/captures?since=2026-12-05T00:00:00").await;
    let since = body_json(&since);
    let titles: Vec<&str> = since["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["title"].as_str().unwrap())
        .collect();
    assert_eq!(titles, vec!["voice", "shot"]);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn get_capture_detail_and_404s() {
    let ws = workspace();
    let capture = fixture("detail", "the body", CaptureKind::Note, None);
    save(&ws, &capture);
    let linked_task = task(
        "child task",
        "today",
        TaskStatus::Upcoming,
        Some(capture.id.clone()),
    );
    save_task(&ws, &linked_task);

    let mut trashed = fixture("trashed", "b", CaptureKind::Note, None);
    trashed.trashed_at = Some("2026-12-20T00:00:00".to_string());
    save(&ws, &trashed);
    let mut tombstoned = fixture("tombstoned", "b", CaptureKind::Note, None);
    tombstoned.stamp.deleted = true;
    save(&ws, &tombstoned);

    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    let detail = get(addr, &format!("/v1/captures/{}", capture.id)).await;
    assert_eq!(detail.status(), StatusCode::OK);
    let detail = body_json(&detail);
    assert_eq!(detail["body"], "the body");
    assert_eq!(detail["tasks"].as_array().unwrap().len(), 1);
    assert_eq!(detail["tasks"][0]["title"], "child task");

    for missing in [
        format!("/v1/captures/{}", trashed.id),
        format!("/v1/captures/{}", tombstoned.id),
        "/v1/captures/01980000-0000-7000-8000-000000000000".to_string(),
        "/v1/captures/not-a-uuid".to_string(),
    ] {
        let response = get(addr, &missing).await;
        assert_eq!(response.status(), StatusCode::NOT_FOUND, "{missing}");
        assert_eq!(body_json(&response)["error"], "not_found");
    }
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn tasks_filters_status_and_capture() {
    let ws = workspace();
    let capture = fixture("parent", "b", CaptureKind::Note, None);
    save(&ws, &capture);
    save_task(
        &ws,
        &task(
            "p1",
            "today",
            TaskStatus::Upcoming,
            Some(capture.id.clone()),
        ),
    );
    save_task(&ws, &task("p2", "tomorrow", TaskStatus::Overdue, None));
    save_task(&ws, &task("d1", "yesterday", TaskStatus::Completed, None));

    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // Tasks are always served as `{ "items": [...] }`, never a bare array.
    let pending = body_json(&get(addr, "/v1/tasks").await);
    let titles: Vec<&str> = pending["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["title"].as_str().unwrap())
        .collect();
    assert_eq!(titles, vec!["p2", "p1"]);

    let done = body_json(&get(addr, "/v1/tasks?status=done").await);
    assert_eq!(done["items"].as_array().unwrap().len(), 1);
    assert_eq!(done["items"][0]["title"], "d1");

    let all = body_json(&get(addr, "/v1/tasks?status=all").await);
    assert_eq!(all["items"].as_array().unwrap().len(), 3);

    let scoped = body_json(
        &get(
            addr,
            &format!("/v1/tasks?status=all&capture_id={}", capture.id),
        )
        .await,
    );
    assert_eq!(scoped["items"].as_array().unwrap().len(), 1);
    assert_eq!(scoped["items"][0]["title"], "p1");
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn search_requires_q_and_honors_scope() {
    let ws = workspace();
    save(
        &ws,
        &fixture(
            "Camera idea",
            "mural at 5th street",
            CaptureKind::Note,
            None,
        ),
    );
    save_task(&ws, &task("Buy milk", "today", TaskStatus::Upcoming, None));

    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    let blank = get(addr, "/v1/search?q=%20%20").await;
    assert_eq!(blank.status(), StatusCode::BAD_REQUEST);
    assert_eq!(body_json(&blank)["error"], "bad_request");
    let missing = get(addr, "/v1/search").await;
    assert_eq!(missing.status(), StatusCode::BAD_REQUEST);

    let all = body_json(&get(addr, "/v1/search?q=milk").await);
    assert_eq!(all["captures"].as_array().unwrap().len(), 0);
    assert_eq!(all["tasks"].as_array().unwrap().len(), 1);
    assert_eq!(all["tasks"][0]["title"], "Buy milk");

    let captures = body_json(&get(addr, "/v1/search?q=mural&scope=captures").await);
    assert_eq!(captures["captures"].as_array().unwrap().len(), 1);
    assert!(captures["tasks"].as_array().unwrap().is_empty());

    let tasks = body_json(&get(addr, "/v1/search?q=buy&scope=tasks").await);
    assert_eq!(tasks["tasks"].as_array().unwrap().len(), 1);
    assert!(tasks["captures"].as_array().unwrap().is_empty());

    let bad_scope = get(addr, "/v1/search?q=x&scope=blobs").await;
    assert_eq!(bad_scope.status(), StatusCode::BAD_REQUEST);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn input_caps_reject_overlong_strings_on_both_surfaces() {
    let ws = workspace();
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        all_scopes(),
        None,
    )
    .await;
    let addr = server.local_addr();

    // REST mutation caps: overlong tag, link title/domain, due_label.
    let overlong_tag = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({"title": "note", "tags": ["a".repeat(65)]}),
    )
    .await;
    assert_eq!(overlong_tag.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&overlong_tag)["message"],
        "each tag must be at most 64 characters"
    );

    let long_link_title = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({
            "title": "note",
            "links": [{"url": "https://example.com", "title": "t".repeat(501)}],
        }),
    )
    .await;
    assert_eq!(long_link_title.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&long_link_title)["message"],
        "link title must be at most 500 characters"
    );

    let long_link_domain = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({
            "title": "note",
            "links": [{"url": "https://example.com", "domain": "d".repeat(254)}],
        }),
    )
    .await;
    assert_eq!(long_link_domain.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&long_link_domain)["message"],
        "link domain must be at most 253 characters"
    );

    let long_due_label = json_request(
        addr,
        Method::POST,
        "/v1/tasks",
        json!({"title": "task", "due_label": "x".repeat(121)}),
    )
    .await;
    assert_eq!(long_due_label.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&long_due_label)["message"],
        "due_label must be at most 120 characters"
    );

    // A valid task can be patched, and an overlong due_label patch is refused.
    let created_task = json_request(
        addr,
        Method::POST,
        "/v1/tasks",
        json!({"title": "task", "due_label": "Today"}),
    )
    .await;
    assert_eq!(created_task.status(), StatusCode::CREATED);
    let task_id = body_json(&created_task)["id"].as_str().unwrap().to_string();
    let patched = json_request(
        addr,
        Method::PATCH,
        &format!("/v1/tasks/{task_id}"),
        json!({"due_label": "x".repeat(121)}),
    )
    .await;
    assert_eq!(patched.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&patched)["message"],
        "due_label must be at most 120 characters"
    );

    // REST read caps: tag filter, since timestamp, search query length.
    let long_tag_filter = get(addr, &format!("/v1/captures?tag={}", "a".repeat(65))).await;
    assert_eq!(long_tag_filter.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&long_tag_filter)["message"],
        "each tag must be at most 64 characters"
    );
    let bad_since = get(addr, "/v1/captures?since=not-a-timestamp").await;
    assert_eq!(bad_since.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&bad_since)["message"],
        "since must be YYYY-MM-DDTHH:MM:SS"
    );
    let long_query = get(addr, &format!("/v1/search?q={}", "q".repeat(257))).await;
    assert_eq!(long_query.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&long_query)["message"],
        "query parameter 'q' must be at most 256 characters"
    );

    // MCP shares the same service-level validation and returns isError
    // with the same deliberate message.
    let (_, mcp_tag) = tool_call(
        addr,
        None,
        "create_capture",
        json!({"title": "note", "tags": ["a".repeat(65)]}),
    )
    .await;
    assert_eq!(mcp_tag["result"]["isError"], true);
    assert_eq!(
        mcp_tag["result"]["structuredContent"]["message"],
        "each tag must be at most 64 characters"
    );
    let (_, mcp_due_label) = tool_call(
        addr,
        None,
        "create_task",
        json!({"title": "task", "due_label": "x".repeat(121)}),
    )
    .await;
    assert_eq!(mcp_due_label["result"]["isError"], true);
    assert_eq!(
        mcp_due_label["result"]["structuredContent"]["message"],
        "due_label must be at most 120 characters"
    );
    let (_, mcp_tag_filter) =
        tool_call(addr, None, "list_captures", json!({"tag": "a".repeat(65)})).await;
    assert_eq!(mcp_tag_filter["result"]["isError"], true);
    assert_eq!(
        mcp_tag_filter["result"]["structuredContent"]["message"],
        "each tag must be at most 64 characters"
    );
    let (_, mcp_since) = tool_call(
        addr,
        None,
        "list_captures",
        json!({"since": "not-a-timestamp"}),
    )
    .await;
    assert_eq!(mcp_since["result"]["isError"], true);
    assert_eq!(
        mcp_since["result"]["structuredContent"]["message"],
        "since must be YYYY-MM-DDTHH:MM:SS"
    );
    let (_, mcp_query) = tool_call(addr, None, "search", json!({"q": "q".repeat(257)})).await;
    assert_eq!(mcp_query["result"]["isError"], true);
    assert_eq!(
        mcp_query["result"]["structuredContent"]["message"],
        "query parameter 'q' must be at most 256 characters"
    );

    server.shutdown().await.unwrap();
}

// ---------------------------------------------------------------------
// Blobs
// ---------------------------------------------------------------------

#[tokio::test]
async fn blobs_stream_exact_bytes_with_sniffed_mime() {
    let ws = workspace();
    let blobs = TempBlobDir::new();
    let png = png_blob();
    let png_capture = fixture("picture", "", CaptureKind::Screenshot, Some(png.clone()));
    let png_hash = png_capture.image_asset.clone().unwrap();
    blobs.write(&png_hash, &png);
    save(&ws, &png_capture);

    let wav = wav_blob();
    let mut voice = fixture("memo", "", CaptureKind::Voice, None);
    let wav_hash = essencia_core::crypto::content_hash(&wav);
    voice.audio_asset = Some(wav_hash.clone());
    blobs.write(&wav_hash, &wav);
    save(&ws, &voice);

    let server = start(Arc::clone(&ws), blobs.path()).await;
    let addr = server.local_addr();

    let png_response = get(addr, &format!("/v1/blobs/{png_hash}")).await;
    assert_eq!(png_response.status(), StatusCode::OK);
    assert_eq!(body_text(&png_response), png);
    assert_eq!(png_response.headers()[header::CONTENT_TYPE], "image/png");
    assert_eq!(
        png_response.headers()[header::CACHE_CONTROL],
        "private, max-age=31536000, immutable"
    );
    assert_eq!(
        png_response.headers()[header::X_CONTENT_TYPE_OPTIONS],
        "nosniff"
    );

    let wav_response = get(addr, &format!("/v1/blobs/{wav_hash}")).await;
    assert_eq!(wav_response.status(), StatusCode::OK);
    assert_eq!(body_text(&wav_response), wav);
    assert_eq!(wav_response.headers()[header::CONTENT_TYPE], "audio/wav");
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn blob_hash_input_is_strictly_validated() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    let upper = "A".repeat(64);
    let short = "a".repeat(63);
    let non_hex = "g".repeat(64);
    // Malformed hashes (no path separators) hit the hash gate: 400.
    for bad in [
        upper.as_str(),
        short.as_str(),
        non_hex.as_str(),
        "..%2F..%2Fetc%2Fpasswd",
    ] {
        let response = get(addr, &format!("/v1/blobs/{bad}")).await;
        assert_eq!(response.status(), StatusCode::BAD_REQUEST, "{bad}");
        assert_eq!(body_json(&response)["error"], "bad_request");
    }
    // Literal-slash traversal is refused by the nested-path guard
    // (404) before the hash gate ever sees it.
    for bad in ["../../etc/passwd", "a/../../etc/passwd"] {
        let response = get(addr, &format!("/v1/blobs/{bad}")).await;
        assert_eq!(response.status(), StatusCode::NOT_FOUND, "{bad}");
        assert_eq!(body_json(&response)["error"], "not_found");
    }
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn blob_404s_when_unreferenced_or_trashed_only() {
    let ws = workspace();
    let blobs = TempBlobDir::new();
    let bytes = png_blob();
    let hash = essencia_core::crypto::content_hash(&bytes);
    blobs.write(&hash, &bytes);

    let mut trashed = fixture("gone", "", CaptureKind::Screenshot, Some(bytes.clone()));
    let trashed_hash = trashed.image_asset.clone().unwrap();
    trashed.trashed_at = Some("2026-12-20T00:00:00".to_string());
    save(&ws, &trashed);
    // The unreferenced hash shares the same bytes but a different name.
    let unreferenced = "b".repeat(64);

    let server = start(Arc::clone(&ws), blobs.path()).await;
    let addr = server.local_addr();
    for missing in [trashed_hash, unreferenced] {
        let response = get(addr, &format!("/v1/blobs/{missing}")).await;
        assert_eq!(response.status(), StatusCode::NOT_FOUND, "{missing}");
        assert_eq!(body_json(&response)["error"], "not_found");
    }
    server.shutdown().await.unwrap();
}

// ---------------------------------------------------------------------
// MCP Streamable HTTP
// ---------------------------------------------------------------------

/// MCP tools/call helper: returns (status, json).
async fn tool_call(
    addr: SocketAddr,
    protocol: Option<&str>,
    name: &str,
    arguments: Value,
) -> (StatusCode, Value) {
    let body = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": { "name": name, "arguments": arguments },
    });
    let response = mcp_post(addr, &body.to_string(), protocol).await;
    let status = response.status();
    (status, body_json(&response))
}

#[tokio::test]
async fn mcp_2026_07_28_flow_covers_every_tool() {
    let ws = workspace();
    let blobs = TempBlobDir::new();
    let png = png_blob();
    let capture = fixture("picture", "cap", CaptureKind::Screenshot, Some(png.clone()));
    let png_hash = capture.image_asset.clone().unwrap();
    blobs.write(&png_hash, &png);
    save(&ws, &capture);
    let child = task(
        "child",
        "today",
        TaskStatus::Upcoming,
        Some(capture.id.clone()),
    );
    save_task(&ws, &child);
    save_task(
        &ws,
        &task("standalone", "today", TaskStatus::Completed, None),
    );

    // Small inline cap server for the oversized check.
    let big_server = start_with(Arc::clone(&ws), blobs.path(), TOKEN, 1024).await;
    let small_server = start_with(ws, blobs.path(), TOKEN, 8).await;
    let addr = big_server.local_addr();
    let small_addr = small_server.local_addr();

    // server/discover (2026-07-28 signature method).
    let discover = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":1,"method":"server/discover"}"#,
        Some("2026-07-28"),
    )
    .await;
    assert_eq!(discover.status(), StatusCode::OK);
    let discover = body_json(&discover);
    assert_eq!(discover["result"]["resultType"], "complete");
    assert_eq!(discover["result"]["protocolVersion"], "2026-07-28");
    // 2026-07-28 schema: `supportedVersions` (not `supportedProtocolVersions`)
    // and server info under the `_meta` key.
    assert_eq!(
        discover["result"]["supportedVersions"],
        json!(["2026-07-28", "2025-11-25", "2025-03-26"])
    );
    assert_eq!(
        discover["result"]["_meta"]["io.modelcontextprotocol/serverInfo"]["name"],
        "essencia-local-api"
    );
    assert_eq!(discover["result"]["ttlMs"], 300_000);
    assert_eq!(discover["result"]["cacheScope"], "private");
    assert!(discover["result"]["serverInfo"].is_null());

    // tools/list: eight annotated read-only tools (six v1 + ADR-0106
    // list_collections/list_trashed_captures) + cache metadata.
    let list = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#,
        Some("2026-07-28"),
    )
    .await;
    let list = body_json(&list);
    assert_eq!(list["result"]["resultType"], "complete");
    assert_eq!(list["result"]["ttlMs"], 300_000);
    assert_eq!(list["result"]["cacheScope"], "private");
    let tools = list["result"]["tools"].as_array().unwrap().clone();
    assert_eq!(tools.len(), 8);
    for tool in &tools {
        assert_eq!(tool["annotations"]["readOnlyHint"], true);
        assert_eq!(tool["annotations"]["destructiveHint"], false);
        assert_eq!(tool["annotations"]["idempotentHint"], true);
        assert_eq!(tool["annotations"]["openWorldHint"], false);
    }

    // list_captures
    let (_, response) = tool_call(
        addr,
        Some("2026-07-28"),
        "list_captures",
        json!({"limit": 5}),
    )
    .await;
    assert_eq!(response["result"]["isError"], false);
    assert_eq!(
        response["result"]["structuredContent"]["items"]
            .as_array()
            .unwrap()
            .len(),
        1
    );

    // get_capture
    let (_, response) = tool_call(
        addr,
        Some("2026-07-28"),
        "get_capture",
        json!({"id": capture.id.to_string()}),
    )
    .await;
    assert_eq!(response["result"]["structuredContent"]["body"], "cap");
    assert_eq!(
        response["result"]["structuredContent"]["tasks"]
            .as_array()
            .unwrap()
            .len(),
        1
    );

    // list_tasks: structuredContent is always an object (`items`).
    let (_, response) = tool_call(
        addr,
        Some("2026-07-28"),
        "list_tasks",
        json!({"status": "all"}),
    )
    .await;
    assert_eq!(
        response["result"]["structuredContent"]["items"]
            .as_array()
            .unwrap()
            .len(),
        2
    );

    // search
    let (_, response) = tool_call(
        addr,
        Some("2026-07-28"),
        "search",
        json!({"q": "standalone"}),
    )
    .await;
    assert_eq!(
        response["result"]["structuredContent"]["tasks"]
            .as_array()
            .unwrap()
            .len(),
        1
    );

    // get_blob metadata mode
    let (_, response) = tool_call(
        addr,
        Some("2026-07-28"),
        "get_blob",
        json!({"hash": png_hash}),
    )
    .await;
    let meta = &response["result"]["structuredContent"];
    assert_eq!(meta["hash"], png_hash);
    assert_eq!(meta["mime_type"], "image/png");
    assert_eq!(meta["size_bytes"], png.len());
    assert_eq!(meta["rest_path"], format!("/v1/blobs/{png_hash}"));

    // get_blob inline image content block
    let (_, response) = tool_call(
        addr,
        Some("2026-07-28"),
        "get_blob",
        json!({"hash": png_hash, "inline_base64": true}),
    )
    .await;
    let content = response["result"]["content"].as_array().unwrap();
    assert_eq!(content[0]["type"], "image");
    assert_eq!(content[0]["mimeType"], "image/png");
    assert_eq!(
        content[0]["data"].as_str().unwrap(),
        base64::engine::general_purpose::STANDARD.encode(&png)
    );
    assert_eq!(response["result"]["isError"], false);

    // get_blob oversized -> isError with rest_path fallback.
    let (_, response) = tool_call(
        small_addr,
        Some("2026-07-28"),
        "get_blob",
        json!({"hash": png_hash, "inline_base64": true}),
    )
    .await;
    assert_eq!(response["result"]["isError"], true);
    assert_eq!(
        response["result"]["structuredContent"]["error"],
        "blob_too_large"
    );
    assert_eq!(
        response["result"]["structuredContent"]["rest_path"],
        format!("/v1/blobs/{png_hash}")
    );

    // get_stats
    let (_, response) = tool_call(addr, Some("2026-07-28"), "get_stats", json!({})).await;
    assert_eq!(
        response["result"]["structuredContent"]["core_version"],
        essencia_core::CORE_VERSION
    );
    big_server.shutdown().await.unwrap();
    small_server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_2025_11_25_stateless_flow() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // initialize: stateless, no Mcp-Session-Id issued.
    let init = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}"#,
        Some("2025-11-25"),
    )
    .await;
    assert_eq!(init.status(), StatusCode::OK);
    assert!(init.headers().get("Mcp-Session-Id").is_none());
    let init = body_json(&init);
    assert_eq!(init["result"]["protocolVersion"], "2025-11-25");
    assert_eq!(init["result"]["serverInfo"]["name"], "essencia-local-api");

    // notifications/initialized: 202 Accepted, empty body.
    let notify = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#,
        Some("2025-11-25"),
    )
    .await;
    assert_eq!(notify.status(), StatusCode::ACCEPTED);
    assert!(body_text(&notify).is_empty());

    // ping -> {}
    let ping = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":2,"method":"ping"}"#,
        Some("2025-11-25"),
    )
    .await;
    assert_eq!(body_json(&ping)["result"], json!({}));

    // A tool call still works on the legacy version.
    let (_, response) = tool_call(addr, Some("2025-11-25"), "get_stats", json!({})).await;
    assert_eq!(response["result"]["isError"], false);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_version_and_method_errors() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // GET / DELETE /mcp -> 405 + Allow: POST, and the JSON message
    // names the allowed method dynamically (never contradicts Allow).
    for method in [Method::GET, Method::DELETE] {
        let response = request(
            addr,
            hyper::Request::builder()
                .method(method)
                .uri("/mcp")
                .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
                .body(Full::new(Bytes::new()))
                .unwrap(),
        )
        .await;
        assert_eq!(response.status(), StatusCode::METHOD_NOT_ALLOWED);
        assert_eq!(response.headers()[header::ALLOW], "POST");
        assert_eq!(
            body_json(&response)["message"],
            "this endpoint accepts POST only"
        );
    }

    // Unsupported explicit version -> -32022 with supportedVersions data.
    let bad_version = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":1,"method":"ping"}"#,
        Some("1999-01-01"),
    )
    .await;
    assert_eq!(bad_version.status(), StatusCode::OK);
    let bad_version = body_json(&bad_version);
    assert_eq!(bad_version["error"]["code"], -32022);
    assert_eq!(
        bad_version["error"]["data"]["supportedVersions"],
        json!(["2026-07-28", "2025-11-25", "2025-03-26"])
    );

    // Unknown method -> -32601.
    let unknown = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":1,"method":"nope/nope"}"#,
        Some("2026-07-28"),
    )
    .await;
    assert_eq!(body_json(&unknown)["error"]["code"], -32601);

    // Malformed JSON -> -32700.
    let malformed = mcp_post(addr, "{not json", Some("2026-07-28")).await;
    assert_eq!(body_json(&malformed)["error"]["code"], -32700);

    // tools/call missing required argument -> -32602.
    let (_, response) = tool_call(addr, Some("2026-07-28"), "search", json!({})).await;
    assert_eq!(response["error"]["code"], -32602);

    // Unknown tool -> -32602.
    let (_, response) = tool_call(addr, Some("2026-07-28"), "rm_rf", json!({})).await;
    assert_eq!(response["error"]["code"], -32602);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_meta_protocol_version_is_honored() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // No header; version carried in params._meta.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2025-03-26" } },
    });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(
        body_json(&response)["result"]["protocolVersion"],
        "2025-03-26"
    );

    // Unsupported version in _meta -> -32022.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 2,
        "method": "ping",
        "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2020-01-01" } },
    });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(body_json(&response)["error"]["code"], -32022);
    server.shutdown().await.unwrap();
}

// ---------------------------------------------------------------------
// Audit fixes: protocol interop + hardening edge cases
// ---------------------------------------------------------------------

#[tokio::test]
async fn mcp_initialize_echoes_legacy_params_protocol_version() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // Legacy 2025-* client: no header, the version lives in params.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": { "protocolVersion": "2025-11-25" },
    });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(
        body_json(&response)["result"]["protocolVersion"],
        "2025-11-25"
    );

    // Unsupported version in params with no explicit carrier -> the
    // legacy baseline, never an unsupported guess.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 2,
        "method": "initialize",
        "params": { "protocolVersion": "1999-01-01" },
    });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(
        body_json(&response)["result"]["protocolVersion"],
        "2025-11-25"
    );

    // Nothing specified anywhere -> legacy baseline.
    let body = json!({ "jsonrpc": "2.0", "id": 3, "method": "initialize" });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(
        body_json(&response)["result"]["protocolVersion"],
        "2025-11-25"
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_header_and_meta_version_disagreement_is_400() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // Header + `_meta` both present but disagreeing -> HTTP 400, not a
    // silent header win.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "ping",
        "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2026-07-28" } },
    });
    let response = mcp_post(addr, &body.to_string(), Some("2025-11-25")).await;
    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
    assert_eq!(body_json(&response)["error"], "protocol_version_mismatch");

    // Both present and agreeing -> served normally.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 2,
        "method": "initialize",
        "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2025-11-25" } },
    });
    let response = mcp_post(addr, &body.to_string(), Some("2025-11-25")).await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        body_json(&response)["result"]["protocolVersion"],
        "2025-11-25"
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_tool_arguments_may_be_omitted_or_null() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // No `arguments` key at all.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": { "name": "get_stats" },
    });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(body_json(&response)["result"]["isError"], false);

    // Explicit JSON `null` arguments.
    let body = json!({
        "jsonrpc": "2.0",
        "id": 2,
        "method": "tools/call",
        "params": { "name": "get_stats", "arguments": null },
    });
    let response = mcp_post(addr, &body.to_string(), None).await;
    assert_eq!(body_json(&response)["result"]["isError"], false);

    // Non-object primitives/arrays stay a hard -32602.
    for bad in [json!("nope"), json!([1, 2]), json!(5)] {
        let body = json!({
            "jsonrpc": "2.0",
            "id": 3,
            "method": "tools/call",
            "params": { "name": "get_stats", "arguments": bad },
        });
        let response = mcp_post(addr, &body.to_string(), None).await;
        assert_eq!(body_json(&response)["error"]["code"], -32602);
    }
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_rejects_wrong_typed_tool_arguments() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // Wrong-typed present values are a hard -32602, never a silent None.
    let cases = [
        ("list_captures", json!({"limit": "10"})),
        ("list_captures", json!({"limit": -5})),
        ("list_captures", json!({"cursor": 123})),
        (
            "get_blob",
            json!({"hash": "a".repeat(64), "inline_base64": "true"}),
        ),
        ("search", json!({"q": 42})),
    ];
    for (name, arguments) in cases {
        let (_, response) = tool_call(addr, None, name, arguments.clone()).await;
        assert_eq!(response["error"]["code"], -32602, "{name} {arguments}");
    }
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_requires_strict_jsonrpc_envelope() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // Empty object: no `jsonrpc`, no `method` -> -32600, never 202.
    let response = mcp_post(addr, "{}", None).await;
    assert_eq!(body_json(&response)["error"]["code"], -32600);

    // Wrong `jsonrpc` version -> -32600.
    let response = mcp_post(addr, r#"{"jsonrpc":"1.0","id":1,"method":"ping"}"#, None).await;
    assert_eq!(body_json(&response)["error"]["code"], -32600);

    // Request with an id but no string method -> -32600.
    let response = mcp_post(addr, r#"{"jsonrpc":"2.0","id":7}"#, None).await;
    assert_eq!(body_json(&response)["error"]["code"], -32600);

    // A proper notification still gets 202 Accepted.
    let response = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","method":"notifications/initialized"}"#,
        None,
    )
    .await;
    assert_eq!(response.status(), StatusCode::ACCEPTED);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn captures_kind_filter_validated_on_both_surfaces() {
    let ws = workspace();
    save(&ws, &fixture("kind check", "b", CaptureKind::Note, None));
    let server = start(Arc::clone(&ws), TempBlobDir::new().path()).await;
    let addr = server.local_addr();

    // REST: unknown kind -> 400, not a whole-DB scan returning [].
    let bad = get(addr, "/v1/captures?kind=gif").await;
    assert_eq!(bad.status(), StatusCode::BAD_REQUEST);
    assert_eq!(body_json(&bad)["error"], "bad_request");

    // MCP: unknown kind -> -32602.
    let (_, response) = tool_call(addr, None, "list_captures", json!({"kind": "gif"})).await;
    assert_eq!(response["error"]["code"], -32602);

    // A valid kind still filters correctly.
    let ok = get(addr, "/v1/captures?kind=note").await;
    assert_eq!(ok.status(), StatusCode::OK);
    assert_eq!(body_json(&ok)["items"].as_array().unwrap().len(), 1);
    let (_, response) = tool_call(addr, None, "list_captures", json!({"kind": "note"})).await;
    assert_eq!(
        response["result"]["structuredContent"]["items"]
            .as_array()
            .unwrap()
            .len(),
        1
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn nested_extra_path_segments_are_404() {
    let ws = workspace();
    let blobs = TempBlobDir::new();
    let bytes = png_blob();
    let hash = essencia_core::crypto::content_hash(&bytes);
    blobs.write(&hash, &bytes);
    let capture = fixture("nested", "b", CaptureKind::Screenshot, Some(bytes));
    assert_eq!(capture.image_asset.as_deref(), Some(hash.as_str()));
    save(&ws, &capture);

    let server = start(Arc::clone(&ws), blobs.path()).await;
    let addr = server.local_addr();
    for path in [
        format!("/v1/blobs/{hash}/extra"),
        "/v1/blobs/a/b".to_string(),
        format!("/v1/captures/{}/extra", capture.id),
        "/v1/captures/a/b".to_string(),
    ] {
        let response = get(addr, &path).await;
        assert_eq!(response.status(), StatusCode::NOT_FOUND, "{path}");
        assert_eq!(body_json(&response)["error"], "not_found");
    }
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn blob_meta_reports_oversized_blob_without_reading_it() {
    let ws = workspace();
    let blobs = TempBlobDir::new();
    // 3 MiB payload: over the 2 MiB default inline cap, and far too
    // big to load just to report metadata.
    let mut big = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    big.resize(3 * 1024 * 1024, 0xAB);
    let hash = essencia_core::crypto::content_hash(&big);
    blobs.write(&hash, &big);
    let capture = fixture("big", "b", CaptureKind::Screenshot, Some(big.clone()));
    let png_hash = capture.image_asset.clone().unwrap();
    assert_eq!(png_hash, hash);
    save(&ws, &capture);

    let server = start(Arc::clone(&ws), blobs.path()).await;
    let addr = server.local_addr();

    // Metadata mode: exact size + sniffed MIME, isError false, no read.
    let (_, response) = tool_call(addr, None, "get_blob", json!({"hash": png_hash})).await;
    assert_eq!(response["result"]["isError"], false);
    let meta = &response["result"]["structuredContent"];
    assert_eq!(meta["size_bytes"], 3 * 1024 * 1024);
    assert_eq!(meta["mime_type"], "image/png");

    // Inline mode over the cap: TooLarge without loading the bytes.
    let (_, response) = tool_call(
        addr,
        None,
        "get_blob",
        json!({"hash": png_hash, "inline_base64": true}),
    )
    .await;
    assert_eq!(response["result"]["isError"], true);
    assert_eq!(
        response["result"]["structuredContent"]["error"],
        "blob_too_large"
    );

    // REST streaming still serves the exact bytes.
    let streamed = get(addr, &format!("/v1/blobs/{png_hash}")).await;
    assert_eq!(streamed.status(), StatusCode::OK);
    assert_eq!(body_text(&streamed), big);
    server.shutdown().await.unwrap();
}

// ---------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------

#[tokio::test]
async fn shutdown_closes_the_listener_immediately() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    // Sanity: the listener answers while up.
    assert_eq!(get(addr, "/v1/health").await.status(), StatusCode::OK);
    server.shutdown().await.unwrap();
    // After shutdown the port refuses new connections right away.
    let connect = TcpStream::connect(addr).await;
    assert!(connect.is_err(), "listener must be closed after shutdown");
}

// ---------------------------------------------------------------------
// ADR-0106: opt-in mutable scopes
// ---------------------------------------------------------------------

/// Collection fixture for seeding (manual or smart).
fn collection_fixture(
    name: &str,
    kind: essencia_core::domain::CollectionKind,
    rule: Option<&str>,
) -> essencia_core::domain::Collection {
    essencia_core::domain::Collection {
        id: EntityId::new(),
        source_id: "local".to_string(),
        name: name.to_string(),
        kind,
        rule: rule.map(str::to_string),
        stamp: SyncStamp::legacy(),
    }
}

fn save_collection(ws: &Arc<Workspace>, collection: &essencia_core::domain::Collection) {
    ws.with(|db, _| db.upsert_collection(collection))
        .expect("workspace lock")
        .expect("upsert collection");
}

/// Observer that records every committed-mutation notification.
#[derive(Default)]
struct RecordingObserver {
    kinds: std::sync::Mutex<Vec<MutationKind>>,
}

impl RecordingObserver {
    fn snapshot(&self) -> Vec<MutationKind> {
        self.kinds.lock().unwrap().clone()
    }
}

impl MutationObserver for RecordingObserver {
    fn on_mutation(&self, kind: MutationKind) {
        self.kinds.lock().unwrap().push(kind);
    }
}

/// All three mutable scopes on: the "full access" configuration.
fn all_scopes() -> LocalApiScopes {
    LocalApiScopes {
        write: true,
        update: true,
        delete: true,
    }
}

#[tokio::test]
async fn default_config_is_read_only_on_both_surfaces() {
    let ws = workspace();
    let observer = Arc::new(RecordingObserver::default());
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        LocalApiScopes::default(),
        Some(Arc::clone(&observer) as Arc<dyn MutationObserver>),
    )
    .await;
    let addr = server.local_addr();

    // Health reports the v1 contract: read_only + read-only scopes.
    let health = body_json(&get(addr, "/v1/health").await);
    assert_eq!(health["read_only"], true);
    assert_eq!(health["scopes"], json!(["read"]));

    // Every mutation route is 403 scope_disabled with required_scope.
    let post = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({"title": "nope", "body": "b"}),
    )
    .await;
    assert_eq!(post.status(), StatusCode::FORBIDDEN);
    assert_eq!(body_json(&post)["error"], "scope_disabled");
    assert_eq!(body_json(&post)["required_scope"], "write");

    let patch = json_request(
        addr,
        Method::PATCH,
        "/v1/tasks/01980000-0000-7000-8000-000000000000",
        json!({"title": "nope"}),
    )
    .await;
    assert_eq!(patch.status(), StatusCode::FORBIDDEN);
    assert_eq!(body_json(&patch)["required_scope"], "update");

    let delete = bare_request(
        addr,
        Method::DELETE,
        "/v1/captures/01980000-0000-7000-8000-000000000000",
    )
    .await;
    assert_eq!(delete.status(), StatusCode::FORBIDDEN);
    assert_eq!(body_json(&delete)["required_scope"], "delete");

    // MCP: known mutation tool with scope off is isError scope_disabled,
    // never -32601; tools/list advertises only the eight read tools.
    let (_, response) = tool_call(addr, None, "create_capture", json!({"title": "nope"})).await;
    assert_eq!(response["result"]["isError"], true);
    assert_eq!(
        response["result"]["structuredContent"]["error"],
        "scope_disabled"
    );
    assert_eq!(
        response["result"]["structuredContent"]["required_scope"],
        "write"
    );
    assert!(response["error"].is_null());

    let list = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#,
        None,
    )
    .await;
    let tools = body_json(&list)["result"]["tools"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(tools.len(), 8);

    // Reads still work.
    assert_eq!(get(addr, "/v1/stats").await.status(), StatusCode::OK);
    assert_eq!(observer.snapshot().len(), 0);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn scopes_are_isolated_per_operation() {
    let ws = workspace();
    let write_only = LocalApiScopes {
        write: true,
        update: false,
        delete: false,
    };
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        write_only,
        None,
    )
    .await;
    let addr = server.local_addr();

    let health = body_json(&get(addr, "/v1/health").await);
    assert_eq!(health["read_only"], false);
    assert_eq!(health["scopes"], json!(["read", "write"]));

    // Write works end to end.
    let created = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({"title": "written", "body": "b"}),
    )
    .await;
    assert_eq!(created.status(), StatusCode::CREATED);
    let id = body_json(&created)["id"].as_str().unwrap().to_string();

    // Update/delete stay denied with their own required_scope.
    let patch = json_request(
        addr,
        Method::PATCH,
        &format!("/v1/captures/{id}"),
        json!({"title": "changed"}),
    )
    .await;
    assert_eq!(patch.status(), StatusCode::FORBIDDEN);
    assert_eq!(body_json(&patch)["required_scope"], "update");
    let delete = bare_request(addr, Method::DELETE, &format!("/v1/captures/{id}")).await;
    assert_eq!(delete.status(), StatusCode::FORBIDDEN);
    assert_eq!(body_json(&delete)["required_scope"], "delete");

    // tools/list: eight read + three write tools, in catalog order.
    let list = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#,
        None,
    )
    .await;
    let tools = body_json(&list)["result"]["tools"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(tools.len(), 11);
    assert_eq!(tools[8]["name"], "create_capture");
    assert_eq!(tools[9]["name"], "create_task");
    assert_eq!(tools[10]["name"], "create_collection");
    assert_eq!(tools[8]["annotations"]["readOnlyHint"], false);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn rest_mutation_lifecycle_with_observer() {
    let ws = workspace();
    let observer = Arc::new(RecordingObserver::default());
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        all_scopes(),
        Some(Arc::clone(&observer) as Arc<dyn MutationObserver>),
    )
    .await;
    let addr = server.local_addr();

    // create_capture: title + body + normalized tags + link.
    let created = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({
            "title": "  Hello World  ",
            "body": "first line\nsecond",
            "kind": "note",
            "tags": [" Ideas ", "ideas", "  Rust "],
            "links": [{"url": "https://Example.com/a", "title": "t"}],
        }),
    )
    .await;
    assert_eq!(created.status(), StatusCode::CREATED);
    let created = body_json(&created);
    let capture_id = created["id"].as_str().unwrap().to_string();
    assert_eq!(created["title"], "Hello World");
    assert_eq!(created["kind"], "note");
    assert_eq!(created["tags"], json!(["ideas", "rust"]));
    assert_eq!(created["links"][0]["domain"], "Example.com");

    // create_task linked to the capture.
    let task_created = json_request(
        addr,
        Method::POST,
        "/v1/tasks",
        json!({"title": "follow up", "capture_id": capture_id, "status": "pending"}),
    )
    .await;
    assert_eq!(task_created.status(), StatusCode::CREATED);
    let task_id = body_json(&task_created)["id"].as_str().unwrap().to_string();

    // create_collection.
    let collection_created = json_request(
        addr,
        Method::POST,
        "/v1/collections",
        json!({"name": "Reading"}),
    )
    .await;
    assert_eq!(collection_created.status(), StatusCode::CREATED);
    let collection_id = body_json(&collection_created)["id"]
        .as_str()
        .unwrap()
        .to_string();
    assert_eq!(body_json(&collection_created)["kind"], "manual");

    // update_capture: omitted body preserved, tags replaced.
    let patched = json_request(
        addr,
        Method::PATCH,
        &format!("/v1/captures/{capture_id}"),
        json!({"title": "Renamed", "tags": ["only"]}),
    )
    .await;
    assert_eq!(patched.status(), StatusCode::OK);
    let patched = body_json(&patched);
    assert_eq!(patched["title"], "Renamed");
    assert_eq!(patched["body"], "first line\nsecond");
    assert_eq!(patched["tags"], json!(["only"]));

    // update_capture with explicit null clears tags.
    let cleared = json_request(
        addr,
        Method::PATCH,
        &format!("/v1/captures/{capture_id}"),
        json!({"tags": null}),
    )
    .await;
    assert_eq!(cleared.status(), StatusCode::OK);
    assert_eq!(body_json(&cleared)["tags"], json!([]));
    assert_eq!(body_json(&cleared)["title"], "Renamed");

    // update_task: status flip + due_label clear.
    let task_patched = json_request(
        addr,
        Method::PATCH,
        &format!("/v1/tasks/{task_id}"),
        json!({"status": "completed", "due_label": null}),
    )
    .await;
    assert_eq!(task_patched.status(), StatusCode::OK);
    assert_eq!(body_json(&task_patched)["status"], "completed");

    // rename_collection.
    let renamed = json_request(
        addr,
        Method::PATCH,
        &format!("/v1/collections/{collection_id}"),
        json!({"name": "Reading list"}),
    )
    .await;
    assert_eq!(renamed.status(), StatusCode::OK);
    assert_eq!(body_json(&renamed)["name"], "Reading list");

    // trash_capture -> listed in trash, then restore.
    let trashed = bare_request(addr, Method::DELETE, &format!("/v1/captures/{capture_id}")).await;
    assert_eq!(trashed.status(), StatusCode::OK);
    let trashed = body_json(&trashed);
    assert_eq!(trashed["id"], capture_id);
    assert_eq!(trashed["trashed"], true);
    assert!(trashed["trashed_at"].as_str().is_some());
    let trash_list = body_json(&get(addr, "/v1/trash").await);
    let trash_items = trash_list["items"].as_array().unwrap();
    assert_eq!(trash_items.len(), 1);
    assert_eq!(trash_items[0]["id"], capture_id);
    assert!(trash_items[0]["trashed_at"].is_string());
    // Trashed captures vanish from the active list.
    let active = body_json(&get(addr, "/v1/captures").await);
    assert_eq!(active["items"].as_array().unwrap().len(), 0);

    let restored = bare_request(
        addr,
        Method::POST,
        &format!("/v1/captures/{capture_id}/restore"),
    )
    .await;
    assert_eq!(restored.status(), StatusCode::OK);
    assert_eq!(body_json(&restored)["id"], capture_id);
    let active = body_json(&get(addr, "/v1/captures").await);
    assert_eq!(active["items"].as_array().unwrap().len(), 1);

    // delete_task + delete_collection.
    let task_deleted = bare_request(addr, Method::DELETE, &format!("/v1/tasks/{task_id}")).await;
    assert_eq!(task_deleted.status(), StatusCode::OK);
    assert_eq!(body_json(&task_deleted)["deleted"], true);
    let collection_deleted = bare_request(
        addr,
        Method::DELETE,
        &format!("/v1/collections/{collection_id}"),
    )
    .await;
    assert_eq!(collection_deleted.status(), StatusCode::OK);
    assert_eq!(body_json(&collection_deleted)["deleted"], true);

    // One observer event per committed mutation, in order.
    assert_eq!(
        observer.snapshot(),
        vec![
            MutationKind::Capture,    // create_capture
            MutationKind::Task,       // create_task
            MutationKind::Collection, // create_collection
            MutationKind::Capture,    // update_capture (title/tags)
            MutationKind::Capture,    // update_capture (tags null)
            MutationKind::Task,       // update_task
            MutationKind::Collection, // rename_collection
            MutationKind::Capture,    // trash_capture
            MutationKind::Capture,    // restore_capture
            MutationKind::Task,       // delete_task
            MutationKind::Collection, // delete_collection
        ]
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn observer_never_fires_on_rejected_or_idempotent_calls() {
    let ws = workspace();
    let observer = Arc::new(RecordingObserver::default());
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        all_scopes(),
        Some(Arc::clone(&observer) as Arc<dyn MutationObserver>),
    )
    .await;
    let addr = server.local_addr();

    // Validation failures: no observer event.
    let bad_kind = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({"title": "x", "kind": "voice"}),
    )
    .await;
    assert_eq!(bad_kind.status(), StatusCode::BAD_REQUEST);
    // No title derivable: a body whose every line is blank cannot
    // produce one (a leading blank line alone is fine — the first
    // non-blank line titles the capture).
    let no_title = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({"body": "   \n   "}),
    )
    .await;
    assert_eq!(no_title.status(), StatusCode::BAD_REQUEST);
    assert_eq!(body_json(&no_title)["error"], "bad_request");
    assert_eq!(observer.snapshot().len(), 0);

    // Unknown ids: 404, no observer event.
    let missing = bare_request(
        addr,
        Method::DELETE,
        "/v1/captures/01980000-0000-7000-8000-000000000000",
    )
    .await;
    assert_eq!(missing.status(), StatusCode::NOT_FOUND);
    assert_eq!(observer.snapshot().len(), 0);

    // Trash is committed once; the idempotent repeat adds no event.
    let created = json_request(addr, Method::POST, "/v1/captures", json!({"title": "temp"})).await;
    let id = body_json(&created)["id"].as_str().unwrap().to_string();
    let first = bare_request(addr, Method::DELETE, &format!("/v1/captures/{id}")).await;
    assert_eq!(first.status(), StatusCode::OK);
    let stamp = body_json(&first)["trashed_at"].clone();
    let second = bare_request(addr, Method::DELETE, &format!("/v1/captures/{id}")).await;
    assert_eq!(second.status(), StatusCode::OK);
    assert_eq!(body_json(&second)["trashed_at"], stamp);
    assert_eq!(
        observer.snapshot(),
        vec![MutationKind::Capture, MutationKind::Capture]
    );

    // Restore of an already-active capture is idempotent: no event.
    let restored = bare_request(addr, Method::POST, &format!("/v1/captures/{id}/restore")).await;
    assert_eq!(restored.status(), StatusCode::OK);
    let again = bare_request(addr, Method::POST, &format!("/v1/captures/{id}/restore")).await;
    assert_eq!(again.status(), StatusCode::OK);
    assert_eq!(observer.snapshot().len(), 3);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mutations_travel_through_the_sealed_sync_log() {
    // Known vault key so the test can decrypt the sealed payloads the
    // engine wrote: mutations must be indistinguishable from any other
    // engine write (HLC-stamped, sealed, logged).
    let vault = VaultKey::generate();
    let ws = Workspace::new(
        essencia_core::store::Database::open_in_memory().unwrap(),
        DeviceId::generate(),
        vault.clone(),
    )
    .unwrap();
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        all_scopes(),
        None,
    )
    .await;
    let addr = server.local_addr();

    let created = json_request(
        addr,
        Method::POST,
        "/v1/captures",
        json!({"title": "sealed note", "body": "b"}),
    )
    .await;
    let id = body_json(&created)["id"].as_str().unwrap().to_string();
    let task_created = json_request(
        addr,
        Method::POST,
        "/v1/tasks",
        json!({"title": "sealed task"}),
    )
    .await;
    let task_id = body_json(&task_created)["id"].as_str().unwrap().to_string();

    // Every mutation logged exactly one Upsert event with an HLC above
    // the legacy zero stamp, and the sealed payload decrypts to the
    // committed entity.
    let events = ws.with(|db, _| db.events_since(0, 50)).unwrap().unwrap();
    let capture_event = events
        .iter()
        .find(|event| event.entity_id == id)
        .expect("capture event logged");
    assert_eq!(
        capture_event.entity_kind,
        essencia_core::sync::EntityKind::Capture
    );
    assert_eq!(capture_event.op, essencia_core::sync::Op::Upsert);
    assert!(capture_event.hlc > essencia_core::hlc::Hlc::ZERO);
    let decrypted: Capture = capture_event.open(&vault).unwrap();
    assert_eq!(decrypted.title, "sealed note");
    let task_event = events
        .iter()
        .find(|event| event.entity_id == task_id)
        .expect("task event logged");
    assert_eq!(
        task_event.entity_kind,
        essencia_core::sync::EntityKind::Task
    );
    let decrypted_task: Task = task_event.open(&vault).unwrap();
    assert_eq!(decrypted_task.title, "sealed task");

    // Task deletion logs a Delete tombstone event.
    let deleted = bare_request(addr, Method::DELETE, &format!("/v1/tasks/{task_id}")).await;
    assert_eq!(deleted.status(), StatusCode::OK);
    let events = ws.with(|db, _| db.events_since(0, 50)).unwrap().unwrap();
    let tombstone = events
        .iter()
        .rev()
        .find(|event| event.entity_id == task_id)
        .expect("task tombstone logged");
    assert_eq!(tombstone.op, essencia_core::sync::Op::Delete);
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn smart_collections_cannot_be_deleted() {
    let ws = workspace();
    let smart = collection_fixture(
        "tag:ideas",
        essencia_core::domain::CollectionKind::Smart,
        Some("tag:ideas"),
    );
    let smart_id = smart.id.to_string();
    save_collection(&ws, &smart);
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        all_scopes(),
        None,
    )
    .await;
    let addr = server.local_addr();

    let deleted = bare_request(addr, Method::DELETE, &format!("/v1/collections/{smart_id}")).await;
    assert_eq!(deleted.status(), StatusCode::BAD_REQUEST);
    assert_eq!(
        body_json(&deleted)["message"],
        "smart collections cannot be deleted"
    );
    // The collection is untouched and still listed.
    let listed = body_json(&get(addr, "/v1/collections").await);
    let items = listed["items"].as_array().unwrap();
    assert_eq!(items.len(), 1);
    assert_eq!(items[0]["id"], smart_id);
    assert_eq!(items[0]["kind"], "smart");
    assert_eq!(items[0]["rule"], "tag:ideas");
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_mutation_tools_follow_the_same_scope_rules() {
    let ws = workspace();
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        LocalApiScopes {
            write: true,
            update: false,
            delete: false,
        },
        None,
    )
    .await;
    let addr = server.local_addr();

    // create_capture works over MCP.
    let (_, created) = tool_call(
        addr,
        None,
        "create_capture",
        json!({"title": "mcp note", "tags": ["A", "a"]}),
    )
    .await;
    assert_eq!(created["result"]["isError"], false);
    assert_eq!(created["result"]["structuredContent"]["tags"], json!(["a"]));
    let id = created["result"]["structuredContent"]["id"]
        .as_str()
        .unwrap()
        .to_string();

    // update_capture is a known tool but its scope is off: isError
    // scope_disabled, never a JSON-RPC error.
    let (_, patched) = tool_call(
        addr,
        None,
        "update_capture",
        json!({"id": id, "title": "x"}),
    )
    .await;
    assert_eq!(patched["result"]["isError"], true);
    assert_eq!(
        patched["result"]["structuredContent"]["error"],
        "scope_disabled"
    );
    assert_eq!(
        patched["result"]["structuredContent"]["required_scope"],
        "update"
    );

    // list_collections / list_trashed_captures are always available.
    let (_, collections) = tool_call(addr, None, "list_collections", json!({})).await;
    assert_eq!(collections["result"]["isError"], false);
    assert_eq!(
        collections["result"]["structuredContent"]["items"],
        json!([])
    );
    let (_, trashed) = tool_call(addr, None, "list_trashed_captures", json!({})).await;
    assert_eq!(trashed["result"]["isError"], false);
    assert_eq!(trashed["result"]["structuredContent"]["items"], json!([]));

    // discover advertises the enabled scopes.
    let discover = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":9,"method":"server/discover"}"#,
        None,
    )
    .await;
    assert_eq!(
        body_json(&discover)["result"]["_meta"]["io.modelcontextprotocol/serverInfo"]["scopes"],
        json!(["read", "write"])
    );
    server.shutdown().await.unwrap();
}

// ---------------------------------------------------------------------
// ADR-0108 phase 1: post-auth client activity observer.
// ---------------------------------------------------------------------

/// Records every client-activity notification as `(name, surface)`.
#[derive(Default)]
struct ClientRecordingObserver {
    events: std::sync::Mutex<Vec<(String, String)>>,
}

impl ClientRecordingObserver {
    fn snapshot(&self) -> Vec<(String, String)> {
        self.events.lock().unwrap().clone()
    }
}

impl ClientActivityObserver for ClientRecordingObserver {
    fn on_client_activity(&self, client_name: &str, surface: &str) {
        self.events
            .lock()
            .unwrap()
            .push((client_name.to_string(), surface.to_string()));
    }
}

#[tokio::test]
async fn mcp_initialize_reports_client_info_name() {
    let ws = workspace();
    let observer = Arc::new(ClientRecordingObserver::default());
    let server = start_with_client_observer(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        Arc::clone(&observer) as Arc<dyn ClientActivityObserver>,
    )
    .await;
    let addr = server.local_addr();
    let response = request(
        addr,
        hyper::Request::post("/mcp")
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Full::new(Bytes::from(
                r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"opencode"}}}"#,
            )))
            .unwrap(),
    )
    .await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        observer.snapshot(),
        vec![("opencode".to_string(), "mcp".to_string())]
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn mcp_methods_report_sanitized_user_agent_fallback() {
    let ws = workspace();
    let observer = Arc::new(ClientRecordingObserver::default());
    let server = start_with_client_observer(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        Arc::clone(&observer) as Arc<dyn ClientActivityObserver>,
    )
    .await;
    let addr = server.local_addr();
    // No `clientInfo`: the sanitized User-Agent product token wins.
    let response = request(
        addr,
        hyper::Request::post("/mcp")
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .header(header::CONTENT_TYPE, "application/json")
            .header(header::USER_AGENT, "opencode 1.2.3")
            .body(Full::new(Bytes::from(
                r#"{"jsonrpc":"2.0","id":2,"method":"ping"}"#,
            )))
            .unwrap(),
    )
    .await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        observer.snapshot(),
        vec![("opencode".to_string(), "mcp".to_string())]
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn rest_success_reports_sanitized_user_agent() {
    let ws = workspace();
    let observer = Arc::new(ClientRecordingObserver::default());
    let server = start_with_client_observer(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        Arc::clone(&observer) as Arc<dyn ClientActivityObserver>,
    )
    .await;
    let addr = server.local_addr();
    let response = request(
        addr,
        hyper::Request::get("/v1/health")
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .header(header::USER_AGENT, "curl/8.7.1")
            .body(Full::new(Bytes::new()))
            .unwrap(),
    )
    .await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(
        observer.snapshot(),
        vec![("curl".to_string(), "rest".to_string())]
    );
    server.shutdown().await.unwrap();
}

#[tokio::test]
async fn client_observer_never_fires_on_rejected_requests() {
    let ws = workspace();
    let observer = Arc::new(ClientRecordingObserver::default());
    let server = start_with_client_observer(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        Arc::clone(&observer) as Arc<dyn ClientActivityObserver>,
    )
    .await;
    let addr = server.local_addr();

    // No Authorization header: 401, no observer event.
    let anon = get_anon(addr, "/v1/health").await;
    assert_eq!(anon.status(), StatusCode::UNAUTHORIZED);
    assert_eq!(observer.snapshot().len(), 0);

    // Browser Origin (even with a valid token): 403, no observer event.
    let origin = request(
        addr,
        hyper::Request::get("/v1/health")
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .header(header::ORIGIN, "http://localhost")
            .body(Full::new(Bytes::new()))
            .unwrap(),
    )
    .await;
    assert_eq!(origin.status(), StatusCode::FORBIDDEN);
    assert_eq!(observer.snapshot().len(), 0);

    // Authenticated non-2xx (unrouted path): 404, no observer event.
    let missing = get(addr, "/v1/does-not-exist").await;
    assert_eq!(missing.status(), StatusCode::NOT_FOUND);
    assert_eq!(observer.snapshot().len(), 0);

    server.shutdown().await.unwrap();
}

#[test]
fn sanitize_client_label_strips_controls_and_caps_length() {
    // Control characters are stripped before token extraction.
    assert_eq!(
        sanitize_client_label("  cu\u{7}rl/8.7.1  ", "fallback"),
        "curl"
    );
    // The first product token wins: everything before `/` or whitespace.
    assert_eq!(
        sanitize_client_label("opencode 1.2.3", "fallback"),
        "opencode"
    );
    // Hard cap of 64 chars.
    let long = "a".repeat(100);
    assert_eq!(sanitize_client_label(&long, "fallback").chars().count(), 64);
    // Empty, blank, control-only, and separator-only input fall back.
    assert_eq!(sanitize_client_label("", "fallback"), "fallback");
    assert_eq!(sanitize_client_label("   ", "fallback"), "fallback");
    assert_eq!(sanitize_client_label("\u{1}\u{2}", "fallback"), "fallback");
    assert_eq!(sanitize_client_label("/8.7.1", "fallback"), "fallback");
}

// ---------------------------------------------------------------------
// Connection hardening: shutdown revocation + per-peer cap
// ---------------------------------------------------------------------

fn health_request() -> hyper::Request<Full<Bytes>> {
    hyper::Request::get("/v1/health")
        .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
        .body(Full::new(Bytes::new()))
        .unwrap()
}

/// Open one persistent HTTP/1.1 connection and prove it serves a
/// request; the caller keeps the sender (and drive task) alive to
/// hold the server-side connection slot.
async fn persistent_connection(
    addr: SocketAddr,
) -> Option<(http1::SendRequest<Full<Bytes>>, tokio::task::JoinHandle<()>)> {
    let stream = TcpStream::connect(addr).await.ok()?;
    let (mut conn, drive) = http1::handshake(TokioIo::new(stream)).await.ok()?;
    let drive = tokio::spawn(async move {
        let _ = drive.await;
    });
    let response = tokio::time::timeout(
        std::time::Duration::from_secs(5),
        conn.send_request(health_request()),
    )
    .await
    .ok()?
    .ok()?;
    assert_eq!(response.status(), StatusCode::OK);
    response.into_body().collect().await.ok()?;
    Some((conn, drive))
}

#[tokio::test]
async fn shutdown_revokes_keep_alive_connections() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    let (mut conn, drive) = persistent_connection(addr)
        .await
        .expect("first request on the persistent connection");
    // A second request on the same socket proves keep-alive is live
    // before shutdown.
    let response = conn
        .send_request(health_request())
        .await
        .expect("keep-alive second request");
    assert_eq!(response.status(), StatusCode::OK);
    response.into_body().collect().await.unwrap();

    // Shutdown must return promptly even though this client holds an
    // idle keep-alive connection open.
    tokio::time::timeout(std::time::Duration::from_secs(5), server.shutdown())
        .await
        .expect("shutdown is bounded")
        .unwrap();

    // The same socket no longer serves requests: the server closed
    // it after draining, so the next request fails instead of
    // answering with the revoked token.
    let after = tokio::time::timeout(
        std::time::Duration::from_secs(5),
        conn.send_request(health_request()),
    )
    .await
    .expect("post-shutdown request settles");
    assert!(
        after.is_err(),
        "keep-alive request after shutdown must fail"
    );
    drop(conn);
    let _ = tokio::time::timeout(std::time::Duration::from_secs(5), drive).await;
}

#[tokio::test]
async fn per_peer_connection_cap_refuses_the_ninth_connection() {
    let ws = workspace();
    let server = start(ws, TempBlobDir::new().path()).await;
    let addr = server.local_addr();
    // Eight persistent connections from this peer (127.0.0.1), each
    // proven live by a served request, fill the per-peer budget.
    let mut held = Vec::new();
    for _ in 0..8 {
        held.push(
            persistent_connection(addr)
                .await
                .expect("connection within the per-peer cap"),
        );
    }
    // The ninth connection from the same peer is closed at accept:
    // it never serves a request.
    assert!(
        persistent_connection(addr).await.is_none(),
        "ninth connection from one peer must be refused"
    );
    // Releasing one held connection frees its slot for a new one.
    let (conn, drive) = held.pop().unwrap();
    drop(conn);
    drive.abort();
    let mut reopened = None;
    for _ in 0..40 {
        if let Some(opened) = persistent_connection(addr).await {
            reopened = Some(opened);
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    let reopened = reopened.expect("slot freed after a held connection closes");
    held.push(reopened);
    // Shutdown drains/closes every held keep-alive connection.
    tokio::time::timeout(std::time::Duration::from_secs(5), server.shutdown())
        .await
        .expect("shutdown is bounded")
        .unwrap();
    for (conn, drive) in held {
        drop(conn);
        drive.abort();
    }
}

#[tokio::test]
async fn blank_task_status_is_rejected_and_schema_bounds_advertised() {
    let ws = workspace();
    let server = start_scoped(
        Arc::clone(&ws),
        TempBlobDir::new().path(),
        TOKEN,
        2 * 1024 * 1024,
        all_scopes(),
        None,
    )
    .await;
    let addr = server.local_addr();

    // A completed task: an explicit blank status must be 400 on
    // create and on update, never a silent reopen.
    let task_created = json_request(
        addr,
        Method::POST,
        "/v1/tasks",
        json!({"title": "t", "status": "completed"}),
    )
    .await;
    assert_eq!(task_created.status(), StatusCode::CREATED);
    let task_id = body_json(&task_created)["id"].as_str().unwrap().to_string();
    for blank in ["", "  "] {
        let blank_create = json_request(
            addr,
            Method::POST,
            "/v1/tasks",
            json!({"title": "t", "status": blank}),
        )
        .await;
        assert_eq!(blank_create.status(), StatusCode::BAD_REQUEST);
        let blank_patch = json_request(
            addr,
            Method::PATCH,
            &format!("/v1/tasks/{task_id}"),
            json!({"status": blank}),
        )
        .await;
        assert_eq!(blank_patch.status(), StatusCode::BAD_REQUEST);
    }
    let tasks = body_json(&get(addr, "/v1/tasks?status=all").await);
    assert_eq!(tasks["items"][0]["status"], "completed");

    // tools/list advertises the enforced caps as maxLength/maxItems.
    let list = mcp_post(
        addr,
        r#"{"jsonrpc":"2.0","id":2,"method":"tools/list"}"#,
        None,
    )
    .await;
    let tools = body_json(&list)["result"]["tools"]
        .as_array()
        .unwrap()
        .clone();
    let props = |name: &str| {
        tools.iter().find(|tool| tool["name"] == name).unwrap()["inputSchema"]["properties"].clone()
    };
    let create_capture = props("create_capture");
    assert_eq!(create_capture["title"]["maxLength"], 500);
    assert_eq!(create_capture["body"]["maxLength"], 65536);
    assert_eq!(create_capture["tags"]["maxItems"], 32);
    assert_eq!(create_capture["tags"]["items"]["maxLength"], 64);
    assert_eq!(create_capture["links"]["maxItems"], 32);
    assert_eq!(
        create_capture["links"]["items"]["properties"]["url"]["maxLength"],
        2048
    );
    assert_eq!(
        create_capture["links"]["items"]["properties"]["title"]["maxLength"],
        500
    );
    assert_eq!(
        create_capture["links"]["items"]["properties"]["domain"]["maxLength"],
        253
    );
    assert_eq!(create_capture["collection_ids"]["maxItems"], 32);
    assert_eq!(create_capture["created_at"]["maxLength"], 19);
    assert_eq!(props("create_task")["title"]["maxLength"], 500);
    assert_eq!(props("create_task")["due_label"]["maxLength"], 120);
    assert_eq!(props("create_task")["due_at"]["maxLength"], 19);
    assert_eq!(props("update_task")["due_label"]["maxLength"], 120);
    assert_eq!(props("update_task")["due_at"]["maxLength"], 19);
    assert_eq!(
        props("update_capture")["links"]["items"]["properties"]["url"]["maxLength"],
        2048
    );
    assert_eq!(props("update_capture")["tags"]["maxItems"], 32);
    assert_eq!(props("create_collection")["name"]["maxLength"], 120);
    assert_eq!(props("rename_collection")["name"]["maxLength"], 120);
    assert_eq!(props("get_blob")["hash"]["maxLength"], 64);
    assert_eq!(props("search")["q"]["maxLength"], 256);
    assert_eq!(props("list_captures")["tag"]["maxLength"], 64);
    assert_eq!(props("list_captures")["since"]["maxLength"], 19);
    server.shutdown().await.unwrap();
}
