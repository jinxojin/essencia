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
//! A non-loopback (LAN) bind additionally accepts only loopback,
//! RFC 1918, CGNAT, and link-local peers; HTTP itself is unencrypted,
//! so the token and responses are cleartext on that network.
//! Connections are capped in total and per peer, body reads and
//! handlers time out, and `shutdown` drains in-flight responses
//! before closing keep-alive connections.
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

use std::collections::HashMap;
use std::future::Future;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use http::{Method, StatusCode, header};
use http_body_util::{BodyExt, Full, Limited};
use hyper::body::{Bytes, Incoming};
use hyper::server::conn::http1;
use hyper::service::Service;
use hyper_util::rt::{TokioIo, TokioTimer};
use tokio::net::TcpListener;
use tokio::sync::{Semaphore, oneshot, watch};
use tokio::task::{JoinError, JoinHandle, JoinSet};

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
/// hardening): excess connections are closed at accept instead of
/// being queued unboundedly.
const MAX_CONNECTIONS: usize = 32;

/// Hard cap on concurrently served connections from one peer IP, so a
/// single LAN client cannot hold every connection slot.
const MAX_CONNECTIONS_PER_PEER: usize = 8;

/// Deadline for a client to transmit its full request headers
/// (slowloris hardening). Requires the hyper timer, set below.
const HEADER_READ_TIMEOUT: Duration = Duration::from_secs(10);

/// Deadline for a client to transmit its full request body once the
/// headers are in (slowloris hardening, same budget as headers).
const BODY_READ_TIMEOUT: Duration = Duration::from_secs(10);

/// Deadline for one request handler (body read included) to produce
/// its response. Handlers run their storage work on blocking threads;
/// on expiry the client gets `504` and the connection closes, but an
/// already-started blocking write is not cancelled and may still
/// commit — the same contract as a client disconnect mid-request.
const HANDLER_TIMEOUT: Duration = Duration::from_secs(30);

/// Grace period after the shutdown signal for in-flight responses to
/// finish before remaining connections are aborted, and again for
/// aborted tasks to reap. Total `shutdown` time stays bounded by
/// roughly twice this value even if a handler never yields.
const SHUTDOWN_DRAIN_TIMEOUT: Duration = Duration::from_millis(500);

/// Pause before retrying after a failed `accept`. Transient accept
/// failures (a peer aborting mid-handshake, momentary fd exhaustion
/// under a connection burst) must not kill the server: the listener
/// stays open and the loop retries, but the pause keeps a persistent
/// failure from busy-spinning. Shutdown still wins between retries,
/// delayed by at most this much.
const ACCEPT_ERROR_BACKOFF: Duration = Duration::from_millis(50);

/// One `accept` outcome for the serve loop: the accepted pair, or
/// `None` after backing off on error so the caller retries instead
/// of terminating the server on a transient failure.
async fn accepted_or_backoff<T>(accepted: std::io::Result<T>, backoff: Duration) -> Option<T> {
    match accepted {
        Ok(pair) => Some(pair),
        Err(_) => {
            tokio::time::sleep(backoff).await;
            None
        }
    }
}

/// Collapse an IPv4-mapped IPv6 address (`::ffff:a.b.c.d`, seen when
/// a dual-stack listener accepts an IPv4 peer) to its IPv4 form, so
/// the LAN allowlist and the per-peer cap see one identity per peer.
fn normalize_ip(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => IpAddr::V4(v4),
            None => IpAddr::V6(v6),
        },
        IpAddr::V4(_) => ip,
    }
}

/// Whether `peer` may talk to a server bound to `bind`. A loopback
/// bind is unchanged (only loopback peers can reach it at all). Any
/// other bind — `0.0.0.0`, `::`, or a specific LAN address — accepts
/// only loopback, RFC 1918, CGNAT `100.64.0.0/10` (Tailscale), and
/// link-local peers; everything else is closed at accept, before the
/// Bearer check, so a routed public source never reaches the router.
fn peer_allowed(bind: IpAddr, peer: IpAddr) -> bool {
    if bind.is_loopback() {
        return true;
    }
    match normalize_ip(peer) {
        IpAddr::V4(v4) => ipv4_peer_allowed(v4),
        IpAddr::V6(v6) => ipv6_peer_allowed(v6),
    }
}

fn ipv4_peer_allowed(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        // CGNAT 100.64.0.0/10 (Tailscale assigns from this range).
        || (a == 100 && (64..=127).contains(&b))
}

