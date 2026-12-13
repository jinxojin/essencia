//! The two halves of a peer exchange, with no sockets involved.
//!
//! `next_batch` pages our log for one peer starting at its resume cursor;
//! `handle_message` either applies a received batch (returning an `Ack` to
//! send back) or consumes a received `Ack` (advancing the sender-side cursor).
//! A real transport just ferries `Message`s between the two sides; tests hand
//! the bytes over directly, which is exactly the convergence proof style of
//! `essencia-core/tests/convergence.rs`.

use essencia_core::engine::{BatchOutcome, DEFAULT_BATCH_LIMIT, EngineError, SyncEngine};
use essencia_core::ids::DeviceId;
use essencia_core::store::{Database, StoreError};
use essencia_core::sync::EventBatch;

use crate::cursor::{advance_cursor, get_cursor};
use crate::framing::{Ack, Message};

/// Outcome of handling one inbound message.
#[derive(Debug)]
pub struct HandleResult {
    /// ACK to deliver back to the batch sender (only for inbound batches).
    pub ack: Option<Ack>,
    /// What happened to a received batch (only for inbound batches).
    pub outcome: Option<BatchOutcome>,
}

/// The next outbound batch for `peer`, or `None` when it is fully caught up.
///
/// Events the peer itself authored are never paged: they are already in the
/// peer's append-only log, and re-sending them would burn page slots and
/// force pointless `Duplicate` ACKs forever.
pub fn next_batch(
    engine: &SyncEngine,
    db: &Database,
    peer: &DeviceId,
    limit: usize,
) -> Result<Option<Message>, SessionError> {
    let cursor = get_cursor(db, peer)?;
    let events = db.events_since_except(cursor, peer, limit)?;
    if events.is_empty() {
        Ok(None)
    } else {
        let batch = EventBatch::new(engine.device().clone(), events);
        Ok(Some(Message::Batch { batch }))
    }
}

/// Applies one inbound frame. Batches are answered with an `Ack` for the
/// last event of the batch (see crate docs for why failures are ACKed past);
/// ACKs advance our cursor for the acking peer, monotonically, and only when
/// they address this device.
pub fn handle_message(
    engine: &mut SyncEngine,
    db: &mut Database,
    message: &Message,
) -> Result<HandleResult, SessionError> {
    match message {
        Message::Batch { batch } => {
            let outcome = engine.apply_batch(db, batch)?;
            let ack = batch.events.last().map(|event| Ack {
                acked_by: engine.device().clone(),
                for_device: batch.from.clone(),
                last_event_id: event.event_id.clone(),
            });
            Ok(HandleResult {
                ack,
                outcome: Some(outcome),
            })
        }
        Message::Ack { ack } => {
            if ack.for_device != *engine.device() {
                return Ok(HandleResult {
                    ack: None,
                    outcome: None,
                });
            }
            if let Some(seq) = db.event_seq(&ack.last_event_id)? {
                advance_cursor(db, &ack.acked_by, seq)?;
            }
            Ok(HandleResult {
                ack: None,
                outcome: None,
            })
        }
        // Hello belongs to the session handshake; Done marks the peer's
        // outbound as finished. Neither changes state here. Blob frames
        // likewise: the connection session drives BlobReceiver directly,
        // the pure batch session ignores them.
        Message::Hello { .. }
        | Message::Done
        | Message::BatchesDone
        | Message::BlobWant { .. }
        | Message::BlobBegin { .. }
        | Message::BlobChunk { .. }
        | Message::BlobEnd { .. }
        | Message::BlobAck { .. }
        | Message::BlobPhaseDone => Ok(HandleResult {
            ack: None,
            outcome: None,
        }),
    }
}

/// Convenience page size matching the transport contract.
pub fn default_limit() -> usize {
    DEFAULT_BATCH_LIMIT
}

/// Recomputes a dynamic [`BlobExchange`](crate::blobs::BlobExchange)
/// from the post-batch workspace: offers every blob file present in
/// `blob_dir`, and wants every hash referenced by a live capture
/// that is missing locally — `image_asset` hashes only when the
/// synced `SyncPrefs.sync_images` is on, `audio_asset` hashes only
/// when `sync_audio` is on. Called by the iroh session after both
/// sides signal `BatchesDone`, so captures and prefs synced in
/// this very session already shape the blob phase.
pub fn dynamic_blob_exchange(
    db: &Database,
    blob_dir: &std::path::Path,
) -> Result<crate::blobs::BlobExchange, SessionError> {
    use crate::blobs::{BlobExchange, BlobOffer, MAX_BLOB_BYTES};

    let prefs = db.sync_prefs()?;
    let mut offer = Vec::new();
    if let Ok(entries) = std::fs::read_dir(blob_dir) {
        for entry in entries.flatten() {
            let path = entry.path();
            let is_file = entry.file_type().map(|t| t.is_file()).unwrap_or(false);
            let size = entry.metadata().map(|m| m.len()).unwrap_or(u64::MAX);
            if is_file
                && size <= MAX_BLOB_BYTES
                && let Some(hash) = path.file_name().and_then(|n| n.to_str())
            {
                offer.push(BlobOffer::file(hash.to_string(), path, size));
            }
        }
    }

    // Active captures page by page (stable cursor), plus trashed
    // ones so a restore never has to wait for a later sync.
    let mut referenced: Vec<String> = Vec::new();
    let mut consider = |capture: &essencia_core::domain::Capture| {
        if prefs.sync_images
            && let Some(hash) = &capture.image_asset
            && !referenced.contains(hash)
        {
            referenced.push(hash.clone());
        }
        if prefs.sync_audio
            && let Some(hash) = &capture.audio_asset
            && !referenced.contains(hash)
        {
            referenced.push(hash.clone());
        }
    };
    let mut before: Option<essencia_core::ids::EntityId> = None;
    loop {
        let page = db.list_captures_page(500, before.as_ref())?;
        let exhausted = page.len() < 500;
        before = page.last().map(|capture| capture.id.clone());
        for capture in &page {
            consider(capture);
        }
        if exhausted {
            break;
        }
    }
    for capture in db.list_trashed_captures(1_000_000)? {
        consider(&capture);
    }

    let wanted = referenced
        .into_iter()
        .filter(|hash| !blob_dir.join(hash).is_file())
        .collect();
    Ok(BlobExchange {
        offer,
        wanted,
        blob_dir: Some(blob_dir.to_path_buf()),
    })
}

/// Session failures: store trouble, engine trouble, or corrupt cursor state.
#[derive(Debug, thiserror::Error)]
pub enum SessionError {
    /// SQLite failure.
    #[error(transparent)]
    Store(#[from] StoreError),
    /// Cursor bookkeeping failure.
    #[error(transparent)]
    Transport(#[from] crate::cursor::TransportError),
    /// Batch application failed for a fatal reason.
    #[error(transparent)]
    Engine(#[from] EngineError),
    /// Workspace lock poisoned (a thread panicked holding it).
    #[error(transparent)]
    Workspace(#[from] essencia_core::WorkspaceError),
}
