use super::*;

use crate::records::EngineConfigFfi;
use essencia_transport::lan_discovery::bind_endpoint_lan;

#[test]
fn generated_secret_derives_a_stable_id() {
    let secret = generate_endpoint_secret();
    assert_eq!(URL_SAFE_NO_PAD.decode(secret.as_bytes()).unwrap().len(), 32);
    let id = endpoint_id_from_secret(secret.clone()).unwrap();
    assert_eq!(endpoint_id_from_secret(secret).unwrap(), id);
    // 64-char hex EndpointId, stable across derivations.
    assert_eq!(id.len(), 64);
}

#[test]
fn endpoint_id_matches_secret_public_key() {
    let secret = SecretKey::from_bytes(&[7u8; 32]);
    let encoded = URL_SAFE_NO_PAD.encode(secret.to_bytes());
    assert_eq!(
        endpoint_id_from_secret(encoded).unwrap(),
        secret.public().to_string()
    );
}

/// Serializes tests that bind real mDNS endpoints: several daemons
/// on one host starve each other's discovery and flake timeouts.
static LAN_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

#[tokio::test]
async fn bound_endpoint_id_matches_derived_id() {
    let _lan_guard = LAN_LOCK.lock().await;
    // The pairing screen shows `endpoint_id_from_secret`; a session
    // binds with the same secret — the two ids must be identical.
    let secret_base64 = generate_endpoint_secret();
    let secret = parse_endpoint_secret(&secret_base64).unwrap();
    let device = essencia_core::ids::DeviceId::generate();
    let (endpoint, _disc) =
        essencia_transport::lan_discovery::bind_endpoint_lan(&device, Some(secret))
            .await
            .unwrap();
    assert_eq!(
        endpoint.id().to_string(),
        endpoint_id_from_secret(secret_base64).unwrap()
    );
}

#[test]
fn rejects_malformed_secrets_without_panicking() {
    assert!(endpoint_id_from_secret("!!!".into()).is_err());
    assert!(endpoint_id_from_secret(URL_SAFE_NO_PAD.encode([0u8; 8])).is_err());
    assert!(endpoint_id_from_secret(String::new()).is_err());
}

#[test]
fn engine_call_guard_converts_panics_to_clean_errors() {
    // A panic escaping into JNI aborts the process: the guard must
    // surface it as a CoreError instead (sync_peer/request_pairing
    // style), while honest errors pass through untouched.
    let ok = guard_engine_call(|| Ok::<u32, CoreError>(7));
    match ok {
        Ok(value) => assert_eq!(value, 7),
        Err(_) => panic!("healthy engine call must pass through"),
    }
    let panicked: Result<u32, CoreError> = guard_engine_call(|| panic!("native boom"));
    assert!(
        panicked.is_err(),
        "a panicking engine call must become an error"
    );
    let failed: Result<u32, CoreError> = guard_engine_call(|| Err(failure("honest failure")));
    assert!(failed.is_err());
}

#[test]
fn driver_stt_threads_use_prefill_cores_not_decode_threads() {
    // Regression: the driver bridge passed text_threads (decode,
    // e.g. 2) to whisper STT; it must use
    // max(text_threads_batch, text_threads) like CombinedBackend.
    let mut request = ProcessCaptureRequestFfi {
        capture_id: String::new(),
        blob_dir: String::new(),
        text_model_path: String::new(),
        text_threads: 2,
        text_threads_batch: 4,
        speech_model_path: String::new(),
        vision_projector_path: String::new(),
        engine_config: EngineConfigFfi::default(),
        precomputed_transcript: None,
    };
    assert_eq!(driver_stt_threads(&request), 4);
    request.text_threads = 4;
    request.text_threads_batch = 0;
    assert_eq!(driver_stt_threads(&request), 4);
    request.text_threads = 0;
    assert_eq!(driver_stt_threads(&request), 0);
}

