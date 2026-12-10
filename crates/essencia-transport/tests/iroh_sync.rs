//! Real QUIC convergence: two in-process iroh endpoints sync both directions
//! over a single connection (ADR-0002). Gated behind the `iroh` feature.

#![cfg(feature = "iroh")]

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, SyncStamp, Task, TaskStatus};
use essencia_core::engine::SyncEngine;
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::store::Database;
use essencia_core::sync::EntityKind;
use iroh::endpoint::Endpoint;

use essencia_transport::iroh_transport::{
    SessionStats, advertise, bind_endpoint_with, memory_lookup, run_session, sync_now,
};

fn note(title: &str) -> Capture {
    Capture::note(title, "body", SyncStamp::legacy())
}

async fn serve_once(
    endpoint: &Endpoint,
    engine: &mut SyncEngine,
    db: &mut Database,
    label: &'static str,
) -> SessionStats {
    let incoming = endpoint.accept().await.expect(label);
    let conn = incoming
        .accept()
        .expect("accepted")
        .await
        .expect("connected");
    run_session(conn, engine, db).await.unwrap()
}

#[tokio::test]
async fn two_endpoints_sync_both_directions_over_iroh() {
    let vault = VaultKey::generate();
    let mut db_a = Database::open_in_memory().unwrap();
    let mut db_b = Database::open_in_memory().unwrap();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let mut engine_a = SyncEngine::load(&mut db_a, device_a.clone(), vault.clone()).unwrap();
    let mut engine_b = SyncEngine::load(&mut db_b, device_b.clone(), vault.clone()).unwrap();

    let mut capture = note("phone note");
    engine_a.save_capture(&mut db_a, &mut capture).unwrap();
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
    engine_b.save_task(&mut db_b, &mut task).unwrap();

    let lookup = memory_lookup();
    let endpoint_a = bind_endpoint_with(&lookup).await.unwrap();
    let endpoint_b = bind_endpoint_with(&lookup).await.unwrap();
    advertise(&lookup, &endpoint_a);
    advertise(&lookup, &endpoint_b);

    // Pair each device with the other's endpoint id (ADR-0003): the session
    // authenticates the conn's remote EndpointId against this row.
    db_a.upsert_device(
        &device_b,
        "B",
        &[0u8; 32],
        Some(&endpoint_b.id().to_string()),
        None,
    )
    .unwrap();
    db_b.upsert_device(
        &device_a,
        "A",
        &[0u8; 32],
        Some(&endpoint_a.id().to_string()),
        None,
    )
    .unwrap();

    // The session is role-symmetric, so one connection carries both
    // directions. `join!` polls both halves inside this one task: rusqlite
    // databases are `!Sync`, so `tokio::spawn` is not an option here.
    let peer_b = endpoint_b.id();
    let (stats_b, stats_a) = tokio::join!(
        serve_once(&endpoint_b, &mut engine_b, &mut db_b, "first session"),
        async {
            sync_now(&endpoint_a, peer_b, &mut engine_a, &mut db_a)
                .await
                .unwrap()
        }
    );

    // A's capture reached B, and B's task reached A, in one session.
    assert_eq!(
        db_b.capture(&capture.id).unwrap().unwrap().title,
        "phone note"
    );
    assert!(
        db_a.local_stamp(EntityKind::Task, &task.id.to_string())
            .unwrap()
            .is_some(),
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
    let (idle_b, idle_a) = tokio::join!(
        serve_once(&endpoint_b, &mut engine_b, &mut db_b, "second session"),
        async {
            sync_now(&endpoint_a, peer_b, &mut engine_a, &mut db_a)
                .await
                .unwrap()
        }
    );
    assert_eq!(idle_a.batches_sent, 0);
    assert_eq!(idle_b.batches_sent, 0);

    // New local edits travel on the next session.
    let mut second = note("after sync");
    engine_a.save_capture(&mut db_a, &mut second).unwrap();
    let peer_b = endpoint_b.id();
    let (stats_b2, stats) = tokio::join!(
        serve_once(&endpoint_b, &mut engine_b, &mut db_b, "third session"),
        async {
            sync_now(&endpoint_a, peer_b, &mut engine_a, &mut db_a)
                .await
                .unwrap()
        }
    );
    assert_eq!(stats.batches_sent, 1);
    assert_eq!(stats_b2.applied, 1);
    assert_eq!(
        db_b.capture(&second.id).unwrap().unwrap().title,
        "after sync"
    );
}
