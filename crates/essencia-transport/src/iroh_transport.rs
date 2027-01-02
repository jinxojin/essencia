//! Direct peer-to-peer sync over `iroh` (ADR-0002), behind the `iroh` feature.
//!
//! One QUIC connection carries two bidirectional streams per side:
//! the stream a side opens carries its `Hello`, its outbound `Batch` frames,
//! and its `Done`, and receives that side's `Ack`s back; the stream it accepts
//! carries the peer's outbound, and this side writes its `Ack`s back on it.
//! Each side interleaves one write with a read on both streams, so there is
//! no lockstep, no polling, and no head-of-line dependency between the two
//! directions.
//!
//! The engine and database stay synchronous; only the byte pipe is async.
//! Nothing here understands plaintext — the same sealed `EventBatch` frames
//! as every other transport.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use iroh::EndpointId;
use iroh::address_lookup::memory::MemoryLookup;
use iroh::address_lookup::{EndpointData, EndpointInfo};
use iroh::endpoint::presets::Minimal;
use iroh::endpoint::{Connection, Endpoint, RecvStream};

use crate::blobs::{BlobError, BlobExchange, BlobOffer, BlobReceiver, BlobSender};
use crate::framing::{Decoder, FrameError, Message, encode_frame};
pub use crate::pairing::PAIR_ALPN;
use crate::pairing::{
    PairDecoder, PairError, PairMessage, PairRequestPayload, encode_pair_frame, open_pair_request,
    seal_pair_request,
};
use crate::session::{SessionError, dynamic_blob_exchange, handle_message, next_batch};
use essencia_core::crypto::VaultKey;
use essencia_core::engine::{DEFAULT_BATCH_LIMIT, SyncEngine};
use essencia_core::ids::DeviceId;
use essencia_core::store::Database;
use essencia_core::workspace::Workspace;

/// ALPN for the sync protocol.
pub const ALPN: &[u8] = b"essencia-sync/v1";

/// Deadline for the pre-authentication half of a connection: the QUIC
/// connecting wait plus accepting the peer's stream and receiving its
/// `Hello`. A stalled or hostile peer cannot hold a listener open forever.
pub const HANDSHAKE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);

/// Cap on decoded frames buffered while waiting for the peer's `Hello`.
/// Legitimate peers send `Hello` first; anything else queued behind is
/// bounded so a hostile peer cannot exhaust memory with tiny frames.
pub const MAX_PRE_AUTH_PENDING: usize = 64;

/// Deadline for one outbound dial in [`sync_now`]. Same budget as the
/// inbound handshake: a peer that cannot finish QUIC connection setup
/// inside it is unreachable for this attempt, and the caller (not a
/// hung future) decides whether to retry. The blob sync entry point
/// keeps its own longer discovery-retry budget.
pub const DIAL_TIMEOUT: std::time::Duration = HANDSHAKE_TIMEOUT;

/// Cap on inbound connections in the pre-authentication phase
/// (QUIC connecting wait plus the peer `Hello`/pairing check) that
/// [`serve_loop_with_blobs`] works on at once. Excess connection
/// attempts are refused immediately instead of queueing unboundedly;
/// the dialling peer can retry. A silent peer therefore occupies one
/// pending slot for at most the handshake deadlines, never the whole
/// listener.
pub const MAX_PENDING_HANDSHAKES: usize = 4;

/// Cap on authenticated sync sessions [`serve_loop_with_blobs`] runs
/// concurrently. Sessions are independent (the workspace lock is only
/// held per synchronous operation, cursors advance monotonically and
/// the log dedupes), so a long session must not starve other paired
/// peers; excess authenticated peers are dropped and can retry.
pub const MAX_CONCURRENT_SESSIONS: usize = 4;

/// Cap on concurrent authenticated sessions from one peer endpoint,
/// so a single paired peer (retry storm, stuck session) cannot take
/// every session slot. Two allows a redial to overlap the session it
/// replaces.
pub const MAX_SESSIONS_PER_PEER: usize = 2;

/// Grace period for in-flight serve tasks to observe cancellation
/// and finish after [`serve_loop_with_blobs`] stops accepting,
/// before the remaining tasks are aborted. Sessions are safe to
/// abort: cursors only advance on Ack and received blobs are only
/// handed to the callback once hash-verified, so an aborted session
/// is retried cleanly.
const SESSION_DRAIN_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(2);

/// What one session accomplished.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct SessionStats {
    /// Outbound batch frames written.
    pub batches_sent: usize,
    /// Events inside those frames.
    pub events_sent: usize,
    /// Inbound events written to the local store.
    pub applied: usize,
    /// Inbound events already known.
    pub duplicate: usize,
    /// Inbound events older than the local row.
    pub stale: usize,
    /// Inbound events that failed to decode (surface these to the user).
    pub failed: usize,
    /// Blobs sent and ACKed `ok` by the peer.
    pub blobs_sent: usize,
    /// Blobs received and hash-verified.
    pub blobs_received: usize,
    /// Verified blob bytes received.
    pub blob_bytes_received: u64,
    /// Blobs that failed: rejected by the peer, corrupt, or missing
    /// (wanted but never offered). Surface these to the user.
    pub blob_failed: usize,
}

/// Cooperative cancellation for a running session (ADR-0006 slice 5).
///
/// The session checks the flag at every loop iteration and selects on
/// [`CancelToken::wait`] while blocked reading, so `cancel()` lands
/// promptly without dropping futures mid-frame on the normal path.
#[derive(Debug, Default)]
pub struct CancelToken {
    cancelled: AtomicBool,
    notify: tokio::sync::Notify,
}

impl CancelToken {
    pub fn new() -> Self {
        Self::default()
    }

    /// Requests cancellation; wakes any in-flight wait.
    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::SeqCst);
        self.notify.notify_waiters();
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::SeqCst)
    }

    /// Resolves once `cancel()` has been called (immediately if already).
    pub async fn wait(&self) {
        loop {
            if self.is_cancelled() {
                return;
            }
            let notified = self.notify.notified();
            tokio::pin!(notified);
            // Register before re-checking, closing the lost-wakeup race.
            if notified.as_mut().enable() {
                return;
            }
            if self.is_cancelled() {
                return;
            }
            notified.await;
        }
    }
}

/// Optional per-session hooks: cancellation plus a progress cell the
/// session updates with its running stats (shells poll it to render a
/// live, honest progress readout — ADR-0006 §4).
#[derive(Clone, Default)]
pub struct SessionControl {
    pub cancel: Option<Arc<CancelToken>>,
    pub progress: Option<Arc<Mutex<SessionStats>>>,
}

impl SessionControl {
    fn check_cancel(&self, stats: SessionStats) -> Result<(), IrohError> {
        match &self.cancel {
            Some(token) if token.is_cancelled() => Err(IrohError::Cancelled(stats)),
            _ => Ok(()),
        }
    }

    fn publish(&self, stats: SessionStats) {
        if let Some(cell) = &self.progress
            && let Ok(mut guard) = cell.lock()
        {
            *guard = stats;
        }
    }
}

/// Shared in-process address table (ADR-0002).
///
/// Endpoints registered against the same `MemoryLookup` can dial each other by
/// `EndpointId`. This is the addressing stand-in for tests and for the current
/// milestone; real LAN discovery (mDNS or the pairing QR's published address)
/// replaces it later without touching the session logic below.
pub fn memory_lookup() -> MemoryLookup {
    MemoryLookup::new()
}

/// Binds a sync endpoint with no relay and the given address table.
pub async fn bind_endpoint_with(lookup: &MemoryLookup) -> Result<Endpoint, IrohError> {
    Ok(Endpoint::builder(Minimal)
        .address_lookup(lookup.clone())
        .alpns(vec![ALPN.to_vec(), PAIR_ALPN.to_vec()])
        .bind()
        .await?)
}

/// Publishes `endpoint`'s bound sockets into `lookup`, so peers registered
/// against the same table can dial it.
pub fn advertise(lookup: &MemoryLookup, endpoint: &Endpoint) {
    let addrs: BTreeSet<_> = endpoint.bound_sockets().into_iter().collect();
    lookup.add_endpoint_info(EndpointInfo::from_parts(
        endpoint.id(),
        EndpointData::from(addrs),
    ));
}

/// Runs one fallible synchronous workspace operation under the lock.
/// The guard never escapes the closure, so no lock is ever held across
/// an `.await` (ADR-0006 §3).
fn with_workspace<T>(
    workspace: &Workspace,
    f: impl FnOnce(&mut Database, &mut SyncEngine) -> Result<T, SessionError>,
) -> Result<T, IrohError> {
    Ok(workspace.with(f).map_err(SessionError::from)??)
}

/// Dials a paired peer and runs a full symmetric sync session.
/// The dial is bounded by [`DIAL_TIMEOUT`]: an unreachable peer
/// surfaces as an error instead of hanging inside QUIC setup.
pub async fn sync_now(
    endpoint: &Endpoint,
    peer: EndpointId,
    workspace: &Workspace,
) -> Result<SessionStats, IrohError> {
    let conn = connect_timed(DIAL_TIMEOUT, endpoint.connect(peer, ALPN)).await?;
    run_session(conn, workspace).await
}

