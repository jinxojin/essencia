//! Live mDNS discovery between two endpoints on this host (ADR-0004):
//! neither side is told the other's address — the browse task must feed
//! the lookup before dialing succeeds. Retries mirror a shell that
//! starts discovery at launch and syncs later. Gated behind the
//! `lan-discovery` feature. (The real phone↔desktop gate is separate.)

#![cfg(feature = "lan-discovery")]

use std::time::Duration;

use essencia_core::crypto::VaultKey;
use essencia_core::domain::{Capture, SyncStamp, Task, TaskStatus};
use essencia_core::engine::SyncEngine;
use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::store::Database;
use essencia_core::sync::EntityKind;
use essencia_transport::iroh_transport::{serve_and_sync, sync_now};
use essencia_transport::lan_discovery::bind_endpoint_lan;

#[tokio::test]
async fn two_endpoints_find_each_other_via_mdns() {
    let vault = VaultKey::generate();
    let mut db_a = Database::open_in_memory().unwrap();
    let mut db_b = Database::open_in_memory().unwrap();
    let device_a = DeviceId::generate();
    let device_b = DeviceId::generate();
    let mut engine_a = SyncEngine::load(&mut db_a, device_a.clone(), vault.clone()).unwrap();
    let mut engine_b = SyncEngine::load(&mut db_b, device_b.clone(), vault.clone()).unwrap();

    let (endpoint_a, _disc_a) = bind_endpoint_lan(&device_a).await.unwrap();
    let (endpoint_b, _disc_b) = bind_endpoint_lan(&device_b).await.unwrap();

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

    let mut capture = Capture::note("lan note", "found via mdns", SyncStamp::legacy());
    engine_a.save_capture(&mut db_a, &mut capture).unwrap();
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
    engine_b.save_task(&mut db_b, &mut task).unwrap();

    // Discovery is asynchronous: retry the dial until the browse task has
    // fed the lookup (bounded, so a broken discovery fails, not hangs).
    let mut synced = false;
    for _attempt in 0..40 {
        let attempt = tokio::time::timeout(Duration::from_secs(2), async {
            tokio::join!(
                serve_and_sync(&endpoint_b, &mut engine_b, &mut db_b),
                sync_now(&endpoint_a, endpoint_b.id(), &mut engine_a, &mut db_a),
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
        db_b.capture(&capture.id).unwrap().unwrap().title,
        "lan note"
    );
    assert!(
        db_a.local_stamp(EntityKind::Task, &task.id.to_string())
            .unwrap()
            .is_some()
    );
}
