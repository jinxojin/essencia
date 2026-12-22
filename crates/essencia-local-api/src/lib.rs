//! # essencia-local-api
//!
//! Local HTTP + MCP endpoint over the shared workspace (ADR-0105
//! read-only, ADR-0106 opt-in mutable scopes). One loopback TCP
//! listener serves two surfaces:
//!
//! - REST: `GET /v1/{health,stats,captures,captures/{id},tasks,collections,trash,search,blobs/{hash}}`
//!   plus scope-gated `POST`/`PATCH`/`DELETE` mutations on the same
//!   paths (ADR-0106)
//! - MCP Streamable HTTP: `POST /mcp` (JSON-RPC 2.0, protocol versions
//!   `2026-07-28` + `2025-11-25` / `2025-03-26`); `tools/list`
//!   advertises only the tools whose scopes are enabled
//!
//! Zero axum: the HTTP/1.1 server, router, middleware, and query
//! parser are built directly on already-locked `hyper` 1.13.1,
//! `http` 1.6.0, `http-body-util` 0.1.5, `hyper-util` 0.1.22,
//! `tokio` 1.54.1, `subtle` 2.6.1, and `base64` 0.22.1 — no new
//! crates.io packages enter the graph.
//!
//! Security model (see `auth.rs`): every request needs a Bearer token
//! (compared in constant time against a precomputed BLAKE3 digest),
//! browser `Origin` headers are refused, responses carry
//! `nosniff` + `no-store`, and request bodies are capped at 256 KiB.
//! Reads are always on; the three mutable scopes (`write`, `update`,
//! `delete`) are all default OFF (`scopes.rs`), so the default
//! configuration is byte-for-byte the v1 read-only contract. Internal
//! sync fields never leave the process (`dto.rs`).

pub mod dto;
pub mod mcp;
pub mod mutate;
pub mod query;
pub mod scopes;

mod auth;
mod mime;
mod rest;

use std::future::Future;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::Arc;
use std::time::Duration;

use http::{Method, StatusCode, header};
use http_body_util::{BodyExt, Full, Limited};
use hyper::body::{Bytes, Incoming};
use hyper::server::conn::http1;
use hyper::service::Service;
use hyper_util::rt::{TokioIo, TokioTimer};
use tokio::net::TcpListener;
use tokio::sync::{Semaphore, oneshot};
use tokio::task::{JoinError, JoinHandle};

use crate::auth::BearerGuard;
use crate::dto::ApiError;
use crate::mutate::MutationObserver;
use crate::query::LocalApiService;
use crate::rest::parse_query;
use crate::scopes::LocalApiScopes;

/// Default cap for MCP `get_blob` inline base64 payloads (2 MiB).
pub const DEFAULT_MAX_INLINE_BLOB_BYTES: usize = 2 * 1024 * 1024;

/// Notified strictly **after** the Bearer check and Origin guard pass,
/// once per client request that reaches surface dispatch (ADR-0108
/// phase 1). Implementations must be thread-safe and must never block
/// (the local API runs callbacks on its tokio runtime). Callbacks
/// receive only a sanitized client label and the surface name — never
/// tokens, headers, bodies, or any payload.
pub trait ClientActivityObserver: Send + Sync {
    /// One authenticated client request. `surface` is `"mcp"` or
    /// `"rest"`; `client_name` is the sanitized label (see
    /// [`sanitize_client_label`]).
    fn on_client_activity(&self, client_name: &str, surface: &str);
}

/// Sanitize an attacker-controlled client label (ADR-0108 phase 1):
/// trim, strip control characters, keep the first product token (the
/// part before the first `/` or whitespace, e.g. `curl/8.7.1` ->
/// `curl`), cap at 64 chars, and return `fallback` when nothing
/// remains. The result is safe to display, log, or store.
pub fn sanitize_client_label(raw: &str, fallback: &str) -> String {
    let cleaned: String = raw.trim().chars().filter(|c| !c.is_control()).collect();
    let token: String = cleaned
        .chars()
        .take_while(|c| *c != '/' && !c.is_whitespace())
        .collect();
    let capped: String = token.chars().take(64).collect();
    if capped.is_empty() {
        fallback.to_string()
    } else {
        capped
    }
}

/// Hard cap on concurrently served connections (LAN/Tailscale
/// hardening): excess connections wait for a permit instead of being
/// accepted and queued unboundedly; shutdown wakes the waiter.
const MAX_CONNECTIONS: usize = 32;

/// Deadline for a client to transmit its full request headers
/// (slowloris hardening). Requires the hyper timer, set below.
const HEADER_READ_TIMEOUT: Duration = Duration::from_secs(10);

/// Header carrying the MCP protocol version on `POST /mcp`.
const MCP_PROTOCOL_HEADER: http::HeaderName = http::HeaderName::from_static("mcp-protocol-version");