fn ipv6_peer_allowed(ip: Ipv6Addr) -> bool {
    ip.is_loopback() || ip.is_unique_local() || ip.is_unicast_link_local()
}

/// Per-peer-IP connection accounting. The returned permit is an RAII
/// guard: dropping it (connection end, abort, or an accept-path early
/// return) releases the slot on every exit path.
#[derive(Clone, Default)]
struct PeerLimiter {
    counts: Arc<Mutex<HashMap<IpAddr, usize>>>,
}

struct PeerPermit {
    limiter: PeerLimiter,
    peer: IpAddr,
}

impl PeerLimiter {
    /// Take one slot for `peer`, or `None` when it already holds
    /// [`MAX_CONNECTIONS_PER_PEER`] connections.
    fn try_acquire(&self, peer: IpAddr) -> Option<PeerPermit> {
        let peer = normalize_ip(peer);
        let mut counts = self.lock_counts();
        let count = counts.entry(peer).or_insert(0);
        if *count >= MAX_CONNECTIONS_PER_PEER {
            return None;
        }
        *count += 1;
        Some(PeerPermit {
            limiter: self.clone(),
            peer,
        })
    }

    fn lock_counts(&self) -> std::sync::MutexGuard<'_, HashMap<IpAddr, usize>> {
        // A poisoned lock only means a holder panicked mid-update of a
        // plain counter map; the counts stay usable, and refusing
        // every future connection would be the worse failure.
        self.counts
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for PeerPermit {
    fn drop(&mut self) {
        let mut counts = self.limiter.lock_counts();
        if let Some(count) = counts.get_mut(&self.peer) {
            *count = count.saturating_sub(1);
            if *count == 0 {
                counts.remove(&self.peer);
            }
        }
    }
}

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
/// immediately (subsequent TCP connects fail), signals every tracked
/// connection to close after its in-flight response, and aborts any
/// connection still open after [`SHUTDOWN_DRAIN_TIMEOUT`].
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
        let bind_ip = config.bind_addr.ip();
        let (shutdown_tx, mut shutdown_rx) = oneshot::channel::<()>();
        // Revocation signal fanned out to every connection task: on
        // shutdown each one gracefully closes after its in-flight
        // response instead of serving keep-alive requests forever
        // with a token the user just turned off (or rotated).
        let (conn_shutdown_tx, conn_shutdown_rx) = watch::channel(false);
        // Connection gates: at most `MAX_CONNECTIONS` connections in
        // total and `MAX_CONNECTIONS_PER_PEER` per peer IP are served
        // at once. Both permits are RAII guards owned by the
        // connection task and released on every exit path.
        let semaphore = Arc::new(Semaphore::new(MAX_CONNECTIONS));
        let peer_limiter = PeerLimiter::default();
        let task = tokio::spawn(async move {
            // Every spawned connection is tracked so shutdown can
            // drain, then abort, the exact set still open.
            let mut connections = JoinSet::new();
            loop {
                tokio::select! {
                    accepted = listener.accept() => {
                        // One failed accept (aborted handshake,
                        // transient EMFILE) is not a dead listener:
                        // back off briefly and keep serving. Existing
                        // connections are unaffected and free their
                        // fds as they finish.
                        let Some((stream, peer)) =
                            accepted_or_backoff(accepted, ACCEPT_ERROR_BACKOFF).await
                        else {
                            continue;
                        };
                        // LAN allowlist first: a disallowed peer is
                        // closed before it can consume a permit or
                        // reach the Bearer check.
                        if !peer_allowed(bind_ip, peer.ip()) {
                            drop(stream);
                            continue;
                        }
                        let Some(peer_permit) = peer_limiter.try_acquire(peer.ip()) else {
                            drop(stream);
                            continue;
                        };
                        let Ok(permit) = Arc::clone(&semaphore).try_acquire_owned() else {
                            // `peer_permit` drops here, releasing the
                            // per-peer slot for the refused connection.
                            drop(stream);
                            continue;
                        };
                        let conn = http1::Builder::new()
                            .timer(TokioTimer::new())
                            .header_read_timeout(HEADER_READ_TIMEOUT)
                            .serve_connection(TokioIo::new(stream), router.clone());
                        let mut conn_shutdown_rx = conn_shutdown_rx.clone();
                        connections.spawn(async move {
                            let _permit = permit;
                            let _peer_permit = peer_permit;
                            tokio::pin!(conn);
                            // Connection IO errors (client gone, malformed
                            // request line) end the connection; nothing to log.
                            if *conn_shutdown_rx.borrow() {
                                conn.as_mut().graceful_shutdown();
                                let _ = conn.await;
                                return;
                            }
                            tokio::select! {
                                result = &mut conn => {
                                    let _ = result;
                                }
                                changed = conn_shutdown_rx.changed() => {
                                    // Drain first: graceful shutdown
                                    // lets the in-flight response (a
                                    // committing write included) flush,
                                    // then closes instead of taking the
                                    // next keep-alive request. A closed
                                    // sender means the server is gone;
                                    // close the same way.
                                    let _ = changed;
                                    conn.as_mut().graceful_shutdown();
                                    let _ = conn.await;
                                }
                            }
                        });
                    }
                    // Reap finished connections so the set (and its
                    // permits' bookkeeping) cannot grow unboundedly
                    // over a long-lived server. `join_next` is
                    // cancel-safe: losing the select race keeps the
                    // task tracked.
                    Some(_) = connections.join_next(), if !connections.is_empty() => {}
                    _ = &mut shutdown_rx => break,
                }
            }
            // Stop accepting before draining: dropping the listener
            // refuses new connects while in-flight responses finish.
            drop(listener);
            let _ = conn_shutdown_tx.send(true);
            let drain = async { while connections.join_next().await.is_some() {} };
            if tokio::time::timeout(SHUTDOWN_DRAIN_TIMEOUT, drain)
                .await
                .is_err()
            {
                // A connection outlived the grace period (idle body
                // trickle, wedged handler): abort what remains and
                // reap with the same bound, so `shutdown()` returns
                // even if an aborted task is stuck in blocking work.
                connections.abort_all();
                let reap = async { while connections.join_next().await.is_some() {} };
                let _ = tokio::time::timeout(SHUTDOWN_DRAIN_TIMEOUT, reap).await;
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

    /// Signal shutdown, close the listener, drain in-flight
    /// responses, close keep-alive connections, and join the accept
    /// loop. Bounded by roughly twice [`SHUTDOWN_DRAIN_TIMEOUT`]
    /// after the listener closes, even with wedged connections.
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
            // One deadline for the whole request (auth, body read,
            // handler): a slow body or a wedged handler cannot hold
            // a connection slot indefinitely. See `HANDLER_TIMEOUT`
            // for the already-started-blocking-write contract.
            match tokio::time::timeout(HANDLER_TIMEOUT, async move {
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
            .await
            {
                Ok(result) => result,
                Err(_elapsed) => Ok(handler_timeout()),
            }
        })
    }
}

/// `504` when a request outlives [`HANDLER_TIMEOUT`].
fn handler_timeout() -> hyper::Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::GATEWAY_TIMEOUT,
        &serde_json::json!({
            "error": "handler_timeout",
            "message": "request handler timed out",
        })
        .to_string(),
    )
}

