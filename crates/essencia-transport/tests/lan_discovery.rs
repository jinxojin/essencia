//! Live mDNS discovery between two endpoints on this host (ADR-0004):
//! neither side is told the other's address — the browse task must feed
//! the lookup before dialing succeeds. Retries mirror a shell that
//! starts discovery at launch and syncs later. Gated behind the
//! `lan-discovery` feature. (The real phone↔desktop gate is separate.)

#![cfg(feature = "lan-discovery")]

use std::time::Duration;

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, SyncStamp, Task, TaskStatus};
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::store::Database;
use essencia_core::sync::EntityKind;
use essencia_core::workspace::Workspace;
use essencia_transport::iroh_transport::{serve_and_sync, sync_now};
use essencia_transport::lan_discovery::bind_endpoint_lan;

#[tokio::test]
async fn two_endpoints_find_each_other_via_mdns() {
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

    let (endpoint_a, _disc_a) = bind_endpoint_lan(&device_a, None).await.unwrap();
    let (endpoint_b, _disc_b) = bind_endpoint_lan(&device_b, None).await.unwrap();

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

    let mut capture = Capture::note("lan note", "found via mdns", SyncStamp::legacy());
    ws_a.with(|db, engine| engine.save_capture(db, &mut capture).unwrap())
        .unwrap();
    let mut task = Task {
        id: EntityId::new(),
        source_id: "local".into(),
        title: "lan task".into(),
        due_at: None,
        due_label: String::new(),
        status: TaskStatus::Upcoming,
        capture_id: None,
        stamp: SyncStamp::legacy(),
    };
    ws_b.with(|db, engine| engine.save_task(db, &mut task).unwrap())
        .unwrap();

    // Discovery is asynchronous: retry the dial until the browse task has
    // fed the lookup (bounded, so a broken discovery fails, not hangs).
    let mut synced = false;
    for _attempt in 0..40 {
        let attempt = tokio::time::timeout(Duration::from_secs(2), async {
            tokio::join!(
                serve_and_sync(&endpoint_b, &ws_b),
                sync_now(&endpoint_a, endpoint_b.id(), &ws_a),
            )
        })
        .await;
        if let Ok((Ok(_stats_b), Ok(_stats_a))) = attempt {
            synced = true;
            break;
        }
    }
    assert!(synced, "endpoints never discovered each other via mDNS");

    assert_eq!(
        ws_b.with(|db, _engine| db.capture(&capture.id).unwrap().unwrap().title)
            .unwrap(),
        "lan note"
    );
    assert!(
        ws_a.with(|db, _engine| db
            .local_stamp(EntityKind::Task, &task.id.to_string())
            .unwrap()
            .is_some())
            .unwrap()
    );
}