fn pair_handles() -> (
    Arc<CoreHandle>,
    Arc<CoreHandle>,
    String,
    String,
    essencia_core::ids::DeviceId,
) {
    use essencia_core::crypto::VaultKey;
    let vault = VaultKey::generate().to_base64();
    let device_a = essencia_core::ids::DeviceId::generate();
    let device_b = essencia_core::ids::DeviceId::generate();
    let core_a = CoreHandle::open_in_memory(device_a.to_string(), vault.clone()).unwrap();
    let core_b = CoreHandle::open_in_memory(device_b.to_string(), vault).unwrap();
    let secret_a = generate_endpoint_secret();
    let secret_b = generate_endpoint_secret();
    let node_a = endpoint_id_from_secret(secret_a.clone()).unwrap();
    let node_b = endpoint_id_from_secret(secret_b.clone()).unwrap();
    core_a
        .upsert_paired_device(
            device_b.to_string(),
            "B".into(),
            URL_SAFE_NO_PAD.encode([3u8; 32]),
            Some(node_b.clone()),
            None,
        )
        .unwrap();
    core_b
        .upsert_paired_device(
            device_a.to_string(),
            "A".into(),
            URL_SAFE_NO_PAD.encode([4u8; 32]),
            Some(node_a),
            None,
        )
        .unwrap();
    (core_a, core_b, secret_a, secret_b, device_b)
}

fn unique_dir(tag: &str) -> std::path::PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "essencia-bridge-test-{tag}-{}-{nanos}",
        std::process::id()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

#[tokio::test]
async fn two_handles_converge_and_exchange_blob() {
    let _lan_guard = LAN_LOCK.lock().await;
    let (core_a, core_b, secret_a, secret_b, _device_b) = pair_handles();
    let node_b = endpoint_id_from_secret(secret_b.clone()).unwrap();
    let saved = core_a
        .save_note("phone note".into(), "body".into(), None)
        .unwrap();

    // A offers one blob file; B wants it (serving side runs the
    // plain transport session on B's workspace).
    let blob: Vec<u8> = (0u32..80_000).map(|i| (i % 251) as u8).collect();
    let hash = essencia_core::crypto::content_hash(&blob);
    let dir_a = unique_dir("a");
    std::fs::write(dir_a.join(&hash), &blob).unwrap();

    let ws_b = core_b.workspace();
    let secret_b_key = parse_endpoint_secret(&secret_b).unwrap();
    let device_b = ws_b.with(|_db, engine| engine.device().clone()).unwrap();
    // Endpoint owned by the test (not the serve task): dropping it
    // mid-session would reset the dial side's streams.
    let (endpoint_b, _disc_b) = bind_endpoint_lan(&device_b, Some(secret_b_key))
        .await
        .unwrap();
    let hash_b_side = hash.clone();
    let serve = tokio::spawn(async move {
        let endpoint = endpoint_b.clone();
        let incoming = endpoint.accept().await.expect("incoming");
        let conn = incoming.accept().unwrap().await.unwrap();
        essencia_transport::iroh_transport::run_session_with_blobs(
            conn,
            &ws_b,
            BlobExchange {
                offer: vec![],
                wanted: vec![hash_b_side],
                blob_dir: None,
            },
        )
        .await
        .unwrap()
    });

    let handle_a = new_transport_handle(core_a, secret_a).unwrap();
    let dir_a_str = dir_a.to_string_lossy().into_owned();
    let outcome = tokio::task::spawn_blocking(move || handle_a.sync_peer(node_b, dir_a_str))
        .await
        .unwrap()
        .unwrap();
    let (serve_stats, received) = tokio::time::timeout(std::time::Duration::from_secs(30), serve)
        .await
        .unwrap()
        .unwrap();

    assert!(!outcome.cancelled);
    assert_eq!(outcome.blobs_sent, 1);
    assert_eq!(serve_stats.blobs_received, 1);
    // The capture synced, and B received the blob bytes intact
    // (the serving side returns them to its caller; the dialing
    // bridge persists its own received blobs to its blob dir).
    let title = core_b.get_capture(saved.id.clone()).unwrap().unwrap().title;
    assert_eq!(title, "phone note");
    assert_eq!(received, vec![(hash.clone(), blob.clone())]);
}

#[test]
fn allow_relay_reads_synced_prefs_and_restart_is_noop_when_stopped() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    // Factory default is LAN-only.
    assert!(!handle.allow_relay());
    // Restart with no listener running is a no-op, not an error.
    handle
        .restart_lan_listener_if_running("/tmp".into())
        .unwrap();
    // Flipping the synced prefs is picked up on the next read
    // (every bind reads fresh; the restart path rebinds).
    core_a.set_sync_prefs(true, true, true).unwrap();
    assert!(handle.allow_relay());
    core_a.set_sync_prefs(true, true, false).unwrap();
    assert!(!handle.allow_relay());
}