/// Server configuration. `bearer_token` must be at least
/// [`auth::MIN_TOKEN_LEN`] characters (enforced at `start`).
pub struct LocalApiConfig {
    /// Loopback-first bind address (tests use port 0).
    pub bind_addr: SocketAddr,
    /// Shared secret for the Bearer scheme.
    pub bearer_token: String,
    /// Content-addressed blob directory (`<hash>` files).
    pub blob_dir: PathBuf,
    /// Cap for MCP `get_blob` inline base64 payloads.
    pub max_inline_blob_bytes: usize,
    /// Opt-in mutable scopes (ADR-0106); [`LocalApiScopes::default`]
    /// is the v1 read-only contract.
    pub scopes: LocalApiScopes,
    /// Notified strictly after each committed mutation, once the
    /// workspace lock is released (ADR-0106). `None` = no observer.
    pub observer: Option<Arc<dyn MutationObserver>>,
    /// Notified strictly after the Bearer check passes, once per client
    /// request reaching surface dispatch (ADR-0108 phase 1). `None` =
    /// no observer. Receives only sanitized labels — never tokens,
    /// headers, or payloads.
    pub client_observer: Option<Arc<dyn ClientActivityObserver>>,
}

impl LocalApiConfig {
    /// Constructor with the default inline-blob cap and the v1
    /// read-only scope set.
    pub fn new(
        bind_addr: SocketAddr,
        bearer_token: impl Into<String>,
        blob_dir: impl Into<PathBuf>,
    ) -> Self {
        Self {
            bind_addr,
            bearer_token: bearer_token.into(),
            blob_dir: blob_dir.into(),
            max_inline_blob_bytes: DEFAULT_MAX_INLINE_BLOB_BYTES,
            scopes: LocalApiScopes::default(),
            observer: None,
            client_observer: None,
        }
    }

    /// Opt in one mutable scope (ADR-0106), for the shell's settings
    /// wiring.
    pub fn with_scope(mut self, scopes: LocalApiScopes) -> Self {
        self.scopes = scopes;
        self
    }
}

/// Startup failures. Deliberately small: the token check and the
/// bind are the only things that can fail before serving.
#[derive(Debug, thiserror::Error)]
pub enum LocalApiError {
    /// Bearer token missing or shorter than 16 characters.
    #[error("bearer token must be at least 16 characters")]
    InvalidToken,
    /// TCP bind failed.
    #[error("failed to bind {addr}: {source}")]
    Bind {
        /// Requested bind address.
        addr: SocketAddr,
        /// Underlying OS error.
        source: std::io::Error,
    },
    /// The accept-loop task failed or was cancelled.
    #[error("server task failed: {0}")]
    Join(#[from] JoinError),
}

/// One running local API server. `shutdown` closes the listener
/// immediately (subsequent TCP connects fail) and joins the accept
/// loop; in-flight connections finish naturally.
pub struct LocalApiServer {
    local_addr: SocketAddr,
    shutdown_tx: Option<oneshot::Sender<()>>,
    task: Option<JoinHandle<()>>,
}

impl LocalApiServer {
    /// Bind and spawn the server. Returns once the listener is live;
    /// `local_addr` reports the bound port (useful for port 0).
    pub async fn start(
        workspace: Arc<essencia_core::workspace::Workspace>,
        config: LocalApiConfig,
    ) -> Result<Self, LocalApiError> {
        if config.bearer_token.chars().count() < auth::MIN_TOKEN_LEN {
            return Err(LocalApiError::InvalidToken);
        }
        let listener = TcpListener::bind(config.bind_addr)
            .await
            .map_err(|source| LocalApiError::Bind {
                addr: config.bind_addr,
                source,
            })?;
        let local_addr = listener
            .local_addr()
            .map_err(|source| LocalApiError::Bind {
                addr: config.bind_addr,
                source,
            })?;
        let router = Router {
            service: Arc::new(LocalApiService::new(
                workspace,
                config.blob_dir,
                config.max_inline_blob_bytes,
                config.scopes,
                config.observer,
                config.client_observer,
            )),
            guard: BearerGuard::new(&config.bearer_token),
        };
        let (shutdown_tx, mut shutdown_rx) = oneshot::channel::<()>();
        // Connection gate: at most `MAX_CONNECTIONS` connections are
        // served at once. Waiters wake on shutdown, so `shutdown()`
        // stays immediate even when permits are exhausted.
        let semaphore = Arc::new(Semaphore::new(MAX_CONNECTIONS));
        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    accepted = listener.accept() => {
                        let Ok((stream, _peer)) = accepted else {
                            break;
                        };
                        // Wait for a connection permit, but never block
                        // shutdown behind one. The permit is owned by the
                        // connection task and released when it ends.
                        let permit = tokio::select! {
                            acquired = Arc::clone(&semaphore).acquire_owned() => acquired.ok(),
                            _ = &mut shutdown_rx => None,
                        };
                        let Some(permit) = permit else {
                            break;
                        };
                        let conn = http1::Builder::new()
                            .timer(TokioTimer::new())
                            .header_read_timeout(HEADER_READ_TIMEOUT)
                            .serve_connection(TokioIo::new(stream), router.clone());
                        tokio::spawn(async move {
                            let _permit = permit;
                            // Connection IO errors (client gone, malformed
                            // request line) end the connection; nothing to log.
                            let _ = conn.await;
                        });
                    }
                    _ = &mut shutdown_rx => break,
                }
            }
        });
        Ok(Self {
            local_addr,
            shutdown_tx: Some(shutdown_tx),
            task: Some(task),
        })
    }

    /// The bound address (host + real port).
    pub fn local_addr(&self) -> SocketAddr {
        self.local_addr
    }

    /// Signal shutdown, close the listener, and join the accept loop.
    pub async fn shutdown(mut self) -> Result<(), LocalApiError> {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
        if let Some(task) = self.task.take() {
            task.await?;
        }
        Ok(())
    }
}