/// Awaits one outbound QUIC dial under `timeout`. Dropping the
/// connect future on expiry abandons that attempt; no session state
/// exists yet, so nothing needs unwinding.
async fn connect_timed(
    timeout: std::time::Duration,
    connect: impl std::future::Future<Output = Result<Connection, iroh::endpoint::ConnectError>>,
) -> Result<Connection, IrohError> {
    match tokio::time::timeout(timeout, connect).await {
        Ok(conn) => Ok(conn?),
        Err(_) => Err(IrohError::Protocol("peer dial timed out")),
    }
}

/// Dials a paired peer and runs a symmetric sync + blob exchange session.
/// Returns the stats and every blob received (hash-verified) this session.
pub async fn sync_now_with_blobs(
    endpoint: &Endpoint,
    peer: EndpointId,
    workspace: &Workspace,
    exchange: BlobExchange,
) -> Result<(SessionStats, Vec<(String, Vec<u8>)>), IrohError> {
    sync_now_with_blobs_controlled(
        endpoint,
        peer,
        workspace,
        exchange,
        SessionControl::default(),
    )
    .await
}

/// Like [`sync_now_with_blobs`], with cancellation + progress hooks.
pub async fn sync_now_with_blobs_controlled(
    endpoint: &Endpoint,
    peer: EndpointId,
    workspace: &Workspace,
    exchange: BlobExchange,
    control: SessionControl,
) -> Result<(SessionStats, Vec<(String, Vec<u8>)>), IrohError> {
    // A just-bound LAN endpoint discovers peers asynchronously via
    // mDNS: an immediate dial can fail with "no addressing
    // information" until the browse task resolves the peer. Retry
    // briefly (cancellation-aware) instead of surfacing that race.
    // Retry until a 20s deadline (fast-failing "no addressing yet"
    // errors cycle in ~250ms; a resolving-but-dead address burns the
    // per-attempt timeout). Cancellation interrupts immediately.
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(20);
    let conn = loop {
        control.check_cancel(SessionStats::default())?;
        // Per-attempt timeout: a dial to a not-yet-resolved address can
        // otherwise hang inside QUIC for ~30s, starving the retry loop.
        let attempt_fut = tokio::time::timeout(
            std::time::Duration::from_secs(2),
            endpoint.connect(peer, ALPN),
        );
        match attempt_fut.await {
            Ok(Ok(conn)) => break conn,
            Ok(Err(error)) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(error.into());
                }
            }
            Err(_elapsed) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(IrohError::Protocol(
                        "peer unreachable after discovery retries",
                    ));
                }
            }
        }
        match &control.cancel {
            Some(token) => {
                tokio::select! {
                    biased;
                    _ = token.wait() => {
                        return Err(IrohError::Cancelled(SessionStats::default()));
                    }
                    _ = tokio::time::sleep(std::time::Duration::from_millis(250)) => {}
                }
            }
            None => tokio::time::sleep(std::time::Duration::from_millis(250)).await,
        }
    };
    run_session_with_blobs_controlled(conn, workspace, exchange, control).await
}

/// Accepts one inbound connection, bounding the QUIC connecting wait.
async fn accept_connecting(
    incoming: iroh::endpoint::Incoming,
    timeout: std::time::Duration,
) -> Result<Connection, IrohError> {
    let connecting = incoming.accept()?;
    match tokio::time::timeout(timeout, connecting).await {
        Ok(conn) => Ok(conn?),
        Err(_) => Err(IrohError::Protocol("incoming handshake timed out")),
    }
}

/// Waits for one inbound peer connection and runs a full symmetric session.
pub async fn serve_and_sync(
    endpoint: &Endpoint,
    workspace: &Workspace,
) -> Result<SessionStats, IrohError> {
    let incoming = endpoint.accept().await.ok_or(IrohError::NoIncoming)?;
    let conn = accept_connecting(incoming, HANDSHAKE_TIMEOUT).await?;
    run_session(conn, workspace).await
}

/// Waits for one inbound `essencia-sync/v1` connection and runs a full
/// symmetric session with the given blob exchange (dynamic when
/// `exchange.blob_dir` is set). Connections on any other ALPN are a
/// protocol error: callers running a long-lived listener should use
/// [`serve_loop_with_blobs`], which skips them instead.
pub async fn serve_one_sync_with_blobs(
    endpoint: &Endpoint,
    workspace: &Workspace,
    exchange: BlobExchange,
) -> Result<(SessionStats, Vec<(String, Vec<u8>)>), IrohError> {
    let incoming = endpoint.accept().await.ok_or(IrohError::NoIncoming)?;
    let conn = accept_connecting(incoming, HANDSHAKE_TIMEOUT).await?;
    if conn.alpn() != ALPN {
        return Err(IrohError::Protocol("sync connection on the wrong ALPN"));
    }
    run_session_with_blobs(conn, workspace, exchange).await
}

/// Stats plus hash-verified received blobs of one completed
/// session, as reported to the serve loop's callback.
type SessionResult = (SessionStats, Vec<(String, Vec<u8>)>);

/// Admission counters for [`serve_loop_with_blobs`]: bounded
/// pre-authentication handshakes and bounded authenticated
/// sessions, with a per-peer session cap. Permits are RAII guards
/// released on every exit path, including task abort. Admission is
/// try-only: excess work is refused/dropped, never queued, so the
/// counters are the whole memory/task bound.
#[derive(Default)]
struct ServeAdmission {
    state: Mutex<AdmissionState>,
}

#[derive(Default)]
struct AdmissionState {
    pending: usize,
    sessions: usize,
    sessions_by_peer: BTreeMap<EndpointId, usize>,
}

struct PendingPermit {
    admission: Arc<ServeAdmission>,
}

struct SessionPermit {
    admission: Arc<ServeAdmission>,
    peer: EndpointId,
}

impl ServeAdmission {
    fn lock(&self) -> MutexGuard<'_, AdmissionState> {
        // Same poison recovery as the workspace lock: a panicking
        // task must not brick admission for the listener's lifetime.
        self.state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn try_pending(self: &Arc<Self>) -> Option<PendingPermit> {
        let mut state = self.lock();
        if state.pending >= MAX_PENDING_HANDSHAKES {
            return None;
        }
        state.pending += 1;
        Some(PendingPermit {
            admission: Arc::clone(self),
        })
    }

    fn try_session(self: &Arc<Self>, peer: EndpointId) -> Option<SessionPermit> {
        let mut state = self.lock();
        if state.sessions >= MAX_CONCURRENT_SESSIONS
            || state.sessions_by_peer.get(&peer).copied().unwrap_or(0) >= MAX_SESSIONS_PER_PEER
        {
            return None;
        }
        state.sessions += 1;
        *state.sessions_by_peer.entry(peer).or_insert(0) += 1;
        Some(SessionPermit {
            admission: Arc::clone(self),
            peer,
        })
    }
}

impl Drop for PendingPermit {
    fn drop(&mut self) {
        let mut state = self.admission.lock();
        state.pending = state.pending.saturating_sub(1);
    }
}

impl Drop for SessionPermit {
    fn drop(&mut self) {
        let mut state = self.admission.lock();
        state.sessions = state.sessions.saturating_sub(1);
        if let Some(count) = state.sessions_by_peer.get_mut(&self.peer) {
            *count = count.saturating_sub(1);
            if *count == 0 {
                state.sessions_by_peer.remove(&self.peer);
            }
        }
    }
}

/// Serves inbound sync sessions until `cancel` fires: accepts
/// `essencia-sync/v1` connections, runs each with a fresh dynamic
/// [`BlobExchange::dynamic`] over `blob_dir` (offers/wants recomputed
/// post-batch per session), and invokes `on_session` with the stats
/// and hash-verified received blobs of every completed session.
/// Transient failures — aborted handshakes, wrong-ALPN connections,
/// sessions a peer abandons mid-flight — are skipped so one bad dial
/// never kills the listener; cancellation is the only clean exit.
///
/// Connections run concurrently under admission caps
/// ([`MAX_PENDING_HANDSHAKES`] pre-authentication,
/// [`MAX_CONCURRENT_SESSIONS`] authenticated,
/// [`MAX_SESSIONS_PER_PEER`] per peer): a silent peer holds one
/// pending slot until its handshake deadline and a long session
/// holds one session slot, neither blocks other peers, and excess
/// attempts are refused/dropped for the peer to retry instead of
/// queueing. `on_session` is still invoked serially, from this
/// loop, in completion order. On cancellation the loop stops
/// accepting, gives in-flight tasks a bounded grace period to
/// observe it and deliver completed results, then aborts the rest.
/// The caller owns the endpoint and its discovery: close/drop those
/// after this returns to fully unbind.
pub async fn serve_loop_with_blobs<F>(
    endpoint: Endpoint,
    workspace: Arc<Workspace>,
    blob_dir: std::path::PathBuf,
    cancel: Arc<CancelToken>,
    mut on_session: F,
) where
    F: FnMut(&SessionStats, &[(String, Vec<u8>)]),
{
    let admission = Arc::new(ServeAdmission::default());
    // Internal stop token handed to the session tasks: the caller's
    // `cancel` and an endpoint close both stop accepting here, and
    // this token then propagates that stop to in-flight tasks
    // without mutating the caller's token.
    let stop = Arc::new(CancelToken::new());
    // One result per admitted session at most, so the session cap
    // bounds this channel too.
    let (results_tx, mut results_rx) =
        tokio::sync::mpsc::channel::<SessionResult>(MAX_CONCURRENT_SESSIONS);
    let mut tasks = tokio::task::JoinSet::new();
    'accept: loop {
        tokio::select! {
            biased;
            _ = cancel.wait() => break 'accept,
            Some((stats, received)) = results_rx.recv() => on_session(&stats, &received),
            // Reap finished tasks so the set cannot grow over a
            // long-lived listener. A panicked session task ends
            // that session only; its permits drop with it.
            Some(_) = tasks.join_next(), if !tasks.is_empty() => {}
            incoming = endpoint.accept() => {
                let Some(incoming) = incoming else { break 'accept };
                let Some(pending) = admission.try_pending() else {
                    // At the pending cap: refuse now (the peer sees
                    // a failed dial and can retry) instead of
                    // letting attempts queue inside the endpoint.
                    incoming.refuse();
                    continue 'accept;
                };
                tasks.spawn(serve_one_admitted(
                    incoming,
                    pending,
                    Arc::clone(&admission),
                    Arc::clone(&workspace),
                    blob_dir.clone(),
                    Arc::clone(&stop),
                    results_tx.clone(),
                ));
            }
        }
    }
    stop.cancel();
    drop(results_tx);
    // Bounded drain: tasks observe `stop` at their next wait and
    // deliver any session that already completed; a task stuck in
    // a write to a non-reading peer is aborted after the grace
    // period instead of hanging listener shutdown.
    let drain_deadline = tokio::time::Instant::now() + SESSION_DRAIN_TIMEOUT;
    let mut results_open = true;
    while !tasks.is_empty() {
        tokio::select! {
            biased;
            result = results_rx.recv(), if results_open => match result {
                Some((stats, received)) => on_session(&stats, &received),
                None => results_open = false,
            },
            Some(_) = tasks.join_next() => {}
            _ = tokio::time::sleep_until(drain_deadline) => {
                tasks.abort_all();
                break;
            }
        }
    }
    while tasks.join_next().await.is_some() {}
    while let Ok((stats, received)) = results_rx.try_recv() {
        on_session(&stats, &received);
    }
}