#[tokio::test]
async fn lan_listener_receives_inbound_sync_and_stops_cleanly() {
    let _lan_guard = LAN_LOCK.lock().await;
    let (core_a, core_b, secret_a, secret_b, _device_b) = pair_handles();
    let node_b = endpoint_id_from_secret(secret_b.clone()).unwrap();

    let blob: Vec<u8> = (0u32..5_000).map(|i| (i % 251) as u8).collect();
    let hash = essencia_core::crypto::content_hash(&blob);
    let dir_a = unique_dir("listener-a");
    std::fs::write(dir_a.join(&hash), &blob).unwrap();
    let dir_b = unique_dir("listener-b");

    // A saves a screenshot capture referencing the blob, so B's
    // dynamic post-batch exchange wants it in the same session.
    let ws_a = core_a.workspace();
    let saved_id = ws_a
        .with(|db, engine| {
            let mut capture = essencia_core::domain::Capture::screenshot(
                "listener shot",
                hash.clone(),
                essencia_core::domain::SyncStamp::legacy(),
            );
            engine.save_capture(db, &mut capture).unwrap();
            capture.id.clone()
        })
        .unwrap();

    let handle_b = new_transport_handle(core_b.clone(), secret_b).unwrap();
    assert_eq!(handle_b.inbound_revision(), 0);
    // start/stop block on the runtime — off-runtime threads only
    // (the shell calls them from its IO executor).
    let start_dir = dir_b.to_string_lossy().into_owned();
    tokio::task::spawn_blocking({
        let handle_b = Arc::clone(&handle_b);
        move || handle_b.start_lan_listener(start_dir).unwrap()
    })
    .await
    .unwrap();
    // Idempotent second start.
    let start_dir = dir_b.to_string_lossy().into_owned();
    tokio::task::spawn_blocking({
        let handle_b = Arc::clone(&handle_b);
        move || handle_b.start_lan_listener(start_dir).unwrap()
    })
    .await
    .unwrap();

    let handle_a = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let dir_a_str = dir_a.to_string_lossy().into_owned();
    let outcome = tokio::task::spawn_blocking(move || handle_a.sync_peer(node_b, dir_a_str))
        .await
        .unwrap()
        .unwrap();
    assert!(!outcome.cancelled);
    assert_eq!(outcome.blobs_sent, 1);

    // The listener applies the capture, persists the verified
    // blob into B's blob dir, and bumps inbound_revision.
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(15);
    while handle_b.inbound_revision() == 0 && std::time::Instant::now() < deadline {
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    assert!(handle_b.inbound_revision() > 0);
    let stored = core_b.get_capture(saved_id.to_string()).unwrap().unwrap();
    assert_eq!(stored.title, "listener shot");
    assert_eq!(std::fs::read(dir_b.join(&hash)).unwrap(), blob);

    // Clean stop: cancel + endpoint close + discovery drop inside
    // the task; a second stop is a no-op and restart works.
    tokio::task::spawn_blocking({
        let handle_b = Arc::clone(&handle_b);
        move || handle_b.stop_lan_listener().unwrap()
    })
    .await
    .unwrap();
    tokio::task::spawn_blocking({
        let handle_b = Arc::clone(&handle_b);
        move || {
            handle_b.stop_lan_listener().unwrap();
            handle_b
                .start_lan_listener(
                    std::env::temp_dir()
                        .join(format!("essencia-listener-restart-{}", std::process::id()))
                        .to_string_lossy()
                        .into_owned(),
                )
                .unwrap()
        }
    })
    .await
    .unwrap();
    tokio::task::spawn_blocking({
        let handle_b = Arc::clone(&handle_b);
        move || handle_b.stop_lan_listener().unwrap()
    })
    .await
    .unwrap();
    // Dropping a handle drops its runtime, which must not happen
    // inside an async context (see the blocking calls above).
    std::mem::forget(handle_b);
}

#[test]
fn process_and_apply_without_engine_uses_deterministic_fallback() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let saved = core_a
        .save_note(
            "Remind me to buy coffee tomorrow 14:00".into(),
            "Remind me to buy coffee tomorrow 14:00".into(),
            None,
        )
        .unwrap();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let dir = unique_dir("process");
    let outcome = handle
        .process_and_apply_capture(ProcessCaptureRequestFfi {
            capture_id: saved.id.clone(),
            blob_dir: dir.to_string_lossy().into_owned(),
            text_model_path: String::new(),
            text_threads: 0,
            text_threads_batch: 0,
            speech_model_path: String::new(),
            vision_projector_path: String::new(),
            engine_config: EngineConfigFfi::default(),
            precomputed_transcript: None,
        })
        .unwrap();
    assert_eq!(outcome.mode, "text");
    assert_eq!(outcome.ai_status, "fallback");
    assert_eq!(outcome.tasks_created, 1);
    assert_eq!(outcome.title, "Buy coffee");

    let stored = core_a.get_capture(saved.id.clone()).unwrap().unwrap();
    assert_eq!(stored.title, "Buy coffee");
    assert_eq!(stored.summary, "Buy coffee");
    assert_eq!(stored.ai_status, "fallback");
    let tasks = core_a.list_tasks(10).unwrap();
    assert_eq!(tasks.len(), 1);
    assert_eq!(tasks[0].title, "Buy coffee");
    assert!(tasks[0].due_label.starts_with("Tomorrow"));
}