/// Authenticated router: Origin guard -> Bearer check -> surface
/// dispatch, with the 256 KiB body cap applied before any handler.
#[derive(Clone)]
struct Router {
    service: Arc<LocalApiService>,
    guard: BearerGuard,
}

impl Service<hyper::Request<Incoming>> for Router {
    type Response = hyper::Response<Full<Bytes>>;
    type Error = std::convert::Infallible;
    type Future = Pin<Box<dyn Future<Output = Result<Self::Response, Self::Error>> + Send>>;

    fn call(&self, req: hyper::Request<Incoming>) -> Self::Future {
        let Router { service, guard } = self.clone();
        Box::pin(async move {
            // 1. DNS-rebinding guard: any browser Origin is refused.
            if req.headers().contains_key(header::ORIGIN) {
                return Ok(auth::forbidden_origin());
            }
            // 2. Constant-time Bearer check (no unauthenticated route).
            if !guard.check(req.headers().get(header::AUTHORIZATION)) {
                return Ok(auth::unauthorized());
            }
            let method = req.method().clone();
            let path = req.uri().path().to_string();
            let is_mcp = path == "/mcp";
            // Client label source (ADR-0108 phase 1): read only after
            // both guards passed; owned so the body read can move `req`.
            let user_agent = req
                .headers()
                .get(header::USER_AGENT)
                .and_then(|value| value.to_str().ok())
                .map(str::to_string);
            // 3. Surface dispatch; method checks happen per surface.
            if is_mcp {
                // Method check BEFORE reading the body: GET/DELETE/etc.
                // must not pull any bytes off the wire.
                if method != Method::POST {
                    return Ok(auth::method_not_allowed("POST"));
                }
                let protocol = req
                    .headers()
                    .get(MCP_PROTOCOL_HEADER)
                    .and_then(|value| value.to_str().ok())
                    .map(str::to_string);
                let body = match read_limited_body(req).await {
                    Ok(body) => body,
                    Err(response) => return Ok(response),
                };
                return Ok(mcp::handle(
                    service,
                    &method,
                    protocol.as_deref(),
                    user_agent.as_deref(),
                    body,
                )
                .await);
            }
            if path.starts_with("/v1/") {
                // REST surface: bodies are read (under the 256 KiB cap)
                // for POST/PATCH only; GET/DELETE never pull bytes off
                // the wire. Unknown methods/paths answer 405/404 inside
                // `rest::route` with the matched path's own Allow list.
                let query = parse_query(req.uri().query().unwrap_or(""));
                let body = match method {
                    Method::POST | Method::PATCH => match read_limited_body(req).await {
                        Ok(body) => body,
                        Err(response) => return Ok(response),
                    },
                    _ => Bytes::new(),
                };
                let response = {
                    // The observer Arc is read before `service` moves
                    // into `rest::route`.
                    let client_observer = service.client_observer.clone();
                    let response = rest::route(service, &method, &path, &query, body).await;
                    // Only successful REST responses report client
                    // activity (ADR-0108 phase 1); 4xx/5xx never fire.
                    if response.status().is_success() {
                        notify_client_activity(
                            &client_observer,
                            user_agent.as_deref(),
                            "HTTP client",
                            "rest",
                        );
                    }
                    response
                };
                return Ok(response);
            }
            Ok(error_response(&ApiError::NotFound))
        })
    }
}

/// Fire the optional client-activity observer with a sanitized label
/// (ADR-0108 phase 1). `fallback` is the label used when no header
/// value yields one; `surface` is `"mcp"` or `"rest"`.
fn notify_client_activity(
    observer: &Option<Arc<dyn ClientActivityObserver>>,
    user_agent: Option<&str>,
    fallback: &str,
    surface: &str,
) {
    if let Some(observer) = observer {
        let label = sanitize_client_label(user_agent.unwrap_or(""), fallback);
        observer.on_client_activity(&label, surface);
    }
}

/// Read a request body under the 256 KiB cap; `Err` carries the
/// `413` response for oversized bodies.
async fn read_limited_body(
    req: hyper::Request<Incoming>,
) -> Result<Bytes, hyper::Response<Full<Bytes>>> {
    let limited = Limited::new(req.into_body(), auth::MAX_BODY_BYTES);
    match limited.collect().await {
        Ok(collected) => Ok(collected.to_bytes()),
        Err(_) => Err(auth::payload_too_large()),
    }
}

/// Shared `{error, message}` JSON error for unrouted paths.
fn error_response(err: &ApiError) -> hyper::Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::from_u16(err.status()).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR),
        &err.json_body(),
    )
}
