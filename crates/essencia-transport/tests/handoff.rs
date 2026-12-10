//! End-to-end sync over a hand-delivered byte pipe, exactly the convergence
//! proof style of `essencia-core/tests/convergence.rs` — but through the real
//! framing codec, cursors, and ACK logic instead of direct engine calls.

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, SyncStamp};
use essencia_core::engine::SyncEngine;
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::store::Database;

use essencia_transport::{
    Ack, Decoder, Message, advance_cursor, default_limit, encode_frame, get_cursor, handle_message,
    next_batch,
};

/// Two nodes that must share one vault, or every apply silently fails to decode.
fn pair(vault: &VaultKey) -> (SyncEngine, Database, SyncEngine, Database) {
    let mut db_a = Database::open_in_memory().unwrap();
    let mut db_b = Database::open_in_memory().unwrap();
    let engine_a = SyncEngine::load(&mut db_a, DeviceId::generate(), vault.clone()).unwrap();
    let engine_b = SyncEngine::load(&mut db_b, DeviceId::generate(), vault.clone()).unwrap();
    (engine_a, db_a, engine_b, db_b)
}

fn note(title: &str) -> Capture {
    Capture::note(title, "body", SyncStamp::legacy())
}

/// Delivers one direction to quiescence: batches out, ACKs back in.
fn pump(
    sender: &mut SyncEngine,
    sender_db: &mut Database,
    peer_id: &DeviceId,
    receiver: &mut SyncEngine,
    receiver_db: &mut Database,
    receiver_decoder: &mut Decoder,
    sender_decoder: &mut Decoder,
) -> usize {
    let mut delivered = 0;
    while let Some(message) = next_batch(sender, sender_db, peer_id, default_limit()).unwrap() {
        let bytes = encode_frame(&message).unwrap();
        // Chop mid-frame: the decoder must reassemble from arbitrary chunks.
        let mid = bytes.len() / 2;
        let messages = receiver_decoder
            .push(&bytes[..mid])
            .unwrap()
            .into_iter()
            .chain(receiver_decoder.push(&bytes[mid..]).unwrap())
            .collect::<Vec<_>>();
        assert_eq!(messages.len(), 1);
        delivered += 1;
        let reply = handle_message(receiver, receiver_db, &messages[0]).unwrap();
        assert_eq!(
            reply.outcome.as_ref().unwrap().failed,
            Vec::new(),
            "a batch from the shared vault must not fail to decode"
        );
        if let Some(ack) = reply.ack {
            let ack_bytes = encode_frame(&Message::Ack { ack }).unwrap();
            for inbound in sender_decoder.push(&ack_bytes).unwrap() {
                handle_message(sender, sender_db, &inbound).unwrap();
            }
        }
    }
    delivered
}

#[test]
fn two_devices_converge_through_the_byte_pipe() {
    let vault = VaultKey::generate();
    let (mut engine_a, mut db_a, mut engine_b, mut db_b) = pair(&vault);
    let device_a = engine_a.device().clone();
    let device_b = engine_b.device().clone();

    let mut capture_a = note("phone note");
    engine_a.save_capture(&mut db_a, &mut capture_a).unwrap();

    let mut dec_a = Decoder::default();
    let mut dec_b = Decoder::default();
    let sent = pump(
        &mut engine_a,
        &mut db_a,
        &device_b,
        &mut engine_b,
        &mut db_b,
        &mut dec_b,
        &mut dec_a,
    );
    assert_eq!(sent, 1, "one page covers one event");
    assert_eq!(
        db_b.capture(&capture_a.id).unwrap().unwrap().title,
        "phone note"
    );
    assert_eq!(
        get_cursor(&db_a, &device_b).unwrap(),
        db_a.last_event_seq().unwrap(),
        "the ACK advanced the resume cursor to the delivered seq"
    );

    // B edits; the same pump runs in the other direction.
    let mut moved = db_b.capture(&capture_a.id).unwrap().unwrap();
    moved.body = "edited on tablet".to_string();
    engine_b.save_capture(&mut db_b, &mut moved).unwrap();

    let sent = pump(
        &mut engine_b,
        &mut db_b,
        &device_a,
        &mut engine_a,
        &mut db_a,
        &mut dec_a,
        &mut dec_b,
    );
    assert_eq!(sent, 1);
    assert_eq!(
        db_a.capture(&capture_a.id).unwrap().unwrap().body,
        "edited on tablet"
    );

    // Fully caught up both ways: no further pages.
    assert!(
        next_batch(&engine_a, &db_a, &device_b, default_limit())
            .unwrap()
            .is_none()
    );
    assert!(
        next_batch(&engine_b, &db_b, &device_a, default_limit())
            .unwrap()
            .is_none()
    );
}

