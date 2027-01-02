//! Real QUIC convergence: two in-process iroh endpoints sync both directions
//! over a single connection (ADR-0002). Gated behind the `iroh` feature.

#![cfg(feature = "iroh")]

use std::sync::Arc;

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, SyncStamp, Task, TaskStatus};
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::store::Database;
use essencia_core::sync::EntityKind;
use essencia_core::workspace::Workspace;
use iroh::endpoint::Endpoint;

use essencia_transport::BlobExchange;
use essencia_transport::iroh_transport::{
    CancelToken, IrohError, SessionControl, SessionStats, advertise, bind_endpoint_with,
    memory_lookup, run_session, serve_and_sync, sync_now, sync_now_with_blobs_controlled,
};

fn note(title: &str) -> Capture {
    Capture::note(title, "body", SyncStamp::legacy())
}

async fn serve_once(
    endpoint: &Endpoint,
    workspace: &Workspace,
    label: &'static str,
) -> SessionStats {
    let incoming = endpoint.accept().await.expect(label);
    let conn = incoming
        .accept()
        .expect("accepted")
        .await
        .expect("connected");
    run_session(conn, workspace).await.unwrap()
}

#[tokio::test]
async fn two_endpoints_sync_both_directions_over_iroh() {
    let vault = VaultKey::generate();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let ws_a = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_a.clone(),
        vault.clone(),
    )
    .unwrap();
    let ws_b = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_b.clone(),
        vault.clone(),
    )
    .unwrap();

    let mut capture = note("phone note");
    ws_a.with(|db, engine| engine.save_capture(db, &mut capture).unwrap())
        .unwrap();
    let mut task = Task {
        id: EntityId::new(),
        source_id: "local".into(),
        title: "develop film".into(),
        due_at: None,
        due_label: String::new(),
        status: TaskStatus::Upcoming,
        capture_id: None,
        stamp: SyncStamp::legacy(),
    };
    ws_b.with(|db, engine| engine.save_task(db, &mut task).unwrap())
        .unwrap();

    let lookup = memory_lookup();
    let endpoint_a = bind_endpoint_with(&lookup).await.unwrap();
    let endpoint_b = bind_endpoint_with(&lookup).await.unwrap();
    advertise(&lookup, &endpoint_a);
    advertise(&lookup, &endpoint_b);

    // Pair each device with the other's endpoint id (ADR-0003): the session
    // authenticates the conn's remote EndpointId against this row.
    ws_a.with(|db, _engine| {
        db.upsert_device(
            &device_b,
            "B",
            &[0u8; 32],
            Some(&endpoint_b.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();
    ws_b.with(|db, _engine| {
        db.upsert_device(
            &device_a,
            "A",
            &[0u8; 32],
            Some(&endpoint_a.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();

    // The session is role-symmetric, so one connection carries both
    // directions. `join!` polls both halves inside this one task: rusqlite
    // databases are `!Sync`, so `tokio::spawn` is not an option here.
    let peer_b = endpoint_b.id();
    let (stats_b, stats_a) = tokio::join!(serve_once(&endpoint_b, &ws_b, "first session"), async {
        sync_now(&endpoint_a, peer_b, &ws_a).await.unwrap()
    });

    // A's capture reached B, and B's task reached A, in one session.
    assert_eq!(
        ws_b.with(|db, _engine| db.capture(&capture.id).unwrap().unwrap().title)
            .unwrap(),
        "phone note"
    );
    assert!(
        ws_a.with(|db, _engine| db
            .local_stamp(EntityKind::Task, &task.id.to_string())
            .unwrap()
            .is_some())
            .unwrap(),
        "B's task must exist on A after the session"
    );
    assert_eq!(stats_a.applied, 1);
    assert_eq!(stats_a.batches_sent, 1);
    assert_eq!(stats_b.applied, 1);
    assert_eq!(stats_b.batches_sent, 1);
    assert_eq!(stats_a.failed, 0);
    assert_eq!(stats_b.failed, 0);

    // Cursors advanced: a redial sends nothing new.
    let peer_b = endpoint_b.id();
    let (idle_b, idle_a) = tokio::join!(serve_once(&endpoint_b, &ws_b, "second session"), async {
        sync_now(&endpoint_a, peer_b, &ws_a).await.unwrap()
    });
    assert_eq!(idle_a.batches_sent, 0);
    assert_eq!(idle_b.batches_sent, 0);

    // New local edits travel on the next session.
    let mut second = note("after sync");
    ws_a.with(|db, engine| engine.save_capture(db, &mut second).unwrap())
        .unwrap();
    let peer_b = endpoint_b.id();
    let (stats_b2, stats) = tokio::join!(serve_once(&endpoint_b, &ws_b, "third session"), async {
        sync_now(&endpoint_a, peer_b, &ws_a).await.unwrap()
    });
    assert_eq!(stats.batches_sent, 1);
    assert_eq!(stats_b2.applied, 1);
    assert_eq!(
        ws_b.with(|db, _engine| db.capture(&second.id).unwrap().unwrap().title)
            .unwrap(),
        "after sync"
    );
}

/// ADR-0006 §3: the session locks the workspace per operation, never for
/// its whole lifetime — a capture saved on the same workspace completes
/// while a session is in flight (instead of blocking behind it), then
/// travels on the next session.
#[tokio::test]
async fn save_completes_while_session_in_flight() {
    let vault = VaultKey::generate();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let ws_a = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_a.clone(),
        vault.clone(),
    )
    .unwrap();
    let ws_b = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_b.clone(),
        vault.clone(),
    )
    .unwrap();

    let lookup = memory_lookup();
    let endpoint_a = bind_endpoint_with(&lookup).await.unwrap();
    let endpoint_b = bind_endpoint_with(&lookup).await.unwrap();
    advertise(&lookup, &endpoint_a);
    advertise(&lookup, &endpoint_b);
    ws_a.with(|db, _engine| {
        db.upsert_device(
            &device_b,
            "B",
            &[0u8; 32],
            Some(&endpoint_b.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();
    ws_b.with(|db, _engine| {
        db.upsert_device(
            &device_a,
            "A",
            &[0u8; 32],
            Some(&endpoint_a.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();

    // The save runs as a third future in the same join!: it is polled
    // while both session halves are still in flight. Under the old
    // `&mut engine` session shape this could not even be expressed.
    let ws_a_save = Arc::clone(&ws_a);
    let peer_b = endpoint_b.id();
    let (_stats_b, _stats_a, saved_id) =
        tokio::time::timeout(std::time::Duration::from_secs(30), async {
            tokio::join!(
                serve_once(&endpoint_b, &ws_b, "in-flight session"),
                async { sync_now(&endpoint_a, peer_b, &ws_a).await.unwrap() },
                async move {
                    let mut capture = note("saved during sync");
                    let id = capture.id.clone();
                    ws_a_save
                        .with(|db, engine| engine.save_capture(db, &mut capture).unwrap())
                        .unwrap();
                    id
                },
            )
        })
        .await
        .expect("save must not block behind the running session");

    // It landed locally during the session...
    assert!(
        ws_a.with(|db, _engine| db.capture(&saved_id).unwrap().is_some())
            .unwrap()
    );
    // ...and travels on the next one.
    let peer_b = endpoint_b.id();
    let (_b, _a) = tokio::join!(serve_once(&endpoint_b, &ws_b, "follow-up session"), async {
        sync_now(&endpoint_a, peer_b, &ws_a).await.unwrap()
    });
    assert_eq!(
        ws_b.with(|db, _engine| db.capture(&saved_id).unwrap().unwrap().title)
            .unwrap(),
        "saved during sync"
    );
}

/// ADR-0006 slice 5: a cancelled token aborts the session with partial
/// stats and — because cursors only advance on Ack — leaves resume
/// state untouched, so the same session can simply be retried.
#[tokio::test]
async fn precancelled_token_aborts_without_advancing_cursor() {
    let vault = VaultKey::generate();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let ws_a = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_a.clone(),
        vault.clone(),
    )
    .unwrap();
    let ws_b = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_b.clone(),
        vault.clone(),
    )
    .unwrap();

    let mut capture = note("never sent");
    ws_a.with(|db, engine| engine.save_capture(db, &mut capture).unwrap())
        .unwrap();

    let lookup = memory_lookup();
    let endpoint_a = bind_endpoint_with(&lookup).await.unwrap();
    let endpoint_b = bind_endpoint_with(&lookup).await.unwrap();
    advertise(&lookup, &endpoint_a);
    advertise(&lookup, &endpoint_b);
    ws_a.with(|db, _engine| {
        db.upsert_device(
            &device_b,
            "B",
            &[0u8; 32],
            Some(&endpoint_b.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();
    ws_b.with(|db, _engine| {
        db.upsert_device(
            &device_a,
            "A",
            &[0u8; 32],
            Some(&endpoint_a.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();

    let token = Arc::new(CancelToken::new());
    token.cancel();
    let progress = Arc::new(std::sync::Mutex::new(SessionStats::default()));
    let control = SessionControl {
        cancel: Some(token),
        progress: Some(Arc::clone(&progress)),
    };
    let peer_b = endpoint_b.id();
    // No serving future is joined: the pre-cancelled dial side aborts
    // before connecting, so a serve future would wait forever. The
    // bound B endpoint only provides a real address to dial.
    let _serve = serve_and_sync(&endpoint_b, &ws_b);
    let dial_result = tokio::time::timeout(
        std::time::Duration::from_secs(15),
        sync_now_with_blobs_controlled(&endpoint_a, peer_b, &ws_a, BlobExchange::empty(), control),
    )
    .await
    .expect("cancelled session must return promptly");
    match dial_result {
        Err(IrohError::Cancelled(stats)) => {
            assert_eq!(*progress.lock().unwrap(), stats);
        }
        other => panic!("expected Cancelled, got {other:?}"),
    }
    // Nothing was ACKed, so A's resume cursor for B never moved.
    let cursor = ws_a
        .with(|db, _engine| essencia_transport::cursor::get_cursor(db, &device_b).unwrap())
        .unwrap();
    assert_eq!(cursor, 0);
}

#[tokio::test]
async fn two_endpoints_sync_speaker_profile_tape_segments_and_audio_blob() {
    let vault = VaultKey::generate();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let ws_a = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_a.clone(),
        vault.clone(),
    )
    .unwrap();
    let ws_b = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_b.clone(),
        vault.clone(),
    )
    .unwrap();

    let audio_bytes = b"RIFF-fake-tape-audio-bytes".to_vec();
    let audio_hash = essencia_core::crypto::content_hash(&audio_bytes);

    let mut vec = vec![0.0_f32; essencia_core::diarization::EMBEDDING_DIM];
    vec[4] = 1.0;
    let emb_bytes = essencia_core::diarization::encode_embedding(&vec).unwrap();

    let (profile_id, _) = ws_a
        .with(|db, engine| {
            engine
                .remember_speaker_voice(db, None, "Casey", true, &emb_bytes, "2026-12-30T10:00:00")
                .unwrap()
        })
        .unwrap();

    let mut tape = Capture::voice("Team Sync", "/local/team-sync.wav", SyncStamp::legacy());
    tape.tags = vec!["tape".to_string()];
    tape.audio_asset = Some(audio_hash.clone());
    tape.transcript = Some("Casey: Ship it today.".to_string());
    tape.tape_segments = Some(vec![essencia_core::diarization::AttributedSegment {
        seq: 0,
        start_ms: 0,
        end_ms: 1_800,
        cluster_id: 0,
        speaker_profile_id: Some(profile_id.to_string()),
        speaker_label: "Casey".to_string(),
        text: "Ship it today.".to_string(),
    }]);
    ws_a.with(|db, engine| engine.save_capture(db, &mut tape).unwrap())
        .unwrap();

    let dir_a = std::env::temp_dir().join(format!("essencia-iroh-a-{}", EntityId::new()));
    let dir_b = std::env::temp_dir().join(format!("essencia-iroh-b-{}", EntityId::new()));
    let _ = std::fs::remove_dir_all(&dir_a);
    let _ = std::fs::remove_dir_all(&dir_b);
    std::fs::create_dir_all(&dir_a).unwrap();
    std::fs::create_dir_all(&dir_b).unwrap();
    std::fs::write(dir_a.join(&audio_hash), &audio_bytes).unwrap();

    let lookup = memory_lookup();
    let endpoint_a = bind_endpoint_with(&lookup).await.unwrap();
    let endpoint_b = bind_endpoint_with(&lookup).await.unwrap();
    advertise(&lookup, &endpoint_a);
    advertise(&lookup, &endpoint_b);

    ws_a.with(|db, _engine| {
        db.upsert_device(
            &device_b,
            "B",
            &[0u8; 32],
            Some(&endpoint_b.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();
    ws_b.with(|db, _engine| {
        db.upsert_device(
            &device_a,
            "A",
            &[0u8; 32],
            Some(&endpoint_a.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();

    let blobs_a = BlobExchange::dynamic(&dir_a);
    let blobs_b = BlobExchange::dynamic(&dir_b);
    let peer_b = endpoint_b.id();
    let control = SessionControl {
        cancel: None,
        progress: None,
    };

    let ((stats_b, received_b), (stats_a, _)) = tokio::join!(
        async {
            let incoming = endpoint_b.accept().await.expect("accept");
            let conn = incoming.accept().expect("accepted").await.expect("conn");
            essencia_transport::iroh_transport::run_session_with_blobs(conn, &ws_b, blobs_b)
                .await
                .unwrap()
        },
        async {
            sync_now_with_blobs_controlled(&endpoint_a, peer_b, &ws_a, blobs_a, control)
                .await
                .unwrap()
        }
    );

    assert_eq!(stats_a.failed, 0);
    assert_eq!(stats_b.failed, 0);
    assert_eq!(stats_b.applied, 2);

    let b_profiles = ws_b
        .with(|db, _engine| db.list_speaker_profiles().unwrap())
        .unwrap();
    assert_eq!(b_profiles.len(), 1);
    assert_eq!(b_profiles[0].id, profile_id.as_str());
    assert_eq!(b_profiles[0].display_name, "Casey");
    assert!(b_profiles[0].is_self);

    let b_tape = ws_b
        .with(|db, _engine| db.capture(&tape.id).unwrap().unwrap())
        .unwrap();
    assert_eq!(b_tape.audio_asset.as_deref(), Some(audio_hash.as_str()));
    assert_eq!(b_tape.tape_segments, tape.tape_segments);
    assert!(
        received_b
            .iter()
            .any(|(hash, bytes)| hash == &audio_hash && bytes == &audio_bytes),
        "peer B should receive audio blob {audio_hash}"
    );
    let _ = std::fs::remove_dir_all(&dir_a);
    let _ = std::fs::remove_dir_all(&dir_b);
}

/// Oversized/discarded blobs (even with garbage non-base64 chunks) and
/// hash-mismatched active blobs must ACK `ok: false`, increment
/// `stats.blob_failed`, leave `stats.blobs_received == 0` and
/// `received.is_empty()`, and let the session finish cleanly.
#[tokio::test]
async fn rejected_blobs_send_negative_ack_and_count_blob_failed() {
    use essencia_transport::iroh_transport::{ALPN, run_session_with_blobs};
    use essencia_transport::{Decoder, MAX_BLOB_BYTES, Message, encode_frame};

    let vault = VaultKey::generate();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let ws_b = Workspace::new(
        Database::open_in_memory().unwrap(),
        device_b.clone(),
        vault.clone(),
    )
    .unwrap();

    let lookup = memory_lookup();
    let endpoint_a = bind_endpoint_with(&lookup).await.unwrap();
    let endpoint_b = bind_endpoint_with(&lookup).await.unwrap();
    advertise(&lookup, &endpoint_a);
    advertise(&lookup, &endpoint_b);

    ws_b.with(|db, _engine| {
        db.upsert_device(
            &device_a,
            "A",
            &[0u8; 32],
            Some(&endpoint_a.id().to_string()),
            None,
        )
        .unwrap()
    })
    .unwrap();

    let oversized_hash = "a".repeat(64);
    let mismatch_hash = "b".repeat(64);
    let peer_b = endpoint_b.id();

    let ((stats_b, received_b), acks) = tokio::join!(
        async {
            let incoming = endpoint_b.accept().await.expect("accept");
            let conn = incoming.accept().expect("accepted").await.expect("conn");
            run_session_with_blobs(conn, &ws_b, BlobExchange::default())
                .await
                .unwrap()
        },
        async {
            let conn = endpoint_a.connect(peer_b, ALPN).await.unwrap();
            let (mut send, mut ack_recv) = conn.open_bi().await.unwrap();

            let frames = [
                Message::Hello {
                    device: device_a.clone(),
                },
                Message::BatchesDone,
                Message::BlobWant { hashes: vec![] },
                Message::BlobBegin {
                    hash: oversized_hash.clone(),
                    size: MAX_BLOB_BYTES + 1,
                },
                Message::BlobChunk {
                    hash: oversized_hash.clone(),
                    offset: 0,
                    data: "!!!not-base64!!!".to_string(),
                },
                Message::BlobEnd {
                    hash: oversized_hash.clone(),
                },
                Message::BlobBegin {
                    hash: mismatch_hash.clone(),
                    size: 3,
                },
                Message::BlobChunk {
                    hash: mismatch_hash.clone(),
                    offset: 0,
                    // Valid URL-safe base64 for `[0, 0, 0]`, whose BLAKE3
                    // digest does not match `"b".repeat(64)`.
                    data: "AAAA".to_string(),
                },
                Message::BlobEnd {
                    hash: mismatch_hash.clone(),
                },
                Message::BlobPhaseDone,
                Message::Done,
            ];
            for frame in &frames {
                send.write_all(&encode_frame(frame).unwrap()).await.unwrap();
            }
            send.finish().unwrap();

            let (_b_ack_send, mut b_inbound) = conn.accept_bi().await.unwrap();
            let drain_inbound = async {
                let mut buf = [0u8; 4096];
                while let Some(_n) = b_inbound.read(&mut buf).await.unwrap() {}
            };
            let read_acks = async {
                let mut decoder = Decoder::default();
                let mut buf = [0u8; 4096];
                let mut acks = Vec::new();
                while let Some(n) = ack_recv.read(&mut buf).await.unwrap() {
                    for msg in decoder.push(&buf[..n]).unwrap() {
                        if let Message::BlobAck { hash, ok } = msg {
                            acks.push((hash, ok));
                        }
                    }
                }
                acks
            };
            let (_, acks) = tokio::join!(drain_inbound, read_acks);
            acks
        }
    );

    assert_eq!(stats_b.failed, 0);
    assert_eq!(stats_b.blobs_received, 0);
    assert_eq!(stats_b.blob_bytes_received, 0);
    assert_eq!(stats_b.blob_failed, 2);
    assert!(received_b.is_empty());
    assert_eq!(acks, vec![(oversized_hash, false), (mismatch_hash, false)]);
}
