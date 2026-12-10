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

use essencia_transport::iroh_transport::{
    SessionStats, advertise, bind_endpoint_with, memory_lookup, run_session, sync_now,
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