/// One admitted inbound connection: bounded connecting wait, then
/// the session. The pending permit is held through the peer
/// `Hello`/pairing check and swapped for a session permit only
/// once the peer is authenticated (see the `admit` hook in
/// [`run_session_with_blobs_timed`]); if no session slot is free
/// the connection is dropped for the peer to retry. Completed
/// sessions are reported over `results_tx` so the serve loop can
/// invoke the callback serially.
async fn serve_one_admitted(
    incoming: iroh::endpoint::Incoming,
    pending: PendingPermit,
    admission: Arc<ServeAdmission>,
    workspace: Arc<Workspace>,
    blob_dir: std::path::PathBuf,
    stop: Arc<CancelToken>,
    results_tx: tokio::sync::mpsc::Sender<SessionResult>,
) {
    let conn = tokio::select! {
        biased;
        _ = stop.wait() => return,
        conn = accept_connecting(incoming, HANDSHAKE_TIMEOUT) => match conn {
            Ok(conn) => conn,
            Err(_) => return,
        },
    };
    if conn.alpn() != ALPN {
        return;
    }
    let control = SessionControl {
        cancel: Some(stop),
        progress: None,
    };
    let mut pending = Some(pending);
    let mut session_permit: Option<SessionPermit> = None;
    let result = {
        let mut admit = |peer: EndpointId| match admission.try_session(peer) {
            Some(permit) => {
                session_permit = Some(permit);
                // Authenticated: the pending slot frees for the
                // next handshake while this session runs.
                pending.take();
                true
            }
            None => false,
        };
        run_session_with_blobs_timed(
            conn,
            &workspace,
            BlobExchange::dynamic(blob_dir),
            control,
            HANDSHAKE_TIMEOUT,
            Some(&mut admit),
        )
        .await
    };
    if let Ok((stats, received)) = result {
        // The session permit is held until the result is queued,
        // so a replacement session from the same peer cannot start
        // ahead of this session's callback. A closed channel means
        // the loop already exited; the blobs stay unpersisted and
        // are re-offered next session.
        let _ = results_tx.send((stats, received)).await;
    }
}

/// Seconds a pair dial retries while LAN discovery is still
/// resolving the peer (same budget as sync).
const PAIR_DIAL_SECS: u64 = 20;
/// Seconds the requester waits for the peer's accept/decline after
/// the request frame is delivered (a human may be deciding).
const PAIR_DECISION_SECS: u64 = 60;

/// Sends a vault-sealed pair request to `peer` on [`PAIR_ALPN`] and
/// waits for the decision. Dials with the same discovery-retry loop
/// as sync (up to 20 s, 2 s per attempt), then waits up to 60 s for
/// the response. Returns `Ok(true)` accepted, `Ok(false)` declined
/// (or rejected unauthenticatable by the peer, which answers
/// `accepted: false` without prompting), or an error when the peer
/// is unreachable/times out. `payload.node_id` must be this
/// endpoint's own id — the serving side rejects mismatches.
pub async fn send_pair_request(
    endpoint: &Endpoint,
    peer: EndpointId,
    payload: &PairRequestPayload,
    vault: &VaultKey,
) -> Result<bool, IrohError> {
    let sealed = seal_pair_request(payload, vault)?;
    let frame = encode_pair_frame(&PairMessage::Request { sealed })?;
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(PAIR_DIAL_SECS);
    let conn = loop {
        let attempt = tokio::time::timeout(
            std::time::Duration::from_secs(2),
            endpoint.connect(peer, PAIR_ALPN),
        );
        match attempt.await {
            Ok(Ok(conn)) => break conn,
            Ok(Err(error)) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(error.into());
                }
            }
            Err(_elapsed) => {
                if tokio::time::Instant::now() >= deadline {
                    return Err(IrohError::Protocol(
                        "pair peer unreachable after discovery retries",
                    ));
                }
            }
        }
        tokio::time::sleep(std::time::Duration::from_millis(250)).await;
    };
    if conn.remote_id() != peer {
        return Err(IrohError::Protocol(
            "pair peer endpoint does not match the dialed node",
        ));
    }
    let (mut send, mut recv) = conn.open_bi().await?;
    send.write_all(&frame).await?;
    // Half-close: the request is complete. The server keeps the
    // connection alive until we have read its response (it waits
    // for this side to go away), so the reply cannot be reset
    // before delivery.
    send.finish()?;
    let waited = tokio::time::timeout(
        std::time::Duration::from_secs(PAIR_DECISION_SECS),
        read_one_pair_message(&mut recv),
    )
    .await;
    match waited {
        Err(_elapsed) => Err(PairError::Timeout.into()),
        Ok(Err(error)) => Err(error),
        Ok(Ok(Some(PairMessage::Response { accepted }))) => Ok(accepted),
        Ok(Ok(Some(_))) => Err(PairError::UnexpectedMessage.into()),
        Ok(Ok(None)) => Err(IrohError::Protocol("peer closed without a pair response")),
    }
}

/// Waits for one inbound pair request, authenticates it (vault seal
/// opens, `payload.node_id` equals the QUIC `remote_id`, ALPN is
/// [`PAIR_ALPN`]), asks `decide` — which is only ever called for an
/// authenticated request — and replies with the decision. An
/// unauthenticatable request gets an `accepted: false` reply (no
/// prompt is shown) and an `Err` here. Returns the authenticated
/// payload once the decision has been sent (accepted or declined).
pub async fn serve_pair_request<F, Fut>(
    endpoint: &Endpoint,
    vault: &VaultKey,
    decide: F,
) -> Result<PairRequestPayload, IrohError>
where
    F: FnOnce(PairRequestPayload) -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    let incoming = endpoint.accept().await.ok_or(IrohError::NoIncoming)?;
    let conn = accept_connecting(incoming, HANDSHAKE_TIMEOUT).await?;
    handle_pair_connection(conn, vault, decide).await
}

/// [`serve_pair_request`] on an already-accepted connection (for
/// shells that accept connections themselves). See its docs.
pub async fn handle_pair_connection<F, Fut>(
    conn: Connection,
    vault: &VaultKey,
    decide: F,
) -> Result<PairRequestPayload, IrohError>
where
    F: FnOnce(PairRequestPayload) -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    handle_pair_connection_timed(conn, vault, decide, HANDSHAKE_TIMEOUT).await
}

async fn handle_pair_connection_timed<F, Fut>(
    conn: Connection,
    vault: &VaultKey,
    decide: F,
    accept_timeout: std::time::Duration,
) -> Result<PairRequestPayload, IrohError>
where
    F: FnOnce(PairRequestPayload) -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    if conn.alpn() != PAIR_ALPN {
        return Err(IrohError::Protocol("pair connection on the wrong ALPN"));
    }
    let remote = conn.remote_id();
    let (mut send, mut recv) = match tokio::time::timeout(accept_timeout, conn.accept_bi()).await {
        Ok(pair) => pair?,
        Err(_) => return Err(PairError::Timeout.into()),
    };
    let message = match tokio::time::timeout(
        std::time::Duration::from_secs(PAIR_DECISION_SECS),
        read_one_pair_message(&mut recv),
    )
    .await
    {
        Err(_elapsed) => {
            reply_pair(&mut send, false).await;
            wait_peer_gone(&conn).await;
            return Err(PairError::Timeout.into());
        }
        Ok(Err(error)) => return Err(error),
        Ok(Ok(None)) => {
            return Err(IrohError::Protocol("peer closed before its pair request"));
        }
        Ok(Ok(Some(message))) => message,
    };
    let sealed = match message {
        PairMessage::Request { sealed } => sealed,
        PairMessage::Response { .. } => {
            reply_pair(&mut send, false).await;
            wait_peer_gone(&conn).await;
            return Err(PairError::UnexpectedMessage.into());
        }
    };
    let payload = match open_pair_request(&sealed, vault) {
        Ok(payload) => payload,
        Err(error) => {
            reply_pair(&mut send, false).await;
            wait_peer_gone(&conn).await;
            return Err(error.into());
        }
    };
    // Cryptographic identity check (ADR-0003): the endpoint that
    // sealed this request must be the endpoint that dialed us.
    if payload.node_id != remote.to_string() {
        reply_pair(&mut send, false).await;
        wait_peer_gone(&conn).await;
        return Err(PairError::SpoofedNodeId.into());
    }
    let accepted = decide(payload.clone()).await;
    reply_pair(&mut send, accepted).await;
    wait_peer_gone(&conn).await;
    Ok(payload)
}

