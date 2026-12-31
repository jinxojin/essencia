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
        blob_dir: None,
    };
    let exchange_b = BlobExchange {
        offer: vec![BlobOffer::memory(hash_b.clone(), blob_b.clone())],
        wanted: vec![hash_a.clone()],
        blob_dir: None,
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

// — Dynamic post-batch media sync over real QUIC (SyncPrefs) —

fn unique_blob_dir(tag: &str) -> std::path::PathBuf {
    static NEXT_ID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let seq = NEXT_ID.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "essencia-postbatch-test-{tag}-{}-{nanos}-{seq}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

struct Pair {
    ws_a: std::sync::Arc<Workspace>,
    ws_b: std::sync::Arc<Workspace>,
    endpoint_a: Endpoint,
    endpoint_b: Endpoint,
    dir_a: std::path::PathBuf,
    dir_b: std::path::PathBuf,
    vault: VaultKey,
}

async fn pair_setup() -> Pair {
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
    Pair {
        ws_a,
        ws_b,
        endpoint_a,
        endpoint_b,
        dir_a: unique_blob_dir("a"),
        dir_b: unique_blob_dir("b"),
        vault,
    }
}

/// One dynamic (blob-dir) session: B serves, A dials. Returns the
/// blobs each side received.
async fn dynamic_session(pair: &Pair) -> Vec<String> {
    let ws_b = std::sync::Arc::clone(&pair.ws_b);
    let endpoint_b = pair.endpoint_b.clone();
    let exchange_b = BlobExchange::dynamic(pair.dir_b.clone());
    let serve = tokio::spawn(async move { serve_blobs(&endpoint_b, &ws_b, exchange_b).await });
    let peer_b = pair.endpoint_b.id();
    let exchange_a = BlobExchange::dynamic(pair.dir_a.clone());
    let ws_a = std::sync::Arc::clone(&pair.ws_a);
    let endpoint_a = pair.endpoint_a.clone();
    let dial = tokio::spawn(async move {
        sync_now_with_blobs(&endpoint_a, peer_b, &ws_a, exchange_a)
            .await
            .unwrap()
    });
    let ((_, received_b), (_, received_a)) = tokio::join!(
        async {
            tokio::time::timeout(std::time::Duration::from_secs(30), serve)
                .await
                .unwrap()
                .unwrap()
        },
        async {
            tokio::time::timeout(std::time::Duration::from_secs(30), dial)
                .await
                .unwrap()
                .unwrap()
        },
    );
    // Persist received blobs like a real shell (mobile bridge /
    // desktop) does, so the next session's dynamic want list sees
    // them as present locally.
    for (hash, bytes) in &received_b {
        std::fs::write(pair.dir_b.join(hash), bytes).unwrap();
    }
    for (hash, bytes) in &received_a {
        std::fs::write(pair.dir_a.join(hash), bytes).unwrap();
    }
    let mut hashes: Vec<String> = received_b.iter().map(|(h, _)| h.clone()).collect();
    hashes.sort();
    hashes
}

fn set_prefs(pair: &Pair, side_a: bool, sync_images: bool, sync_audio: bool) {
    let ws = if side_a { &pair.ws_a } else { &pair.ws_b };
    ws.with(|db, engine| {
        let mut prefs = db.sync_prefs().unwrap();
        prefs.sync_images = sync_images;
        prefs.sync_audio = sync_audio;
        engine.save_sync_prefs(db, &mut prefs).unwrap();
    })
    .unwrap();
}

#[tokio::test]
async fn newly_synced_media_arrives_in_the_same_session() {
    let pair = pair_setup().await;
    let image_bytes = vec![7u8; 80_000];
    let audio_bytes = vec![9u8; 40_000];
    let image_hash = content_hash(&image_bytes);
    let audio_hash = content_hash(&audio_bytes);
    std::fs::write(pair.dir_a.join(&image_hash), &image_bytes).unwrap();
    std::fs::write(pair.dir_a.join(&audio_hash), &audio_bytes).unwrap();

    let mut shot = Capture::screenshot("shot", image_hash.clone(), SyncStamp::legacy());
    let mut voice = Capture::voice("memo", "/local/memo.wav", SyncStamp::legacy());
    voice.audio_asset = Some(audio_hash.clone());
    let (shot_id, voice_id) = (shot.id.clone(), voice.id.clone());
    pair.ws_a
        .with(|db, engine| {
            engine.save_capture(db, &mut shot).unwrap();
            engine.save_capture(db, &mut voice).unwrap();
        })
        .unwrap();

    // No precomputed wants: the post-batch recomputation must find
    // both newly synced captures' blobs in this single session.
    let mut received = dynamic_session(&pair).await;
    let mut expected = vec![image_hash.clone(), audio_hash.clone()];
    expected.sort();
    assert_eq!(received, expected);
    received.clear();

    // B now holds the captures (metadata synced with the blobs).
    let (shot_b, voice_b) = pair
        .ws_b
        .with(|db, _engine| {
            (
                db.capture(&shot_id).unwrap().unwrap(),
                db.capture(&voice_id).unwrap().unwrap(),
            )
        })
        .unwrap();
    assert_eq!(shot_b.image_asset.as_deref(), Some(image_hash.as_str()));
    assert_eq!(voice_b.audio_asset.as_deref(), Some(audio_hash.as_str()));

    let _ = std::fs::remove_dir_all(&pair.dir_a);
    let _ = std::fs::remove_dir_all(&pair.dir_b);
    let _ = pair.vault.clone();
}

#[tokio::test]
async fn prefs_off_skips_blobs_and_flip_back_backfills() {
    let pair = pair_setup().await;
    let image_bytes = b"image-bytes".to_vec();
    let audio_bytes = b"audio-bytes".to_vec();
    let image_hash = content_hash(&image_bytes);
    let audio_hash = content_hash(&audio_bytes);
    std::fs::write(pair.dir_a.join(&image_hash), &image_bytes).unwrap();
    std::fs::write(pair.dir_a.join(&audio_hash), &audio_bytes).unwrap();

    let mut shot = Capture::screenshot("shot", image_hash.clone(), SyncStamp::legacy());
    let mut voice = Capture::voice("memo", "/local/memo.wav", SyncStamp::legacy());
    voice.audio_asset = Some(audio_hash.clone());
    let (shot_id, voice_id) = (shot.id.clone(), voice.id.clone());
    pair.ws_a
        .with(|db, engine| {
            engine.save_capture(db, &mut shot).unwrap();
            engine.save_capture(db, &mut voice).unwrap();
        })
        .unwrap();

    // Phase 1: images off (audio on). Metadata + prefs sync, the
    // audio blob follows in the same session, the image is skipped.
    set_prefs(&pair, true, false, true);
    let received = dynamic_session(&pair).await;
    assert_eq!(received, vec![audio_hash.clone()]);
    let (prefs_b, shot_present) = pair
        .ws_b
        .with(|db, _engine| {
            (
                db.sync_prefs().unwrap(),
                db.capture(&shot_id).unwrap().is_some(),
            )
        })
        .unwrap();
    assert!(shot_present, "metadata syncs even with images off");
    assert!(!prefs_b.sync_images && prefs_b.sync_audio);

    // A second voice memo appears while audio is about to flip off.
    let audio2_bytes = b"audio-two".to_vec();
    let audio2_hash = content_hash(&audio2_bytes);
    std::fs::write(pair.dir_a.join(&audio2_hash), &audio2_bytes).unwrap();
    let mut voice2 = Capture::voice("memo2", "/local/memo2.wav", SyncStamp::legacy());
    voice2.audio_asset = Some(audio2_hash.clone());
    let voice2_id = voice2.id.clone();
    pair.ws_a
        .with(|db, engine| engine.save_capture(db, &mut voice2).unwrap())
        .unwrap();

    // Phase 2: images back on, audio off. The skipped image
    // backfills now; the new voice memo's blob is skipped.
    set_prefs(&pair, true, true, false);
    let received = dynamic_session(&pair).await;
    assert_eq!(received, vec![image_hash.clone()]);
    let (prefs_b2, voice2_present) = pair
        .ws_b
        .with(|db, _engine| {
            (
                db.sync_prefs().unwrap(),
                db.capture(&voice2_id).unwrap().is_some(),
            )
        })
        .unwrap();
    assert!(voice2_present, "metadata syncs even with audio off");
    assert!(prefs_b2.sync_images && !prefs_b2.sync_audio);
    let _ = voice_id.clone();

    // Phase 3: audio back on — the skipped voice blob backfills.
    set_prefs(&pair, true, true, true);
    let received = dynamic_session(&pair).await;
    assert_eq!(received, vec![audio2_hash.clone()]);

    let _ = std::fs::remove_dir_all(&pair.dir_a);
    let _ = std::fs::remove_dir_all(&pair.dir_b);
}
