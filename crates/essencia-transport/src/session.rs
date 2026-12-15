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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::blobs::MAX_BLOB_BYTES;
    use essencia_core::crypto::VaultKey;
    use essencia_core::domain::{Capture, SyncStamp};
    use essencia_core::engine::SyncEngine;
    use essencia_core::store::Database;

    fn pair() -> (SyncEngine, Database, SyncEngine, Database) {
        let vault = VaultKey::generate();
        let mut db_a = Database::open_in_memory().unwrap();
        let mut db_b = Database::open_in_memory().unwrap();
        let engine_a = SyncEngine::load(&mut db_a, DeviceId::generate(), vault.clone()).unwrap();
        let engine_b = SyncEngine::load(&mut db_b, DeviceId::generate(), vault).unwrap();
        (engine_a, db_a, engine_b, db_b)
    }

    fn save_note(engine: &mut SyncEngine, db: &mut Database, title: &str) -> Capture {
        let mut capture = Capture::note(title, "body", SyncStamp::legacy());
        engine.save_capture(db, &mut capture).unwrap();
        capture
    }

    fn batch_of(message: Message) -> EventBatch {
        match message {
            Message::Batch { batch } => batch,
            other => panic!("expected a batch, got {other:?}"),
        }
    }

    #[test]
    fn peer_authored_events_are_never_paged_back() {
        let (mut engine_a, mut db_a, mut engine_b, mut db_b) = pair();
        let device_a = engine_a.device().clone();
        let device_b = engine_b.device().clone();
        save_note(&mut engine_b, &mut db_b, "from-b");
        save_note(&mut engine_a, &mut db_a, "from-a");

        // B -> A delivery of B's own event.
        let first = next_batch(&engine_b, &db_b, &device_a, 100)
            .unwrap()
            .expect("B has one event for A");
        let reply = handle_message(&mut engine_a, &mut db_a, &first).unwrap();
        assert_eq!(reply.outcome.unwrap().applied, 1);

        // A's outbound page for B must contain only A's own event,
        // never B's authored event echoed back.
        let page = batch_of(
            next_batch(&engine_a, &db_a, &device_b, 100)
                .unwrap()
                .expect("A has one event for B"),
        );
        assert_eq!(page.events.len(), 1);

        // Deliver + ACK: with the cursor advanced, A has nothing
        // left for B even though A's log now holds both events.
        let reply =
            handle_message(&mut engine_b, &mut db_b, &Message::Batch { batch: page }).unwrap();
        let ack = reply.ack.expect("batch is acked");
        handle_message(&mut engine_a, &mut db_a, &Message::Ack { ack }).unwrap();
        assert!(
            next_batch(&engine_a, &db_a, &device_b, 100)
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn small_limit_paging_repeats_until_acked() {
        let (engine_a, mut db_a, mut engine_b, mut db_b) = pair();
        let device_b = engine_b.device().clone();
        let mut engine_a = engine_a;
        save_note(&mut engine_a, &mut db_a, "one");
        save_note(&mut engine_a, &mut db_a, "two");
        save_note(&mut engine_a, &mut db_a, "three");

        let first = batch_of(next_batch(&engine_a, &db_a, &device_b, 1).unwrap().unwrap());
        assert_eq!(first.events.len(), 1);
        // No ACK yet: the same page is offered again (resume-safe).
        let again = batch_of(next_batch(&engine_a, &db_a, &device_b, 1).unwrap().unwrap());
        assert_eq!(again.events[0].event_id, first.events[0].event_id);

        let reply =
            handle_message(&mut engine_b, &mut db_b, &Message::Batch { batch: first }).unwrap();
        handle_message(
            &mut engine_a,
            &mut db_a,
            &Message::Ack {
                ack: reply.ack.unwrap(),
            },
        )
        .unwrap();

        let second = batch_of(next_batch(&engine_a, &db_a, &device_b, 1).unwrap().unwrap());
        assert_ne!(second.events[0].event_id, again.events[0].event_id);
    }

    #[test]
    fn empty_batch_reports_outcome_without_ack() {
        let (mut engine_a, mut db_a, engine_b, _db_b) = pair();
        let empty = EventBatch::new(engine_b.device().clone(), Vec::new());
        let reply =
            handle_message(&mut engine_a, &mut db_a, &Message::Batch { batch: empty }).unwrap();
        assert!(reply.ack.is_none());
        let outcome = reply.outcome.expect("batch outcome is reported");
        assert_eq!(outcome.applied, 0);
        assert!(outcome.failed.is_empty());
    }

    #[test]
    fn non_batch_messages_are_noops() {
        let (mut engine_a, mut db_a, engine_b, _db_b) = pair();
        save_note(&mut engine_a, &mut db_a, "stable");
        let hash = "a".repeat(64);
        let messages = vec![
            Message::Hello {
                device: engine_b.device().clone(),
            },
            Message::Done,
            Message::BatchesDone,
            Message::BlobWant {
                hashes: vec![hash.clone()],
            },
            Message::BlobBegin {
                hash: hash.clone(),
                size: 3,
            },
            Message::BlobChunk {
                hash: hash.clone(),
                offset: 0,
                data: "AA".to_string(),
            },
            Message::BlobEnd { hash: hash.clone() },
            Message::BlobAck {
                hash: hash.clone(),
                ok: true,
            },
            Message::BlobPhaseDone,
        ];
        for message in &messages {
            let reply = handle_message(&mut engine_a, &mut db_a, message).unwrap();
            assert!(reply.ack.is_none(), "no ack for {message:?}");
            assert!(reply.outcome.is_none(), "no outcome for {message:?}");
        }
        assert_eq!(db_a.list_captures(10).unwrap().len(), 1);
    }

    fn unique_temp_dir(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "essencia-session-test-{}-{tag}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn dynamic_blob_exchange_filters_offers_and_wants_by_prefs() {
        let mut db = Database::open_in_memory().unwrap();
        let mut engine =
            SyncEngine::load(&mut db, DeviceId::generate(), VaultKey::generate()).unwrap();
        let dir = unique_temp_dir("exchange");

        let hash_present = "a".repeat(64);
        let hash_big = "b".repeat(64);
        let hash_missing_audio = "d".repeat(64);
        let hash_missing_image = "e".repeat(64);
        std::fs::write(dir.join(&hash_present), b"blob-bytes").unwrap();
        // Sparse oversized file: over the cap, must not be offered.
        std::fs::File::create(dir.join(&hash_big))
            .unwrap()
            .set_len(MAX_BLOB_BYTES + 1)
            .unwrap();
        // A directory named like a hash is not a file: not offered.
        std::fs::create_dir(dir.join("c".repeat(64))).unwrap();

        let mut capture = save_note(&mut engine, &mut db, "media");
        capture.image_asset = Some(hash_present.clone());
        capture.audio_asset = Some(hash_missing_audio.clone());
        engine.save_capture(&mut db, &mut capture).unwrap();

        let mut other = save_note(&mut engine, &mut db, "image-only");
        other.image_asset = Some(hash_missing_image.clone());
        engine.save_capture(&mut db, &mut other).unwrap();
        // Trashed captures still reference their blobs (restore path).
        let mut trashed = save_note(&mut engine, &mut db, "trashed");
        trashed.image_asset = Some(hash_missing_image.clone());
        engine.save_capture(&mut db, &mut trashed).unwrap();
        engine.trash_capture(&mut db, &mut trashed).unwrap();

        let exchange = dynamic_blob_exchange(&db, &dir).unwrap();
        let offered: Vec<&str> = exchange.offer.iter().map(|o| o.hash()).collect();
        assert_eq!(offered, vec![hash_present.as_str()]);
        assert_eq!(exchange.wanted.len(), 2);
        assert!(exchange.wanted.contains(&hash_missing_audio));
        assert!(exchange.wanted.contains(&hash_missing_image));

        // Images off: the missing image hash is no longer wanted;
        // the missing audio hash still is.
        let mut prefs = db.sync_prefs().unwrap();
        prefs.sync_images = false;
        engine.save_sync_prefs(&mut db, &mut prefs).unwrap();
        let exchange = dynamic_blob_exchange(&db, &dir).unwrap();
        assert_eq!(exchange.wanted, vec![hash_missing_audio.clone()]);

        // Audio off too: nothing wanted.
        let mut prefs = db.sync_prefs().unwrap();
        prefs.sync_audio = false;
        engine.save_sync_prefs(&mut db, &mut prefs).unwrap();
        let exchange = dynamic_blob_exchange(&db, &dir).unwrap();
        assert!(exchange.wanted.is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn dynamic_blob_exchange_missing_dir_offers_nothing_but_still_wants() {
        let mut db = Database::open_in_memory().unwrap();
        let mut engine =
            SyncEngine::load(&mut db, DeviceId::generate(), VaultKey::generate()).unwrap();
        let missing_hash = "f".repeat(64);
        let mut capture = save_note(&mut engine, &mut db, "media");
        capture.image_asset = Some(missing_hash.clone());
        engine.save_capture(&mut db, &mut capture).unwrap();

        let dir = std::env::temp_dir().join(format!(
            "essencia-session-test-{}-does-not-exist",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        let exchange = dynamic_blob_exchange(&db, &dir).unwrap();
        assert!(exchange.offer.is_empty());
        assert_eq!(exchange.wanted, vec![missing_hash]);
    }
}
