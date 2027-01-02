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

use std::collections::BTreeSet;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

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
pub async fn sync_now(
    endpoint: &Endpoint,
    peer: EndpointId,
    workspace: &Workspace,
) -> Result<SessionStats, IrohError> {
    let conn = endpoint.connect(peer, ALPN).await?;
    run_session(conn, workspace).await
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

/// Serves inbound sync sessions until `cancel` fires: accepts
/// `essencia-sync/v1` connections, runs each with a fresh dynamic
/// [`BlobExchange::dynamic`] over `blob_dir` (offers/wants recomputed
/// post-batch per session), and invokes `on_session` with the stats
/// and hash-verified received blobs of every completed session.
/// Transient failures — aborted handshakes, wrong-ALPN connections,
/// sessions a peer abandons mid-flight — are skipped so one bad dial
/// never kills the listener; cancellation is the only clean exit.
/// The caller owns the endpoint and its discovery: close/drop those
/// after this returns to fully unbind.
pub async fn serve_loop_with_blobs<F>(
    endpoint: &Endpoint,
    workspace: &Workspace,
    blob_dir: std::path::PathBuf,
    cancel: Arc<CancelToken>,
    mut on_session: F,
) where
    F: FnMut(&SessionStats, &[(String, Vec<u8>)]),
{
    loop {
        if cancel.is_cancelled() {
            break;
        }
        let incoming = tokio::select! {
            biased;
            _ = cancel.wait() => break,
            incoming = endpoint.accept() => incoming,
        };
        let Some(incoming) = incoming else { break };
        let conn = tokio::select! {
            biased;
            _ = cancel.wait() => break,
            conn = accept_connecting(incoming, HANDSHAKE_TIMEOUT) => conn,
        };
        let conn = match conn {
            Ok(conn) => conn,
            Err(_) => continue,
        };
        if conn.alpn() != ALPN {
            continue;
        }
        let control = SessionControl {
            cancel: Some(Arc::clone(&cancel)),
            progress: None,
        };
        match run_session_with_blobs_controlled(
            conn,
            workspace,
            BlobExchange::dynamic(blob_dir.clone()),
            control,
        )
        .await
        {
            Ok((stats, received)) => on_session(&stats, &received),
            Err(IrohError::Cancelled(_)) => break,
            Err(_) => continue,
        }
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
    run_session_with_blobs_timed(conn, workspace, exchange, control, HANDSHAKE_TIMEOUT).await
}

async fn run_session_with_blobs_timed(
    conn: Connection,
    workspace: &Workspace,
    exchange: BlobExchange,
    control: SessionControl,
    handshake_timeout: std::time::Duration,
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
        // BlobWant goes out only in the post-batch phase.
        if !want_sent && batches_done_sent && peer_batches_done && effective_offer.is_some() {
            send.write_all(&encode_frame(&Message::BlobWant {
                hashes: effective_wanted.clone(),
            })?)
            .await?;
            want_sent = true;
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
                &endpoint_b,
                &ws_b_loop,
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