#[test]
fn process_resolves_synced_audio_asset_from_blob_dir() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let local_dir = unique_dir("voice-local");
    let blob_dir = unique_dir("voice-blobs");
    let audio_path = local_dir.join("voice.wav");
    std::fs::write(&audio_path, b"RIFF-fake-wav-bytes").unwrap();
    let saved = core_a
        .save_voice_note(
            "Voice memo".into(),
            audio_path.to_string_lossy().into_owned(),
            1200,
            blob_dir.to_string_lossy().into_owned(),
        )
        .unwrap();
    assert!(saved.audio_asset.is_some());
    // The synced blob is present, while the local recording path is gone.
    std::fs::remove_file(&audio_path).unwrap();

    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let outcome = handle
        .process_and_apply_capture(ProcessCaptureRequestFfi {
            capture_id: saved.id.clone(),
            blob_dir: blob_dir.to_string_lossy().into_owned(),
            text_model_path: String::new(),
            text_threads: 0,
            text_threads_batch: 0,
            speech_model_path: String::new(),
            vision_projector_path: String::new(),
            engine_config: EngineConfigFfi::default(),
            precomputed_transcript: None,
        })
        .unwrap();
    assert_eq!(outcome.mode, "voice");
    assert_eq!(outcome.title, "Voice memo (no speech detected)");
}

#[test]
fn process_and_apply_capture_dedupes_existing_tasks_on_reprocess() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let saved = core_a
        .save_note(
            "Remind me to buy coffee tomorrow 14:00".into(),
            "Remind me to buy coffee tomorrow 14:00".into(),
            None,
        )
        .unwrap();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let dir = unique_dir("process-dedupe");
    let request = || ProcessCaptureRequestFfi {
        capture_id: saved.id.clone(),
        blob_dir: dir.to_string_lossy().into_owned(),
        text_model_path: String::new(),
        text_threads: 0,
        text_threads_batch: 0,
        speech_model_path: String::new(),
        vision_projector_path: String::new(),
        engine_config: EngineConfigFfi::default(),
        precomputed_transcript: None,
    };

    let first = handle.process_and_apply_capture(request()).unwrap();
    assert_eq!(first.tasks_created, 1);
    let existing = core_a.list_tasks(10).unwrap();
    assert_eq!(existing.len(), 1);
    assert_eq!(existing[0].title, "Buy coffee");

    // Simulate a user edit + completion; re-processing must preserve it.
    let mut edited = existing[0].clone();
    edited.title = "  BUY COFFEE  ".into();
    edited.status = "completed".into();
    core_a.save_task(edited).unwrap();

    let second = handle.process_and_apply_capture(request()).unwrap();
    assert_eq!(second.tasks_created, 0);
    let tasks = core_a.list_tasks(10).unwrap();
    assert_eq!(tasks.len(), 1);
    assert_eq!(tasks[0].title, "  BUY COFFEE  ");
    assert_eq!(tasks[0].status, "completed");
}

/// Fake backend answering the Stage 1 vision gate with the
/// lockscreen discard verdict (same JSON the pipeline tests use),
/// so transport-level tests can drive a real discard decision
/// without linking an engine.
struct LockscreenBackend;

