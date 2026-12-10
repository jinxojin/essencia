//! Real QUIC blob exchange: each side offers one multi-chunk blob, wants
//! the peer's, and wants one hash nobody offers — all over one connection
//! alongside a normal capture sync (ADR-0003 blob phase). Gated behind
//! the `iroh` feature.

#![cfg(feature = "iroh")]

use essencia_core::crypto::{VaultKey, content_hash};
use essencia_core::domain::{Capture, SyncStamp};
use essencia_core::ids::DeviceId;
use essencia_core::store::Database;
use essencia_core::workspace::Workspace;
use essencia_transport::iroh_transport::{
    advertise, bind_endpoint_with, memory_lookup, run_session_with_blobs, sync_now_with_blobs,
};
use essencia_transport::{BlobExchange, BlobOffer};
use iroh::endpoint::Endpoint;

async fn serve_blobs(
    endpoint: &Endpoint,
    workspace: &Workspace,
    exchange: BlobExchange,
) -> (
    essencia_transport::iroh_transport::SessionStats,
    Vec<(String, Vec<u8>)>,
) {
    let incoming = endpoint.accept().await.expect("first session");
    let conn = incoming
        .accept()
        .expect("accepted")
        .await
        .expect("connected");
    run_session_with_blobs(conn, workspace, exchange)
        .await
        .unwrap()
}

#[tokio::test]
async fn two_endpoints_exchange_blobs_and_a_missing_one() {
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

    // Multi-chunk payloads (> BLOB_CHUNK_BYTES) in both directions.
    let blob_a: Vec<u8> = (0u32..150_000).map(|i| (i % 251) as u8).collect();
    let blob_b: Vec<u8> = (0u32..70_000).map(|i| (i % 241) as u8).collect();
    let hash_a = content_hash(&blob_a);
    let hash_b = content_hash(&blob_b);
    let missing = content_hash(b"nobody has this");

    // A capture referencing blob_a rides the same session as the blobs.
    let mut capture = Capture::note("photo", "screenshot attached", SyncStamp::legacy());
    capture.image_asset = Some(hash_a.clone());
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

    let exchange_a = BlobExchange {
        offer: vec![BlobOffer::memory(hash_a.clone(), blob_a.clone())],
        wanted: vec![hash_b.clone(), missing.clone()],
    };
    let exchange_b = BlobExchange {
        offer: vec![BlobOffer::memory(hash_b.clone(), blob_b.clone())],
        wanted: vec![hash_a.clone()],
    };

    let peer_b = endpoint_b.id();
    let ((stats_b, received_b), (stats_a, received_a)) =
        tokio::join!(serve_blobs(&endpoint_b, &ws_b, exchange_b), async {
            sync_now_with_blobs(&endpoint_a, peer_b, &ws_a, exchange_a)
                .await
                .unwrap()
        },);

    // Each side received exactly the peer's offered blob, bytes intact.
    assert_eq!(received_b, vec![(hash_a.clone(), blob_a.clone())]);
    assert_eq!(received_a, vec![(hash_b.clone(), blob_b.clone())]);

    // Stats: one sent each way, one received each way, A's missing want failed.
    assert_eq!(stats_a.blobs_sent, 1);
    assert_eq!(stats_b.blobs_sent, 1);
    assert_eq!(stats_a.blobs_received, 1);
    assert_eq!(stats_b.blobs_received, 1);
    assert_eq!(stats_a.blob_bytes_received, blob_b.len() as u64);
    assert_eq!(stats_b.blob_bytes_received, blob_a.len() as u64);
    assert_eq!(stats_a.blob_failed, 1, "missing hash counted once");
    assert_eq!(stats_b.blob_failed, 0);

    // The capture referencing blob_a synced in the same session.
    let synced = ws_b
        .with(|db, _engine| db.capture(&capture.id).unwrap().unwrap())
        .unwrap();
    assert_eq!(synced.image_asset.as_deref(), Some(hash_a.as_str()));
}
