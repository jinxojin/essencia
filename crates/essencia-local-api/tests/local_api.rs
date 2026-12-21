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
use essencia_local_api::{LocalApiConfig, LocalApiError, LocalApiServer};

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
    start_with(ws, blob_dir, TOKEN, 2 * 1024 * 1024).await
}

async fn start_with(
    ws: Arc<Workspace>,
    blob_dir: PathBuf,
    token: &str,
    max_inline: usize,
) -> LocalApiServer {
    let config = LocalApiConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        bearer_token: token.to_string(),
        blob_dir,
        max_inline_blob_bytes: max_inline,
    };
    LocalApiServer::start(ws, config).await.unwrap()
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
    assert_eq!(stats["schema_version"], 8);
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

    // tools/list: six annotated read-only tools + resultType + cache metadata.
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
    assert_eq!(tools.len(), 6);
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