impl essencia_inference::InferenceBackend for LockscreenBackend {
    fn extract(
        &mut self,
        request: &essencia_inference::ExtractionRequest,
    ) -> Result<String, essencia_inference::InferenceError> {
        if request.image_path.is_some() {
            return Ok(
                r#"{"screen_type":"lockscreen","discard_reason":"Phone lockscreen","ocr_text":"12:30","scene":"A phone lock screen with the time."}"#
                    .to_owned(),
            );
        }
        Ok(
            r#"{"title":"Phone lockscreen","summary":"A phone lock screen with the time.","tags":[],"extracted_tasks":[]}"#
                .to_owned(),
        )
    }

    fn transcribe(
        &mut self,
        _wav_path: &str,
        _initial_prompt: Option<&str>,
    ) -> Result<String, essencia_inference::InferenceError> {
        Err(essencia_inference::InferenceError::Unavailable(
            "no speech engine in test".to_owned(),
        ))
    }
}

/// Screenshot capture with its blob file present in `blob_dir`;
/// returns `(capture id, blob hash)`.
fn screenshot_capture_with_blob(core: &CoreHandle, blob_dir: &Path) -> (String, String) {
    let blob: Vec<u8> = b"test-screenshot-bytes".to_vec();
    let hash = essencia_core::crypto::content_hash(&blob);
    std::fs::write(blob_dir.join(&hash), &blob).unwrap();
    let id = core
        .workspace()
        .with(|db, engine| {
            let mut capture = essencia_core::domain::Capture::screenshot(
                "Lock screen",
                hash.clone(),
                essencia_core::domain::SyncStamp::legacy(),
            );
            engine.save_capture(db, &mut capture).unwrap();
            capture.id.to_string()
        })
        .unwrap();
    (id, hash)
}

fn screenshot_request(
    capture_id: String,
    blob_dir: String,
    auto_discard: bool,
) -> ProcessCaptureRequestFfi {
    ProcessCaptureRequestFfi {
        capture_id,
        blob_dir,
        text_model_path: String::new(),
        text_threads: 0,
        text_threads_batch: 0,
        speech_model_path: String::new(),
        vision_projector_path: String::new(),
        engine_config: EngineConfigFfi {
            auto_discard_screenshots: auto_discard,
            ..EngineConfigFfi::default()
        },
        precomputed_transcript: None,
    }
}

#[test]
fn auto_discard_off_keeps_screenshot_image_attached() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let dir = unique_dir("discard-off");
    let (capture_id, hash) = screenshot_capture_with_blob(&core_a, &dir);
    let outcome = handle
        .process_and_apply_inner(
            screenshot_request(
                capture_id.clone(),
                dir.to_string_lossy().into_owned(),
                false,
            ),
            Box::new(LockscreenBackend),
            &|| false,
        )
        .unwrap();
    // The setting suppresses the pipeline's discard decision.
    assert!(!outcome.ai_discarded_image);
    assert_eq!(outcome.discarded_image_hash, None);
    assert!(dir.join(&hash).is_file());
    let stored = core_a.get_capture(capture_id).unwrap().unwrap();
    assert_eq!(stored.image_asset.as_deref(), Some(hash.as_str()));
    assert!(!stored.ai_discarded_image);
}

#[test]
fn auto_discard_hides_image_without_deleting_blob_and_returns_hash() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let dir = unique_dir("discard-on");
    let (capture_id, hash) = screenshot_capture_with_blob(&core_a, &dir);
    let outcome = handle
        .process_and_apply_inner(
            screenshot_request(capture_id.clone(), dir.to_string_lossy().into_owned(), true),
            Box::new(LockscreenBackend),
            &|| false,
        )
        .unwrap();
    assert!(outcome.ai_discarded_image);
    assert_eq!(outcome.discarded_image_hash.as_deref(), Some(hash.as_str()));
    // Non-destructive: the blob file itself stays on disk for the
    // shell's one-tap restore.
    assert!(dir.join(&hash).is_file());
    let stored = core_a.get_capture(capture_id).unwrap().unwrap();
    assert_eq!(stored.image_asset, None);
    assert!(stored.ai_discarded_image);
}