/// Keeps the serving connection alive until the requester goes
/// away (it drops its connection after reading the response), so
/// a buffered reply is never reset by an early local drop. Bounded
/// so a vanished peer cannot hang the serve.
async fn wait_peer_gone(conn: &Connection) {
    let _ = tokio::time::timeout(std::time::Duration::from_secs(10), conn.closed()).await;
}

/// Writes one pair response and finishes the send stream (best
/// effort — the decision may already be undeliverable if the peer
/// went away, which the requester surfaces as its own error).
async fn reply_pair(send: &mut iroh::endpoint::SendStream, accepted: bool) {
    if let Ok(frame) = encode_pair_frame(&PairMessage::Response { accepted }) {
        let _ = send.write_all(&frame).await;
    }
    let _ = send.finish();
}

/// Reads exactly one pair message (or `None` on clean EOF).
async fn read_one_pair_message(recv: &mut RecvStream) -> Result<Option<PairMessage>, IrohError> {
    let mut decoder = PairDecoder::default();
    let mut buf = vec![0u8; 8 * 1024];
    loop {
        match recv.read(&mut buf).await {
            Ok(Some(n)) => {
                let messages = decoder.push(&buf[..n])?;
                if let Some(first) = messages.into_iter().next() {
                    return Ok(Some(first));
                }
            }
            Ok(None) => return Ok(None),
            Err(iroh::endpoint::ReadError::ConnectionLost(
                iroh::endpoint::ConnectionError::ApplicationClosed(_),
            )) => return Ok(None),
            Err(err) => return Err(err.into()),
        }
    }
}

/// Runs the role-symmetric session on an established connection.
pub async fn run_session(
    conn: Connection,
    workspace: &Workspace,
) -> Result<SessionStats, IrohError> {
    // A sync-only session still exchanges the (empty) blob handshake, so
    // the two session shapes are wire-identical up to the blob frames.
    Ok(
        run_session_with_blobs(conn, workspace, BlobExchange::empty())
            .await?
            .0,
    )
}

/// Runs the role-symmetric session with a blob exchange phase.
///
/// Phase order per direction: `Hello`, batches (one in flight,
/// ACK-gated), `BatchesDone`, `BlobWant`, blobs (one in flight,
/// ACK-gated, only hashes the peer asked for), `BlobPhaseDone`,
/// `Done`. The blob phase starts only after *both* sides signal
/// `BatchesDone`: the want list is then recomputed from the
/// post-batch workspace (dynamic exchanges), so a capture synced in
/// this session receives its blob in the same session and a
/// `SyncPrefs` flip applies immediately. `Done` and the ack-stream
/// finish are gated on blob completion both ways, so a stream never
/// closes mid-blob. Termination otherwise follows `run_session`:
/// both EOFs mean the peer finished cleanly, and
/// `Done`+`BlobPhaseDone` must have arrived.
pub async fn run_session_with_blobs(
    conn: Connection,
    workspace: &Workspace,
    exchange: BlobExchange,
) -> Result<(SessionStats, Vec<(String, Vec<u8>)>), IrohError> {
    run_session_with_blobs_controlled(conn, workspace, exchange, SessionControl::default()).await
}

/// Runs the blob-phase session with cancellation + progress hooks
/// (ADR-0006 slice 5). Cancellation returns [`IrohError::Cancelled`]
/// carrying the stats accumulated so far; cursors only ever advanced on
/// Ack, so an aborted session is always safe to retry.
pub async fn run_session_with_blobs_controlled(
    conn: Connection,
    workspace: &Workspace,
    exchange: BlobExchange,
    control: SessionControl,
) -> Result<(SessionStats, Vec<(String, Vec<u8>)>), IrohError> {
    run_session_with_blobs_timed(conn, workspace, exchange, control, HANDSHAKE_TIMEOUT, None).await
}