/// `408` when a request body outlives [`BODY_READ_TIMEOUT`].
fn body_read_timeout() -> hyper::Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::REQUEST_TIMEOUT,
        &serde_json::json!({
            "error": "body_read_timeout",
            "message": "request body read timed out",
        })
        .to_string(),
    )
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

/// Read a request body under the 256 KiB cap and the
/// [`BODY_READ_TIMEOUT`] deadline; `Err` carries the `413` response
/// for oversized bodies and the `408` response for a body that
/// trickles past the deadline. Dropping the collect future on
/// timeout closes the request stream; hyper then closes the
/// connection after the response, so unread body bytes can never be
/// parsed as the next keep-alive request.
async fn read_limited_body(
    req: hyper::Request<Incoming>,
) -> Result<Bytes, hyper::Response<Full<Bytes>>> {
    let limited = Limited::new(req.into_body(), auth::MAX_BODY_BYTES);
    match tokio::time::timeout(BODY_READ_TIMEOUT, limited.collect()).await {
        Ok(Ok(collected)) => Ok(collected.to_bytes()),
        Ok(Err(_)) => Err(auth::payload_too_large()),
        Err(_elapsed) => Err(body_read_timeout()),
    }
}

/// Shared `{error, message}` JSON error for unrouted paths.
fn error_response(err: &ApiError) -> hyper::Response<Full<Bytes>> {
    auth::json_response(
        StatusCode::from_u16(err.status()).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR),
        &err.json_body(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(text: &str) -> IpAddr {
        text.parse().unwrap()
    }

    #[test]
    fn lan_bind_allows_only_local_peer_ranges() {
        for bind in ["0.0.0.0", "::", "192.168.1.20"] {
            for peer in [
                // Loopback, RFC 1918 (all three ranges), CGNAT,
                // and link-local.
                "127.0.0.1",
                "127.53.0.9",
                "10.0.0.1",
                "10.255.255.254",
                "172.16.0.1",
                "172.31.255.254",
                "192.168.0.1",
                "192.168.255.254",
                "100.64.0.1",
                "100.127.255.254",
                "169.254.0.1",
                "169.254.255.254",
                "::1",
                "fc00::1",
                "fd7a:115c:a1e0::1",
                "fdff:ffff::1",
                "fe80::1",
                "febf:ffff::1",
                // IPv4-mapped forms of allowed IPv4 peers.
                "::ffff:127.0.0.1",
                "::ffff:192.168.1.5",
                "::ffff:100.100.1.2",
            ] {
                assert!(peer_allowed(ip(bind), ip(peer)), "{bind} <- {peer}");
            }
            for peer in [
                // Just outside each allowed range, plus public and
                // documentation addresses.
                "11.0.0.1",
                "172.15.255.254",
                "172.32.0.1",
                "192.167.0.1",
                "192.169.0.1",
                "100.63.255.254",
                "100.128.0.1",
                "169.253.0.1",
                "169.255.0.1",
                "8.8.8.8",
                "198.51.100.8",
                "0.0.0.0",
                "::",
                "fbff:ffff::1",
                "fe00::1",
                "fe7f:ffff::1",
                "fec0::1",
                "2001:db8::1",
                "::ffff:8.8.8.8",
                "::ffff:100.128.0.1",
            ] {
                assert!(!peer_allowed(ip(bind), ip(peer)), "{bind} <- {peer}");
            }
        }
    }

    #[test]
    fn loopback_bind_is_unchanged() {
        // Only loopback peers can reach a loopback bind; the
        // allowlist must not second-guess that.
        for bind in ["127.0.0.1", "::1"] {
            assert!(peer_allowed(ip(bind), ip("127.0.0.1")));
            assert!(peer_allowed(ip(bind), ip("::1")));
        }
    }

    #[test]
    fn per_peer_cap_counts_and_releases() {
        let limiter = PeerLimiter::default();
        let peer = ip("192.168.1.5");
        let mut permits: Vec<PeerPermit> = (0..MAX_CONNECTIONS_PER_PEER)
            .map(|_| limiter.try_acquire(peer).expect("slot within cap"))
            .collect();
        // The next connection from the same peer is refused, while a
        // different peer still gets a slot.
        assert!(limiter.try_acquire(peer).is_none());
        let other = limiter
            .try_acquire(ip("192.168.1.6"))
            .expect("other peer unaffected");
        // The IPv4-mapped form is the same peer, not a fresh budget.
        assert!(limiter.try_acquire(ip("::ffff:192.168.1.5")).is_none());
        // Dropping one permit (connection end / abort / early return)
        // frees exactly one slot.
        permits.pop();
        let reused = limiter.try_acquire(peer).expect("slot freed on drop");
        assert!(limiter.try_acquire(peer).is_none());
        drop(reused);
        drop(other);
        drop(permits);
        // Every slot is back once all guards drop.
        let _all: Vec<PeerPermit> = (0..MAX_CONNECTIONS_PER_PEER)
            .map(|_| limiter.try_acquire(peer).expect("slot after full release"))
            .collect();
    }

    #[tokio::test]
    async fn accept_error_backs_off_instead_of_terminating() {
        // A transient accept failure yields no connection but waits
        // out the backoff, so the serve loop retries at a bounded
        // rate instead of breaking (or busy-spinning).
        let backoff = Duration::from_millis(20);
        let started = std::time::Instant::now();
        let failed: std::io::Result<()> =
            Err(std::io::Error::from(std::io::ErrorKind::ConnectionAborted));
        assert!(accepted_or_backoff(failed, backoff).await.is_none());
        assert!(started.elapsed() >= backoff);
        // The next, successful accept passes straight through.
        assert_eq!(
            accepted_or_backoff(Ok(7), backoff).await,
            Some(7),
            "a recovered listener serves again"
        );
    }
}