/// Inspector Stop: a run whose cancel landed mid-flight commits nothing —
/// no user-field save, no AI enrichment, no extracted tasks — and the
/// capture keeps exactly the row it had when processing started.
#[test]
fn cancelled_run_commits_nothing() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let saved = core_a
        .save_note(
            "Remind me to buy coffee tomorrow 14:00".into(),
            "Remind me to buy coffee tomorrow 14:00".into(),
            None,
        )
        .unwrap();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let dir = unique_dir("process-cancelled");
    let request = ProcessCaptureRequestFfi {
        capture_id: saved.id.clone(),
        blob_dir: dir.to_string_lossy().into_owned(),
        text_model_path: String::new(),
        text_threads: 0,
        text_threads_batch: 0,
        speech_model_path: String::new(),
        vision_projector_path: String::new(),
        engine_config: EngineConfigFfi::default(),
        precomputed_transcript: None,
    };

    let err = handle
        .process_and_apply_inner(request, Box::new(LockscreenBackend), &|| true)
        .unwrap_err();
    assert!(
        err.to_string().contains("cancelled"),
        "honest cancel error, got: {err}"
    );

    let stored = core_a.get_capture(saved.id.clone()).unwrap().unwrap();
    assert_eq!(stored.ai_status, "idle");
    assert_eq!(stored.title, "Remind me to buy coffee tomorrow 14:00");
    assert!(core_a.list_tasks(10).unwrap().is_empty());
}

/// Soft-trash guard: a capture trashed (`trashed_at` set, `stamp.deleted`
/// still false) before commit is rejected cleanly without writing user
/// fields, AI fields, or extracted tasks.
#[test]
fn process_and_apply_skips_soft_trashed_capture() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let saved = core_a
        .save_note(
            "Remind me to buy coffee tomorrow 14:00".into(),
            "Remind me to buy coffee tomorrow 14:00".into(),
            None,
        )
        .unwrap();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let entity = essencia_core::EntityId::parse(&saved.id).unwrap();
    handle
        .workspace
        .with(|db, engine| -> Result<(), CoreError> {
            let mut cap = db.capture(&entity)?.unwrap();
            engine.trash_capture(db, &mut cap)?;
            Ok(())
        })
        .unwrap()
        .unwrap();

    let dir = unique_dir("process-soft-trashed");
    let request = ProcessCaptureRequestFfi {
        capture_id: saved.id.clone(),
        blob_dir: dir.to_string_lossy().into_owned(),
        text_model_path: String::new(),
        text_threads: 0,
        text_threads_batch: 0,
        speech_model_path: String::new(),
        vision_projector_path: String::new(),
        engine_config: EngineConfigFfi::default(),
        precomputed_transcript: None,
    };

    let err = handle
        .process_and_apply_inner(request, Box::new(LockscreenBackend), &|| false)
        .unwrap_err();
    assert!(
        err.to_string().contains("capture not found"),
        "expected capture not found for soft-trashed row, got: {err}"
    );

    let stored = handle
        .workspace
        .with(|db, _engine| db.capture_raw(&entity))
        .unwrap()
        .unwrap()
        .unwrap();
    assert!(!stored.stamp.deleted);
    assert!(stored.trashed_at.is_some());
    assert_eq!(stored.ai_status, "idle");
    assert_eq!(stored.title, "Remind me to buy coffee tomorrow 14:00");
    assert!(core_a.list_tasks(10).unwrap().is_empty());
}

#[test]
fn benchmark_without_model_passes_nothing() {
    let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
    let outcome = handle.benchmark_text_model(String::new()).unwrap();
    assert!(outcome.backend.is_empty());
    assert_eq!(outcome.threads, 0);
    assert_eq!(outcome.threads_batch, 0);
    assert!(!outcome.summary.is_empty());
}