/// `admit`, when given, is called once with the peer endpoint id
/// after the `Hello`/pairing authentication below and before any
/// batch or blob moves: returning `false` drops the connection
/// (serve-loop session admission; no wire change, the peer retries).
async fn run_session_with_blobs_timed(
    conn: Connection,
    workspace: &Workspace,
    exchange: BlobExchange,
    control: SessionControl,
    handshake_timeout: std::time::Duration,
    admit: Option<&mut (dyn FnMut(EndpointId) -> bool + Send)>,
) -> Result<(SessionStats, Vec<(String, Vec<u8>)>), IrohError> {
    let mut stats = SessionStats::default();
    control.check_cancel(stats)?;
    // Stream we opened: our outbound + the Ack stream returning to us.
    let (mut send, ack_recv) = conn.open_bi().await?;
    let device = workspace
        .with(|_db, engine| engine.device().clone())
        .map_err(SessionError::from)?;
    // Announce ourselves *before* waiting for the peer's stream: a QUIC peer
    // learns of an opened stream only when its first bytes arrive, so waiting
    // on accept_bi first would make both sides wait for the other's Hello.
    send.write_all(&encode_frame(&Message::Hello { device })?)
        .await?;
    control.check_cancel(stats)?;

    // Bound the pre-authentication half (accept the peer's stream and read
    // its Hello) under one deadline; cancellation still interrupts promptly.
    let handshake = async {
        // Stream the peer opened: its inbound + our Ack write-back.
        let (ack_send, mut inbound) = match &control.cancel {
            Some(token) => {
                tokio::select! {
                    biased;
                    _ = token.wait() => return Err(IrohError::Cancelled(stats)),
                    pair = conn.accept_bi() => pair?,
                }
            }
            None => conn.accept_bi().await?,
        };

        let mut inbound_decoder = Decoder::default();
        let mut inbound_buf = vec![0u8; 64 * 1024];

        // The peer's first frame must be its Hello: it names the device our
        // outbound cursor is keyed on. Anything queued behind it is processed
        // after the cursor key is known.
        let mut pending: Vec<Message> = Vec::new();
        let mut peer_device: Option<DeviceId> = None;
        while peer_device.is_none() {
            control.check_cancel(stats)?;
            let (messages, eof) = match &control.cancel {
                Some(token) => {
                    tokio::select! {
                        biased;
                        _ = token.wait() => return Err(IrohError::Cancelled(stats)),
                        // Dropping this read on the cancel path only: the
                        // session is being abandoned anyway.
                        read = read_more(&mut inbound_decoder, &mut inbound, &mut inbound_buf) => read?,
                    }
                }
                None => read_more(&mut inbound_decoder, &mut inbound, &mut inbound_buf).await?,
            };
            if eof {
                return Err(IrohError::Protocol("peer closed before its Hello"));
            }
            for message in messages {
                match message {
                    Message::Hello { device } if peer_device.is_none() => {
                        peer_device = Some(device);
                    }
                    other => {
                        if pending.len() >= MAX_PRE_AUTH_PENDING {
                            return Err(IrohError::Protocol("too many frames before peer Hello"));
                        }
                        pending.push(other);
                    }
                }
            }
        }
        let peer_device = peer_device.expect("loop exits only with a Hello");
        Ok::<_, IrohError>((ack_send, inbound, inbound_decoder, pending, peer_device))
    };
    let (mut ack_send, inbound, inbound_decoder, mut pending, peer_device) =
        match tokio::time::timeout(handshake_timeout, handshake).await {
            Ok(result) => result?,
            Err(_) => return Err(IrohError::Protocol("peer handshake timed out")),
        };

    // Authenticate the peer (ADR-0003): sync requires a pairing
    // record for the device claimed in Hello — an unpaired
    // endpoint must not get batches applied or blobs exchanged.
    // When the pairing carries a node id, the QUIC remote endpoint
    // id (cryptographic identity) must also match it. Peers paired
    // without a node id (mailbox-only) have no endpoint to match
    // against here; the sealed payloads still bind them to the
    // shared vault.
    let paired = with_workspace(workspace, |db, _engine| Ok(db.paired_device(&peer_device)?))?;
    let Some(paired) = paired else {
        return Err(IrohError::Protocol("sync peer is not a paired device"));
    };
    if let Some(expected) = &paired.node_id
        && *expected != conn.remote_id().to_string()
    {
        return Err(IrohError::Protocol(
            "peer endpoint does not match the paired device",
        ));
    }
    // Authenticated: the serve loop swaps its pending-handshake
    // permit for a session permit here. Refusal drops the
    // connection before any batch/blob moves.
    if let Some(admit) = admit
        && !admit(conn.remote_id())
    {
        return Err(IrohError::Protocol("too many concurrent sync sessions"));
    }

    // Reader tasks own the two recv streams from here on. The previous
    // design raced both reads with `tokio::select!`, and dropping the
    // losing read future mid-read could discard a chunk already pulled
    // from the QUIC stream — in practice the `Done` frame — leaving both
    // sides spinning on an EOF-ready branch forever (observed: the
    // two-endpoint test at 100% CPU, never terminating). Awaiting a
    // channel is cancellation-safe, and each reader polls sequentially.
    let (tx, mut rx) = tokio::sync::mpsc::channel::<Result<StreamItem, IrohError>>(64);
    tokio::spawn(forward_stream(inbound, tx.clone(), true, inbound_decoder));
    tokio::spawn(forward_stream(ack_recv, tx, false, Decoder::default()));

    let mut outbound_done = false;
    // One batch in flight per direction: paging again before its Ack would
    // re-send the identical page (the cursor only moves on Ack), so wait.
    let mut awaiting_ack = false;
    let mut peer_done = false;
    let mut acks_written_back = false;
    let mut inbound_eof = false;
    let mut acks_eof = false;
    // Blob phase state (see run_session_with_blobs docs).
    let mut blob_receiver = BlobReceiver::default();
    let mut peer_wanted: Option<Vec<String>> = None;
    let mut send_queue: std::collections::VecDeque<BlobSender> = std::collections::VecDeque::new();
    let mut current_sender: Option<BlobSender> = None;
    let mut awaiting_blob: Option<String> = None;
    let mut want_sent = false;
    let mut blob_phase_done_sent = false;
    let mut peer_blob_phase_done = false;
    // Post-batch blob phase: `BatchesDone` both ways gates the
    // dynamic recomputation of offers/wants from the live workspace.
    let mut batches_done_sent = false;
    let mut peer_batches_done = false;
    let mut missing_marked = false;
    let mut queue_built = false;
    // Static exchanges keep their precomputed lists; dynamic ones
    // fill these in once both `BatchesDone` frames have arrived.
    let mut effective_offer: Option<Vec<BlobOffer>> = if exchange.is_dynamic() {
        None
    } else {
        Some(exchange.offer.clone())
    };
    let mut effective_wanted: Vec<String> = exchange.wanted.clone();

    loop {
        control.check_cancel(stats)?;
        control.publish(stats);
        for message in pending.drain(..) {
            match message {
                Message::Done => peer_done = true,
                Message::BatchesDone => peer_batches_done = true,
                Message::Hello { .. } => {}
                Message::Batch { batch } if batch.from != peer_device => {
                    // Batch sender must be the authenticated Hello
                    // device; anything else is ignored (no Ack).
                }
                Message::Batch { batch } => {
                    let reply = with_workspace(workspace, |db, engine| {
                        handle_message(engine, db, &Message::Batch { batch })
                    })?;
                    if let Some(outcome) = reply.outcome {
                        stats.applied += outcome.applied;
                        stats.duplicate += outcome.duplicate;
                        stats.stale += outcome.stale;
                        stats.failed += outcome.failed.len();
                    }
                    if let Some(ack) = reply.ack {
                        ack_send
                            .write_all(&encode_frame(&Message::Ack { ack })?)
                            .await?;
                    }
                }
                Message::Ack { ack } => {
                    // Only the authenticated peer's own Acks may
                    // advance its cursor: an Ack naming a different
                    // device would poison that device's resume
                    // cursor past events it never received.
                    if ack.acked_by == peer_device {
                        with_workspace(workspace, |db, engine| {
                            handle_message(engine, db, &Message::Ack { ack })
                        })?;
                        awaiting_ack = false;
                    }
                }
                Message::BlobWant { hashes } => {
                    // Queue building is deferred until after the
                    // drain: the effective offer may only become
                    // computable once this drain's `BatchesDone`
                    // (just ahead of this frame) is processed.
                    if peer_wanted.is_none() {
                        peer_wanted = Some(hashes);
                    }
                }
                blob_message @ (Message::BlobBegin { .. }
                | Message::BlobChunk { .. }
                | Message::BlobEnd { .. }) => {
                    if let Some(ack) = blob_receiver.handle(&blob_message)? {
                        if let Message::BlobAck { ok: true, .. } = &ack {
                            stats.blobs_received += 1;
                            stats.blob_bytes_received += blob_receiver
                                .completed()
                                .last()
                                .map(|(_, bytes)| bytes.len() as u64)
                                .unwrap_or(0);
                        } else if let Message::BlobAck { ok: false, .. } = &ack {
                            stats.blob_failed += 1;
                        }
                        ack_send.write_all(&encode_frame(&ack)?).await?;
                    }
                }
                Message::BlobAck { hash, ok } => {
                    if awaiting_blob.as_deref() == Some(hash.as_str()) {
                        awaiting_blob = None;
                        if ok {
                            stats.blobs_sent += 1;
                        } else {
                            stats.blob_failed += 1;
                        }
                    }
                }
                Message::BlobPhaseDone => {
                    // Missing-hash marking waits for the post-drain
                    // dynamic computation (see `missing_marked`).
                    peer_blob_phase_done = true;
                }
            }
        }
        // Post-batch recomputation: once both sides finished their
        // batches, dynamic exchanges re-derive offers/wants from the
        // live workspace (captures + SyncPrefs synced this session
        // included). Static exchanges keep their preset lists.
        if effective_offer.is_none()
            && batches_done_sent
            && peer_batches_done
            && let Some(blob_dir) = &exchange.blob_dir
        {
            let computed =
                with_workspace(workspace, |db, _engine| dynamic_blob_exchange(db, blob_dir))?;
            effective_wanted = computed.wanted;
            effective_offer = Some(computed.offer);
        }
        if peer_blob_phase_done && !missing_marked && effective_offer.is_some() {
            stats.blob_failed += blob_receiver.mark_missing(&effective_wanted);
            missing_marked = true;
        }
        // Build the send queue from the peer's want list once the
        // effective offer is known.
        if !queue_built
            && let Some(wanted) = &peer_wanted
            && let Some(offers) = &effective_offer
        {
            queue_built = true;
            for offer in offers {
                if wanted.iter().any(|h| h == offer.hash()) {
                    match offer.sender() {
                        Ok(sender) => send_queue.push_back(sender),
                        Err(_) => stats.blob_failed += 1,
                    }
                }
            }
        }
        let inbound_blob_complete = peer_blob_phase_done
            && missing_marked
            && effective_wanted.iter().all(|hash| {
                blob_receiver.completed().iter().any(|(h, _)| h == hash)
                    || blob_receiver.failed().contains(hash)
            });
        if peer_done && inbound_blob_complete && !acks_written_back {
            ack_send.finish()?;
            acks_written_back = true;
        }
        if !outbound_done && !awaiting_ack {
            match with_workspace(workspace, |db, engine| {
                next_batch(engine, db, &peer_device, DEFAULT_BATCH_LIMIT)
            })? {
                Some(message) => {
                    if let Message::Batch { batch } = &message {
                        stats.batches_sent += 1;
                        stats.events_sent += batch.len();
                    }
                    send.write_all(&encode_frame(&message)?).await?;
                    awaiting_ack = true;
                }
                None if !batches_done_sent => {
                    send.write_all(&encode_frame(&Message::BatchesDone)?)
                        .await?;
                    batches_done_sent = true;
                }
                None => {}
            }
        }
        // BlobWant goes out only in the post-batch phase, after our own
        // `BatchesDone` and before `BlobPhaseDone`/`Done` finish `send`.
        if !want_sent
            && batches_done_sent
            && peer_batches_done
            && effective_offer.is_some()
            && !outbound_done
        {
            send.write_all(&encode_frame(&Message::BlobWant {
                hashes: effective_wanted.clone(),
            })?)
            .await?;
            want_sent = true;
        }
        // One blob frame per iteration, one blob in flight per
        // direction, and only inside the post-batch blob phase.
        let mut sent_blob_frame = false;
        if batches_done_sent
            && peer_batches_done
            && peer_wanted.is_some()
            && awaiting_blob.is_none()
            && !blob_phase_done_sent
        {
            if current_sender.is_none() {
                current_sender = send_queue.pop_front();
            }
            if let Some(sender) = &mut current_sender
                && let Some(message) = sender.next_message()
            {
                let is_end = matches!(message, Message::BlobEnd { .. });
                let hash = sender.hash().to_string();
                send.write_all(&encode_frame(&message)?).await?;
                sent_blob_frame = true;
                if is_end {
                    awaiting_blob = Some(hash);
                    current_sender = None;
                }
            }
        }
        // Blob phase completion (both `BatchesDone` seen, peer's
        // wants answered): signal phase end, then `Done` + FIN.
        let blob_send_complete = batches_done_sent
            && peer_batches_done
            && peer_wanted.is_some()
            && queue_built
            && send_queue.is_empty()
            && current_sender.is_none()
            && awaiting_blob.is_none();
        if blob_send_complete && !blob_phase_done_sent {
            send.write_all(&encode_frame(&Message::BlobPhaseDone)?)
                .await?;
            blob_phase_done_sent = true;
        }
        if blob_send_complete && blob_phase_done_sent && !outbound_done {
            send.write_all(&encode_frame(&Message::Done)?).await?;
            send.finish()?;
            outbound_done = true;
        }
        if inbound_eof && acks_eof {
            break;
        }
        // While a blob is mid-flight (Begin sent, End not yet), the
        // peer sends nothing until `BlobEnd`, so waiting for an
        // inbound item here would deadlock a one-directional blob
        // flow. A frame was just written: loop straight back to
        // write the next one instead of receiving. (Bidirectional
        // flows used to mask this by ping-ponging frames.)
        if sent_blob_frame && awaiting_blob.is_none() {
            continue;
        }
        // Protocol-complete: the peer sent everything (Done +
        // BlobPhaseDone, blobs resolved) and so did we. Stream FINs
        // normally confirm this promptly, but a peer that drops its
        // connection right after finishing may reset or never FIN its
        // ack stream — waiting for those EOFs can degrade to the QUIC
        // idle timeout (~30s). So: once protocol-complete, give EOFs a
        // short grace period (long enough for our final frames to
        // reach the peer before we drop the connection), then break
        // regardless. Any Ack still in flight only costs a duplicate
        // on the next session (at-least-once + dedupe).
        let protocol_complete =
            peer_done && inbound_blob_complete && outbound_done && blob_phase_done_sent;
        let item = if protocol_complete {
            match &control.cancel {
                Some(token) => {
                    tokio::select! {
                        biased;
                        _ = token.wait() => return Err(IrohError::Cancelled(stats)),
                        item = tokio::time::timeout(
                            std::time::Duration::from_secs(2),
                            rx.recv(),
                        ) => match item {
                            Ok(item) => item,
                            Err(_elapsed) => break,
                        },
                    }
                }
                None => {
                    match tokio::time::timeout(std::time::Duration::from_secs(2), rx.recv()).await {
                        Ok(item) => item,
                        Err(_elapsed) => break,
                    }
                }
            }
        } else {
            match &control.cancel {
                Some(token) => {
                    tokio::select! {
                        biased;
                        _ = token.wait() => return Err(IrohError::Cancelled(stats)),
                        item = rx.recv() => item,
                    }
                }
                None => rx.recv().await,
            }
        };
        match item {
            Some(Ok(StreamItem::Msg(message))) => pending.push(message),
            Some(Ok(StreamItem::InboundEof)) => inbound_eof = true,
            Some(Ok(StreamItem::AckEof)) => acks_eof = true,
            Some(Err(error)) => {
                // A peer that finished (Done + BlobPhaseDone received)
                // may drop its endpoint, resetting the streams before
                // their FINs arrive. The protocol frames already proved
                // the peer sent everything, so treat that as EOF.
                if peer_done && peer_blob_phase_done {
                    inbound_eof = true;
                    acks_eof = true;
                } else {
                    return Err(error);
                }
            }
            None => {
                inbound_eof = true;
                acks_eof = true;
            }
        }
    }
    // EOF or a peer close without `Done` means the peer abandoned the
    // session mid-sync: surfaces as a protocol error, not a quiet success.
    if !peer_done {
        return Err(IrohError::Protocol("peer closed without Done"));
    }
    if !peer_blob_phase_done {
        return Err(IrohError::Protocol("peer closed without BlobPhaseDone"));
    }
    control.publish(stats);
    Ok((stats, blob_receiver.take_completed()))
}