#[test]
fn a_replayed_batch_is_duplicate_and_cannot_rewind_the_cursor() {
    let vault = VaultKey::generate();
    let (mut engine_a, mut db_a, mut engine_b, mut db_b) = pair(&vault);
    let device_b = engine_b.device().clone();

    let mut capture = note("once");
    let event = engine_a.save_capture(&mut db_a, &mut capture).unwrap();
    let message = next_batch(&engine_a, &db_a, &device_b, default_limit())
        .unwrap()
        .unwrap();
    let bytes = encode_frame(&message).unwrap();

    let mut dec_a = Decoder::default();
    let first = Decoder::default().push(&bytes).unwrap().remove(0);
    let reply = handle_message(&mut engine_b, &mut db_b, &first).unwrap();
    assert_eq!(reply.outcome.unwrap().applied, 1);

    let ack_frame = encode_frame(&Message::Ack {
        ack: reply.ack.clone().unwrap(),
    })
    .unwrap();
    for inbound in dec_a.push(&ack_frame).unwrap() {
        handle_message(&mut engine_a, &mut db_a, &inbound).unwrap();
    }
    let cursor = get_cursor(&db_a, &device_b).unwrap();
    assert_eq!(cursor, 1);
    assert_eq!(reply.ack.unwrap().last_event_id, event.event_id);

    // Deliver the identical frame again: duplicate, ACKed, cursor holds.
    let replay = Decoder::default().push(&bytes).unwrap().remove(0);
    let reply = handle_message(&mut engine_b, &mut db_b, &replay).unwrap();
    assert_eq!(reply.outcome.unwrap().duplicate, 1);
    for inbound in dec_a
        .push(
            &encode_frame(&Message::Ack {
                ack: reply.ack.unwrap(),
            })
            .unwrap(),
        )
        .unwrap()
    {
        handle_message(&mut engine_a, &mut db_a, &inbound).unwrap();
    }
    assert_eq!(get_cursor(&db_a, &device_b).unwrap(), cursor);
}

#[test]
fn stale_acks_and_acks_for_another_device_never_move_our_cursor() {
    let vault = VaultKey::generate();
    let (mut engine_a, mut db_a, engine_b, _db_b) = pair(&vault);
    let device_a = engine_a.device().clone();
    for i in 0..3 {
        let mut capture = note(&format!("event {i}"));
        engine_a.save_capture(&mut db_a, &mut capture).unwrap();
    }
    let events = db_a.events_since(0, 10).unwrap();
    let peer = engine_b.device().clone();

    let ack = |acked_by: DeviceId, for_device: DeviceId, last_event_id: EntityId| Message::Ack {
        ack: Ack {
            acked_by,
            for_device,
            last_event_id,
        },
    };

    // ACK of seq 3 moves the cursor.
    handle_message(
        &mut engine_a,
        &mut db_a,
        &ack(peer.clone(), device_a.clone(), events[2].event_id.clone()),
    )
    .unwrap();
    assert_eq!(get_cursor(&db_a, &peer).unwrap(), 3);

    // A late ACK of seq 1 must not rewind it.
    handle_message(
        &mut engine_a,
        &mut db_a,
        &ack(peer.clone(), device_a.clone(), events[0].event_id.clone()),
    )
    .unwrap();
    assert_eq!(get_cursor(&db_a, &peer).unwrap(), 3);

    // An ACK addressed to another device's log is ignored entirely.
    let foreign = DeviceId::generate();
    handle_message(
        &mut engine_a,
        &mut db_a,
        &ack(peer.clone(), foreign.clone(), events[2].event_id.clone()),
    )
    .unwrap();
    assert_eq!(get_cursor(&db_a, &peer).unwrap(), 3);
    assert_eq!(get_cursor(&db_a, &foreign).unwrap(), 0);

    // The cursor API itself rejects rewinding too.
    assert!(!advance_cursor(&mut db_a, &peer, 1).unwrap());
}

#[test]
fn acks_for_unknown_events_are_ignored() {
    let vault = VaultKey::generate();
    let (mut engine_a, mut db_a, engine_b, _db_b) = pair(&vault);
    let device_a = engine_a.device().clone();
    handle_message(
        &mut engine_a,
        &mut db_a,
        &Message::Ack {
            ack: Ack {
                acked_by: engine_b.device().clone(),
                for_device: device_a,
                last_event_id: EntityId::new(),
            },
        },
    )
    .unwrap();
    assert_eq!(get_cursor(&db_a, engine_b.device()).unwrap(), 0);
}

#[test]
fn a_wrong_vault_batch_fails_every_event_and_is_acked_past_by_design() {
    // Policy under test (crate docs): failed events are ACKed past so a
    // poison-pill batch cannot stall a session forever; the caller surfaces
    // `BatchOutcome::failed` to the user instead of spinning. A wrong-vault
    // pairing is a configuration error, and the receiver keeps its store
    // untouched.
    let mut db_a = Database::open_in_memory().unwrap();
    let mut engine_a =
        SyncEngine::load(&mut db_a, DeviceId::generate(), VaultKey::generate()).unwrap();
    let mut db_b = Database::open_in_memory().unwrap();
    let mut engine_b =
        SyncEngine::load(&mut db_b, DeviceId::generate(), VaultKey::generate()).unwrap();

    let mut capture = note("mispaired");
    let event = engine_a.save_capture(&mut db_a, &mut capture).unwrap();
    let device_b = engine_b.device().clone();
    let message = next_batch(&engine_a, &db_a, &device_b, default_limit())
        .unwrap()
        .unwrap();

    let inbound = Decoder::default()
        .push(&encode_frame(&message).unwrap())
        .unwrap()
        .remove(0);
    let reply = handle_message(&mut engine_b, &mut db_b, &inbound).unwrap();
    let outcome = reply.outcome.unwrap();
    assert_eq!(outcome.applied, 0);
    assert_eq!(outcome.failed.len(), 1, "the user sees this failure");
    assert_eq!(db_b.last_event_seq().unwrap(), 0, "nothing was written");
    assert_eq!(reply.ack.unwrap().last_event_id, event.event_id);
}