#[tokio::test]
async fn request_pairing_accepted_by_serving_peer() {
    let _lan_guard = LAN_LOCK.lock().await;
    use essencia_core::crypto::VaultKey;
    let vault = VaultKey::generate();
    let vault_b64 = vault.to_base64();
    let device_a = essencia_core::ids::DeviceId::generate();
    let device_b = essencia_core::ids::DeviceId::generate();
    let core_a = CoreHandle::open_in_memory(device_a.to_string(), vault_b64.clone()).unwrap();
    let core_b = CoreHandle::open_in_memory(device_b.to_string(), vault_b64).unwrap();
    let secret_a = generate_endpoint_secret();
    let secret_b = generate_endpoint_secret();
    let node_a = endpoint_id_from_secret(secret_a.clone()).unwrap();
    let node_b = endpoint_id_from_secret(secret_b.clone()).unwrap();

    let ws_b = core_b.workspace();
    let device_b_engine = ws_b.with(|_db, engine| engine.device().clone()).unwrap();
    let (endpoint_b, _disc_b) = bind_endpoint_lan(
        &device_b_engine,
        Some(parse_endpoint_secret(&secret_b).unwrap()),
    )
    .await
    .unwrap();
    let serve = tokio::spawn(async move {
        let expected_node = node_a.clone();
        essencia_transport::iroh_transport::serve_pair_request(
            &endpoint_b,
            &vault,
            |seen| async move {
                assert_eq!(seen.node_id, expected_node);
                assert_eq!(seen.label, "Essencia Mobile");
                true
            },
        )
        .await
    });

    let handle_a = new_transport_handle(core_a, secret_a).unwrap();
    let public = URL_SAFE_NO_PAD.encode([9u8; 32]);
    let outcome = tokio::task::spawn_blocking(move || {
        handle_a.request_pairing(node_b, "Essencia Mobile".to_string(), public)
    })
    .await
    .unwrap()
    .unwrap();
    assert!(outcome.accepted);
    let served = tokio::time::timeout(std::time::Duration::from_secs(30), serve)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(served.device_id, device_a);
}

#[tokio::test]
async fn cancel_against_idle_peer_returns_cancelled_outcome() {
    let _lan_guard = LAN_LOCK.lock().await;
    let (core_a, _core_b, secret_a, secret_b, device_b) = pair_handles();
    let node_b = endpoint_id_from_secret(secret_b.clone()).unwrap();
    let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();

    // Idle peer: bound endpoint that accepts the QUIC connection
    // and then never speaks session protocol. Endpoint owned by
    // the test so it cannot vanish when the idle task ends.
    let secret_b_key = parse_endpoint_secret(&secret_b).unwrap();
    let (endpoint_b, _disc_b) = bind_endpoint_lan(&device_b, Some(secret_b_key))
        .await
        .unwrap();
    let idle = tokio::spawn(async move {
        let incoming = endpoint_b.clone().accept().await.expect("incoming");
        let _conn = incoming.accept().unwrap().await.unwrap();
        tokio::time::sleep(std::time::Duration::from_secs(30)).await;
    });

    let dir = unique_dir("cancel");
    let dir_str = dir.to_string_lossy().into_owned();
    let handle2 = Arc::clone(&handle);
    let syncing = tokio::task::spawn_blocking(move || handle2.sync_peer(node_b, dir_str));
    // Wait until the session is actually in flight, then cancel.
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    while handle.status().unwrap().phase != "syncing" {
        assert!(
            std::time::Instant::now() < deadline,
            "session never entered syncing phase"
        );
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    handle.cancel().unwrap();

    let outcome = tokio::time::timeout(std::time::Duration::from_secs(15), syncing)
        .await
        .expect("cancelled sync must return promptly")
        .unwrap()
        .unwrap();
    assert!(outcome.cancelled);
    assert_eq!(handle.status().unwrap().phase, "cancelled");
    idle.abort();
    // Drop the multi-thread runtime off the async runtime (Tokio
    // forbids runtime drop inside an async context).
    tokio::task::spawn_blocking(move || handle.shutdown())
        .await
        .unwrap()
        .unwrap();
}

#[test]
fn persist_received_blob_commits_atomically_without_stray_temp() {
    let dir = unique_dir("blob-atomic");
    let hash = "a".repeat(64);
    persist_received_blob(&dir, &hash, b"blob-bytes").expect("persist blob");
    assert_eq!(std::fs::read(dir.join(&hash)).unwrap(), b"blob-bytes");
    // Re-persisting the same content address replaces it cleanly.
    persist_received_blob(&dir, &hash, b"blob-bytes-v2").expect("re-persist blob");
    assert_eq!(std::fs::read(dir.join(&hash)).unwrap(), b"blob-bytes-v2");
    let names: Vec<String> = std::fs::read_dir(&dir)
        .unwrap()
        .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    assert_eq!(names, vec![hash], "no stray .tmp may survive a commit");
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn persist_received_blob_rejects_invalid_hash_and_creates_nothing() {
    let dir = unique_dir("blob-invalid");
    for bad in ["../escape", "A".repeat(64).as_str(), "abc", ""] {
        assert!(
            persist_received_blob(&dir, bad, b"x").is_err(),
            "hash {bad:?} must be rejected"
        );
    }
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 0);
    let _ = std::fs::remove_dir_all(&dir);
}