/// One item from a reader task: a decoded frame, or which stream reached EOF.
#[derive(Debug)]
enum StreamItem {
    Msg(Message),
    InboundEof,
    AckEof,
}

/// Sequentially reads one recv stream and forwards decoded frames to the
/// session loop. Never cancelled mid-read (see `run_session`), so no chunk
/// pulled from the QUIC stream can be lost.
async fn forward_stream(
    mut recv: RecvStream,
    tx: tokio::sync::mpsc::Sender<Result<StreamItem, IrohError>>,
    is_inbound: bool,
    mut decoder: Decoder,
) {
    let mut buf = vec![0u8; 64 * 1024];
    loop {
        match read_more(&mut decoder, &mut recv, &mut buf).await {
            Ok((messages, eof)) => {
                for message in messages {
                    if tx.send(Ok(StreamItem::Msg(message))).await.is_err() {
                        return;
                    }
                }
                if eof {
                    let item = if is_inbound {
                        StreamItem::InboundEof
                    } else {
                        StreamItem::AckEof
                    };
                    let _ = tx.send(Ok(item)).await;
                    return;
                }
            }
            Err(error) => {
                let _ = tx.send(Err(error)).await;
                return;
            }
        }
    }
}

async fn read_more(
    decoder: &mut Decoder,
    recv: &mut RecvStream,
    buf: &mut [u8],
) -> Result<(Vec<Message>, bool), IrohError> {
    match recv.read(buf).await {
        Ok(Some(n)) => Ok((decoder.push(&buf[..n])?, false)),
        Ok(None) => Ok((Vec::new(), true)),
        // A peer that finished the session drops its Connection, which
        // surfaces as an application close racing the stream FINs. The
        // protocol's own `Done` frame (checked below in run_session) is what
        // proves the peer sent everything, so a clean close ends the stream.
        Err(iroh::endpoint::ReadError::ConnectionLost(
            iroh::endpoint::ConnectionError::ApplicationClosed(_),
        )) => Ok((Vec::new(), true)),
        Err(err) => Err(err.into()),
    }
}

/// Transport failures. Every variant is secret-free.
#[derive(Debug, thiserror::Error)]
pub enum IrohError {
    /// Endpoint bind failure.
    #[error(transparent)]
    Bind(#[from] iroh::endpoint::BindError),
    /// Dial failure.
    #[error(transparent)]
    Connect(#[from] iroh::endpoint::ConnectError),
    /// Incoming connection refused or failed.
    #[error(transparent)]
    Accept(#[from] iroh::endpoint::ConnectionError),
    /// Handshake failure after accepting.
    #[error(transparent)]
    Connecting(#[from] iroh::endpoint::ConnectingError),
    /// Stream write failure.
    #[error(transparent)]
    Write(#[from] iroh::endpoint::WriteError),
    /// Stream read failure.
    #[error(transparent)]
    Read(#[from] iroh::endpoint::ReadError),
    /// Stream already finished.
    #[error(transparent)]
    Closed(#[from] iroh::endpoint::ClosedStream),
    /// Session logic failure.
    #[error(transparent)]
    Session(#[from] SessionError),
    /// Frame codec failure.
    #[error(transparent)]
    Frame(#[from] FrameError),
    /// Blob state-machine failure.
    #[error(transparent)]
    Blob(#[from] BlobError),
    /// Pairing-protocol failure (seal/open, spoofed node id, timeout).
    #[error(transparent)]
    Pair(#[from] PairError),
    /// `serve_and_sync` found no endpoint listening.
    #[error("no incoming connection")]
    NoIncoming,
    /// The peer did not follow the session protocol.
    #[error("protocol violation: {0}")]
    Protocol(&'static str),
    /// LAN discovery (mDNS) setup failed.
    #[error("lan discovery: {0}")]
    LanDiscovery(String),
    /// The caller cancelled the session via its `CancelToken`; carries
    /// the stats accumulated before cancellation.
    #[error("sync cancelled")]
    Cancelled(SessionStats),
}

#[cfg(test)]
mod pair_tests {
    use super::*;
    use std::sync::atomic::AtomicBool;

    async fn endpoints() -> (Endpoint, Endpoint) {
        let lookup = memory_lookup();
        let a = bind_endpoint_with(&lookup).await.unwrap();
        let b = bind_endpoint_with(&lookup).await.unwrap();
        advertise(&lookup, &a);
        advertise(&lookup, &b);
        (a, b)
    }

    fn request_payload(sender: &Endpoint) -> PairRequestPayload {
        PairRequestPayload {
            device_id: DeviceId::generate(),
            label: "Essencia Mobile".to_string(),
            public_key_b64: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".to_string(),
            node_id: sender.id().to_string(),
        }
    }

    #[tokio::test]
    async fn pair_request_accept_round_trips() {
        let (a, b) = endpoints().await;
        let vault = VaultKey::generate();
        let payload = request_payload(&a);
        let expected = payload.clone();
        let server_vault = vault.clone();
        let b_serve = b.clone();
        let serve = tokio::spawn(async move {
            serve_pair_request(&b_serve, &server_vault, |seen| async move {
                assert_eq!(seen, expected);
                true
            })
            .await
        });
        let outcome = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            send_pair_request(&a, b.id(), &payload, &vault),
        )
        .await
        .expect("pair request must finish");
        assert!(outcome.unwrap());
        let served = tokio::time::timeout(std::time::Duration::from_secs(15), serve)
            .await
            .expect("serve must finish")
            .unwrap()
            .unwrap();
        assert_eq!(served, payload);
    }

    #[tokio::test]
    async fn pair_request_decline_round_trips() {
        let (a, b) = endpoints().await;
        let vault = VaultKey::generate();
        let payload = request_payload(&a);
        let server_vault = vault.clone();
        let b_serve = b.clone();
        let serve = tokio::spawn(async move {
            serve_pair_request(&b_serve, &server_vault, |_seen| async move { false }).await
        });
        let outcome = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            send_pair_request(&a, b.id(), &payload, &vault),
        )
        .await
        .expect("pair request must finish");
        assert!(!outcome.unwrap());
        // The serving side still returns the authenticated payload.
        let served = tokio::time::timeout(std::time::Duration::from_secs(15), serve)
            .await
            .expect("serve must finish")
            .unwrap()
            .unwrap();
        assert_eq!(served, payload);
    }

    #[tokio::test]
    async fn pair_request_wrong_vault_is_rejected_without_prompt() {
        let (a, b) = endpoints().await;
        let vault = VaultKey::generate();
        let wrong = VaultKey::generate();
        let payload = request_payload(&a);
        let prompted = Arc::new(AtomicBool::new(false));
        let prompted_seen = Arc::clone(&prompted);
        let server_vault = vault.clone();
        let b_serve = b.clone();
        let serve = tokio::spawn(async move {
            serve_pair_request(&b_serve, &server_vault, |_seen| async move {
                prompted_seen.store(true, Ordering::SeqCst);
                true
            })
            .await
        });
        let outcome = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            send_pair_request(&a, b.id(), &payload, &wrong),
        )
        .await
        .expect("pair request must finish");
        // Rejection answers accepted=false; it is never Ok(true).
        assert!(!outcome.unwrap());
        let served = tokio::time::timeout(std::time::Duration::from_secs(15), serve)
            .await
            .expect("serve must finish")
            .unwrap();
        assert!(matches!(served, Err(IrohError::Pair(PairError::Crypto(_)))));
        assert!(!prompted.load(Ordering::SeqCst));
    }

    #[tokio::test]
    async fn pair_request_spoofed_node_id_is_rejected_without_prompt() {
        let (a, b) = endpoints().await;
        let vault = VaultKey::generate();
        // Payload claims the *server's* node id, but the dial comes
        // from `a`: remote_id != payload.node_id must reject.
        let mut payload = request_payload(&a);
        payload.node_id = b.id().to_string();
        let prompted = Arc::new(AtomicBool::new(false));
        let prompted_seen = Arc::clone(&prompted);
        let server_vault = vault.clone();
        let b_serve = b.clone();
        let serve = tokio::spawn(async move {
            serve_pair_request(&b_serve, &server_vault, |_seen| async move {
                prompted_seen.store(true, Ordering::SeqCst);
                true
            })
            .await
        });
        let outcome = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            send_pair_request(&a, b.id(), &payload, &vault),
        )
        .await
        .expect("pair request must finish");
        assert!(!outcome.unwrap());
        let served = tokio::time::timeout(std::time::Duration::from_secs(15), serve)
            .await
            .expect("serve must finish")
            .unwrap();
        assert!(matches!(
            served,
            Err(IrohError::Pair(PairError::SpoofedNodeId))
        ));
        assert!(!prompted.load(Ordering::SeqCst));
    }

    #[tokio::test]
    async fn serve_loop_with_blobs_syncs_then_stops_cleanly_on_cancel() {
        use essencia_core::domain::{Capture, SyncStamp};
        use essencia_core::store::Database;

        let (a, b) = endpoints().await;
        let vault = VaultKey::generate();
        let device_a = DeviceId::generate();
        let device_b = DeviceId::generate();
        let ws_a = Workspace::new(
            Database::open_in_memory().unwrap(),
            device_a.clone(),
            vault.clone(),
        )
        .unwrap();
        let ws_b =
            Workspace::new(Database::open_in_memory().unwrap(), device_b.clone(), vault).unwrap();
        // Sync sessions require pairing records (auth fix): seed
        // each side with the other's device + endpoint ids.
        let node_a = a.id().to_string();
        let node_b = b.id().to_string();
        ws_a.with(|db, _engine| {
            db.upsert_device(&device_b, "B", &[3u8; 32], Some(&node_b), None)
                .unwrap();
        })
        .unwrap();
        ws_b.with(|db, _engine| {
            db.upsert_device(&device_a, "A", &[4u8; 32], Some(&node_a), None)
                .unwrap();
        })
        .unwrap();
        ws_a.with(|db, engine| {
            let mut capture = Capture::note("from a", "body", SyncStamp::legacy());
            engine.save_capture(db, &mut capture).unwrap();
        })
        .unwrap();

        let blob_dir =
            std::env::temp_dir().join(format!("essencia-serve-loop-test-{}", std::process::id()));
        std::fs::create_dir_all(&blob_dir).unwrap();
        let cancel = Arc::new(CancelToken::new());
        let cancel_loop = Arc::clone(&cancel);
        let applied = Arc::new(std::sync::atomic::AtomicU64::new(0));
        let applied_seen = Arc::clone(&applied);
        let ws_b_loop = Arc::clone(&ws_b);
        let blob_dir_loop = blob_dir.clone();
        let endpoint_b = b.clone();
        let loop_task = tokio::spawn(async move {
            serve_loop_with_blobs(
                endpoint_b,
                ws_b_loop,
                blob_dir_loop,
                cancel_loop,
                move |stats, _| {
                    applied_seen.store(stats.applied as u64, Ordering::SeqCst);
                },
            )
            .await;
        });

        let stats = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            sync_now_with_blobs(&a, b.id(), &ws_a, BlobExchange::dynamic(blob_dir.clone())),
        )
        .await
        .expect("dial sync must finish")
        .unwrap()
        .0;
        assert_eq!(stats.events_sent, 1);

        // Wait until the serving side reported the applied inbound event.
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(5);
        while applied.load(Ordering::SeqCst) == 0 && tokio::time::Instant::now() < deadline {
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }
        assert_eq!(applied.load(Ordering::SeqCst), 1);
        let titles = ws_b
            .with(|db, _engine| db.list_captures(10).unwrap())
            .unwrap();
        assert_eq!(titles.len(), 1);
        assert_eq!(titles[0].title, "from a");

        cancel.cancel();
        tokio::time::timeout(std::time::Duration::from_secs(5), loop_task)
            .await
            .expect("serve loop must stop cleanly on cancel")
            .unwrap();
        let _ = std::fs::remove_dir_all(&blob_dir);
    }
}

#[cfg(test)]
mod handshake_tests {
    use super::*;

    async fn endpoints() -> (Endpoint, Endpoint) {
        let lookup = memory_lookup();
        let a = bind_endpoint_with(&lookup).await.unwrap();
        let b = bind_endpoint_with(&lookup).await.unwrap();
        advertise(&lookup, &a);
        advertise(&lookup, &b);
        (a, b)
    }

    fn workspace() -> Arc<Workspace> {
        Workspace::new(
            Database::open_in_memory().unwrap(),
            DeviceId::generate(),
            VaultKey::generate(),
        )
        .unwrap()
    }

    #[tokio::test]
    async fn session_handshake_times_out_when_peer_never_sends_hello() {
        let (a, b) = endpoints().await;
        let ws = workspace();
        let peer_b = b.id();
        let (served, _) = tokio::join!(
            async {
                let incoming = b.accept().await.unwrap();
                let conn = incoming.accept().unwrap().await.unwrap();
                run_session_with_blobs_timed(
                    conn,
                    &ws,
                    BlobExchange::empty(),
                    SessionControl::default(),
                    std::time::Duration::from_millis(100),
                    None,
                )
                .await
            },
            async {
                let conn = a.connect(peer_b, ALPN).await.unwrap();
                tokio::time::sleep(std::time::Duration::from_millis(350)).await;
                drop(conn);
            }
        );
        assert!(matches!(
            served,
            Err(IrohError::Protocol("peer handshake timed out"))
        ));
    }

    #[tokio::test]
    async fn session_handshake_rejects_too_many_pre_auth_frames() {
        let (a, b) = endpoints().await;
        let ws = workspace();
        let peer_b = b.id();
        let flood = {
            let mut bytes = Vec::new();
            for _ in 0..=MAX_PRE_AUTH_PENDING {
                bytes.extend(encode_frame(&Message::BatchesDone).unwrap());
            }
            bytes
        };
        let (served, _) = tokio::join!(
            async {
                let incoming = b.accept().await.unwrap();
                let conn = incoming.accept().unwrap().await.unwrap();
                run_session_with_blobs_timed(
                    conn,
                    &ws,
                    BlobExchange::empty(),
                    SessionControl::default(),
                    std::time::Duration::from_secs(2),
                    None,
                )
                .await
            },
            async {
                let conn = a.connect(peer_b, ALPN).await.unwrap();
                let (mut send, _recv) = conn.open_bi().await.unwrap();
                send.write_all(&flood).await.unwrap();
                tokio::time::sleep(std::time::Duration::from_millis(350)).await;
                drop(conn);
            }
        );
        assert!(matches!(
            served,
            Err(IrohError::Protocol("too many frames before peer Hello"))
        ));
    }

    #[tokio::test]
    async fn pair_handshake_times_out_when_peer_never_opens_stream() {
        let (a, b) = endpoints().await;
        let vault = VaultKey::generate();
        let peer_b = b.id();
        let (served, _) = tokio::join!(
            async {
                let incoming = b.accept().await.unwrap();
                let conn = incoming.accept().unwrap().await.unwrap();
                handle_pair_connection_timed(
                    conn,
                    &vault,
                    |_| async { true },
                    std::time::Duration::from_millis(100),
                )
                .await
            },
            async {
                let conn = a.connect(peer_b, PAIR_ALPN).await.unwrap();
                tokio::time::sleep(std::time::Duration::from_millis(350)).await;
                drop(conn);
            }
        );
        assert!(matches!(served, Err(IrohError::Pair(PairError::Timeout))));
    }
}

#[cfg(test)]
mod serve_tests {
    use super::*;
    use essencia_core::domain::{Capture, SyncStamp};
    use essencia_core::store::Database;
    use std::sync::atomic::AtomicU64;

    #[test]
    fn admission_caps_bound_pending_sessions_and_per_peer() {
        let admission = Arc::new(ServeAdmission::default());

        // Pending handshakes: cap, then a freed slot admits again.
        let mut pending: Vec<PendingPermit> = (0..MAX_PENDING_HANDSHAKES)
            .map(|_| admission.try_pending().expect("within pending cap"))
            .collect();
        assert!(admission.try_pending().is_none(), "pending cap reached");
        pending.pop();
        assert!(admission.try_pending().is_some(), "freed pending slot");
        drop(pending);

        // Sessions: per-peer cap binds before the total cap, the
        // total cap binds across peers, and drops free slots.
        const { assert!(MAX_SESSIONS_PER_PEER < MAX_CONCURRENT_SESSIONS) };
        let peer_a = iroh::SecretKey::generate().public();
        let peer_b = iroh::SecretKey::generate().public();
        let peer_c = iroh::SecretKey::generate().public();
        let mut sessions: Vec<SessionPermit> = (0..MAX_SESSIONS_PER_PEER)
            .map(|_| admission.try_session(peer_a).expect("within per-peer cap"))
            .collect();
        assert!(
            admission.try_session(peer_a).is_none(),
            "per-peer cap reached while total slots remain"
        );
        while sessions.len() < MAX_CONCURRENT_SESSIONS {
            sessions.push(admission.try_session(peer_b).expect("within total cap"));
        }
        assert!(admission.try_session(peer_c).is_none(), "total cap reached");
        sessions.pop();
        assert!(
            admission.try_session(peer_c).is_some(),
            "freed session slot"
        );
    }

    #[tokio::test]
    async fn dial_is_bounded_by_the_handshake_deadline() {
        assert_eq!(DIAL_TIMEOUT, HANDSHAKE_TIMEOUT);
        // A dial future that never resolves (dead address, silent
        // peer) must surface as an error, not hang the caller.
        let outcome = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            connect_timed(
                std::time::Duration::from_millis(50),
                std::future::pending::<Result<Connection, iroh::endpoint::ConnectError>>(),
            ),
        )
        .await
        .expect("dial bound must fire well inside the outer timeout");
        assert!(matches!(
            outcome,
            Err(IrohError::Protocol("peer dial timed out"))
        ));
    }

    /// A serve loop on `server`, a paired `legit` dialler with one
    /// capture to send, and a paired `silent` endpoint the tests
    /// misuse (never sends `Hello`, or stalls after it).
    struct ServeFixture {
        silent: Endpoint,
        server: Endpoint,
        legit: Endpoint,
        ws_legit: Arc<Workspace>,
        silent_device: DeviceId,
        blob_dir: std::path::PathBuf,
        cancel: Arc<CancelToken>,
        applied: Arc<AtomicU64>,
        loop_task: tokio::task::JoinHandle<()>,
    }

    async fn serve_fixture(name: &str) -> ServeFixture {
        let lookup = memory_lookup();
        let silent = bind_endpoint_with(&lookup).await.unwrap();
        let server = bind_endpoint_with(&lookup).await.unwrap();
        let legit = bind_endpoint_with(&lookup).await.unwrap();
        advertise(&lookup, &silent);
        advertise(&lookup, &server);
        advertise(&lookup, &legit);

        let vault = VaultKey::generate();
        let silent_device = DeviceId::generate();
        let server_device = DeviceId::generate();
        let legit_device = DeviceId::generate();
        let ws_server = Workspace::new(
            Database::open_in_memory().unwrap(),
            server_device.clone(),
            vault.clone(),
        )
        .unwrap();
        let ws_legit = Workspace::new(
            Database::open_in_memory().unwrap(),
            legit_device.clone(),
            vault,
        )
        .unwrap();
        for (device, node) in [(&silent_device, silent.id()), (&legit_device, legit.id())] {
            let node = node.to_string();
            ws_server
                .with(|db, _engine| {
                    db.upsert_device(device, "peer", &[3u8; 32], Some(&node), None)
                        .unwrap();
                })
                .unwrap();
        }
        let server_node = server.id().to_string();
        ws_legit
            .with(|db, _engine| {
                db.upsert_device(
                    &server_device,
                    "server",
                    &[4u8; 32],
                    Some(&server_node),
                    None,
                )
                .unwrap();
            })
            .unwrap();
        ws_legit
            .with(|db, engine| {
                let mut capture = Capture::note("from legit", "body", SyncStamp::legacy());
                engine.save_capture(db, &mut capture).unwrap();
            })
            .unwrap();

        let blob_dir =
            std::env::temp_dir().join(format!("essencia-serve-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&blob_dir).unwrap();
        let cancel = Arc::new(CancelToken::new());
        let applied = Arc::new(AtomicU64::new(0));
        let applied_seen = Arc::clone(&applied);
        let loop_task = tokio::spawn(serve_loop_with_blobs(
            server.clone(),
            ws_server,
            blob_dir.clone(),
            Arc::clone(&cancel),
            move |stats, _| {
                applied_seen.fetch_add(stats.applied as u64, Ordering::SeqCst);
            },
        ));
        ServeFixture {
            silent,
            server,
            legit,
            ws_legit,
            silent_device,
            blob_dir,
            cancel,
            applied,
            loop_task,
        }
    }

    async fn legit_sync(fixture: &ServeFixture) -> SessionStats {
        tokio::time::timeout(
            std::time::Duration::from_secs(15),
            sync_now_with_blobs(
                &fixture.legit,
                fixture.server.id(),
                &fixture.ws_legit,
                BlobExchange::dynamic(fixture.blob_dir.clone()),
            ),
        )
        .await
        .expect("legit sync must not wait on the other peer")
        .unwrap()
        .0
    }

    async fn wait_applied(fixture: &ServeFixture, expected: u64) {
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(15);
        while fixture.applied.load(Ordering::SeqCst) < expected
            && tokio::time::Instant::now() < deadline
        {
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        }
        assert_eq!(fixture.applied.load(Ordering::SeqCst), expected);
    }

    /// Cancels the loop and asserts it stops promptly even with a
    /// peer still connected, then cleans the blob dir.
    async fn shutdown(fixture: ServeFixture) {
        fixture.cancel.cancel();
        tokio::time::timeout(std::time::Duration::from_secs(15), fixture.loop_task)
            .await
            .expect("serve loop must stop cleanly on cancel")
            .unwrap();
        let _ = std::fs::remove_dir_all(&fixture.blob_dir);
    }

    #[tokio::test]
    async fn silent_peer_does_not_block_legit_sync() {
        let fixture = serve_fixture("silent").await;
        // Connect and open a stream, then say nothing: this peer
        // sits in the pre-authentication phase until its deadline.
        let silent_conn = fixture
            .silent
            .connect(fixture.server.id(), ALPN)
            .await
            .unwrap();
        let (_send, _recv) = silent_conn.open_bi().await.unwrap();
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;

        let stats = legit_sync(&fixture).await;
        assert_eq!(stats.events_sent, 1);
        wait_applied(&fixture, 1).await;
        // Cancel with the silent peer still connected.
        shutdown(fixture).await;
        drop(silent_conn);
    }

    #[tokio::test]
    async fn long_session_does_not_starve_legit_sync() {
        let fixture = serve_fixture("long").await;
        // Authenticate, then stall: this session stays open holding
        // one session slot while the legit peer syncs.
        let long_conn = fixture
            .silent
            .connect(fixture.server.id(), ALPN)
            .await
            .unwrap();
        let (mut send, _recv) = long_conn.open_bi().await.unwrap();
        send.write_all(
            &encode_frame(&Message::Hello {
                device: fixture.silent_device.clone(),
            })
            .unwrap(),
        )
        .await
        .unwrap();
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;

        let stats = legit_sync(&fixture).await;
        assert_eq!(stats.events_sent, 1);
        wait_applied(&fixture, 1).await;
        shutdown(fixture).await;
        drop(long_conn);
    }

    #[tokio::test]
    async fn pending_cap_refuses_excess_then_recovers() {
        let fixture = serve_fixture("cap").await;
        // Fill every pending slot with silent handshakes. The
        // streams must stay open alongside the connections:
        // dropping a send stream implicitly finishes it, and the
        // resulting EOF before `Hello` ends the handshake and
        // frees the pending slot this test means to occupy.
        let mut silent_peers = Vec::new();
        for _ in 0..MAX_PENDING_HANDSHAKES {
            let conn = fixture
                .silent
                .connect(fixture.server.id(), ALPN)
                .await
                .unwrap();
            let streams = conn.open_bi().await.unwrap();
            silent_peers.push((conn, streams));
        }
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;

        // The next dial is refused, not queued behind the silent
        // peers until their deadlines.
        let refused = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            sync_now(&fixture.legit, fixture.server.id(), &fixture.ws_legit),
        )
        .await
        .expect("excess dial must fail fast, not queue");
        assert!(refused.is_err(), "excess dial must be refused");

        // Once the silent peers go away their slots free and the
        // legit peer syncs normally.
        drop(silent_peers);
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;
        let stats = legit_sync(&fixture).await;
        assert_eq!(stats.events_sent, 1);
        wait_applied(&fixture, 1).await;
        shutdown(fixture).await;
    }
}
