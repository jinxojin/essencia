//! Transport domain: endpoint-secret helpers, the blocking
//! `TransportHandle` session networking façade, and pairing.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use essencia_core::ffi::{CoreError, CoreHandle};
use essencia_core::ids::DeviceId;
use essencia_core::workspace::Workspace;
use essencia_transport::BlobExchange;
use essencia_transport::iroh_transport::{
    CancelToken, IrohError, SessionControl, SessionStats, send_pair_request, serve_loop_with_blobs,
    sync_now_with_blobs_controlled,
};
use essencia_transport::lan_discovery::bind_endpoint_lan_with_relay;
use essencia_transport::pairing::PairRequestPayload;
use iroh::SecretKey;
use tokio::runtime::Runtime;

use crate::failure;
use crate::inference::{make_backend, warm_engine_paths};
// Aliased: the iroh session `CancelToken` above is a different concept
// (network session stop) from this engine-work cancel viewpoint.
use crate::records::{
    BenchOutcomeFfi, PairRequestOutcomeFfi, ProcessCaptureRequestFfi, ProcessOutcomeFfi,
    SyncOutcomeFfi, SyncStatusFfi,
};
use crate::whisper_dlopen::whisper_facade_unload;
use essencia_inference::cancel::CancelToken as EngineCancel;

/// Generates a new endpoint secret (32 random bytes, URL-safe base64).
///
/// First launch only: the shell persists the result Keystore-wrapped
/// alongside the device secret (ADR-0006 §5) — never in the database,
/// logs, or backups. It fixes this device's iroh `EndpointId` (the
/// pairing `node_id`) across rebinds and restarts.
#[uniffi::export]
pub fn generate_endpoint_secret() -> String {
    URL_SAFE_NO_PAD.encode(SecretKey::generate().to_bytes())
}

/// Derives the `EndpointId` (pairing `node_id` string) for a persisted
/// endpoint secret, without binding an endpoint — the pairing screen
/// needs our stable node id before any session starts.
#[uniffi::export]
pub fn endpoint_id_from_secret(secret_base64: String) -> Result<String, CoreError> {
    Ok(parse_endpoint_secret(&secret_base64)?.public().to_string())
}

fn parse_endpoint_secret(secret_base64: &str) -> Result<SecretKey, CoreError> {
    let bytes = URL_SAFE_NO_PAD
        .decode(secret_base64.as_bytes())
        .map_err(|_| failure("endpoint secret is not valid base64"))?;
    let bytes: [u8; 32] = bytes
        .try_into()
        .map_err(|_| failure("endpoint secret must be 32 bytes"))?;
    Ok(SecretKey::from_bytes(&bytes))
}

fn outcome_from(stats: SessionStats, cancelled: bool) -> SyncOutcomeFfi {
    SyncOutcomeFfi {
        applied: stats.applied as i64,
        duplicate: stats.duplicate as i64,
        stale: stats.stale as i64,
        failed: stats.failed as i64,
        batches_sent: stats.batches_sent as i64,
        events_sent: stats.events_sent as i64,
        blobs_sent: stats.blobs_sent as i64,
        blobs_received: stats.blobs_received as i64,
        blob_bytes_received: stats.blob_bytes_received,
        blob_failed: stats.blob_failed as i64,
        cancelled,
    }
}

/// Persists one hash-verified received blob atomically: bytes land
/// in a unique temp file in the same directory, are flushed to
/// storage (`sync_all`), then renamed over `dir/<hash>` — a crash
/// or kill mid-write can never leave a truncated file under the
/// content address. The temp file is removed on every failure.
/// `hash` must be a canonical blob hash (64 lowercase hex); anything
/// else is rejected before it is joined onto `dir`.
fn persist_received_blob(dir: &Path, hash: &str, bytes: &[u8]) -> std::io::Result<()> {
    use std::io::Write as _;

    if !essencia_core::crypto::is_valid_blob_hash(hash) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "invalid blob hash",
        ));
    }
    std::fs::create_dir_all(dir)?;
    // Unique temp name (pid + sequence, `create_new`): concurrent
    // sessions persisting the same hash never share a temp file.
    static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);
    let mut temp = None;
    for _ in 0..16 {
        let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let candidate = dir.join(format!(".{hash}.{}.{seq}.tmp", std::process::id()));
        match std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&candidate)
        {
            Ok(file) => {
                temp = Some((candidate, file));
                break;
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(err) => return Err(err),
        }
    }
    let Some((temp_path, mut file)) = temp else {
        return Err(std::io::Error::new(
            std::io::ErrorKind::AlreadyExists,
            "could not allocate a unique blob temp file",
        ));
    };
    let commit = file
        .write_all(bytes)
        .and_then(|()| file.sync_all())
        .and_then(|()| {
            drop(file);
            std::fs::rename(&temp_path, dir.join(hash))
        });
    if let Err(err) = commit {
        let _ = std::fs::remove_file(&temp_path);
        return Err(err);
    }
    Ok(())
}

/// Persists every received blob via [`persist_received_blob`],
/// stopping at the first failure (already-persisted blobs are
/// content-addressed, so a partial batch is safe to retry).
fn persist_received_blobs(dir: &Path, received: &[(String, Vec<u8>)]) -> std::io::Result<()> {
    for (hash, bytes) in received {
        persist_received_blob(dir, hash, bytes)?;
    }
    Ok(())
}

/// Blocking transport façade for Kotlin (ADR-0006 §2/§4): owns a Tokio
/// runtime, binds endpoint + LAN discovery per session with the
/// persisted endpoint secret, and runs the shared Rust session against
/// the same `Workspace` its `CoreHandle` uses. `sync_peer` blocks the
/// calling thread for the session's duration — call it from an IO
/// dispatcher / service executor, never the UI thread. One session at
/// a time per handle (and per process: construct exactly one).
/// Running foreground LAN listener (see `start_lan_listener`): the
/// cancel token stops the accept loop and any in-flight session; the
/// join handle lets `stop_lan_listener` wait for the endpoint close.
struct ListenerState {
    cancel: Arc<CancelToken>,
    join: tokio::task::JoinHandle<()>,
}

#[derive(uniffi::Object)]
pub struct TransportHandle {
    workspace: Arc<Workspace>,
    device: DeviceId,
    secret: SecretKey,
    runtime: Mutex<Option<Arc<Runtime>>>,
    running: AtomicBool,
    cancel: Mutex<Option<Arc<CancelToken>>>,
    progress: Arc<Mutex<SessionStats>>,
    phase: Mutex<String>,
    listener: Mutex<Option<ListenerState>>,
    inbound_revision: Arc<AtomicU64>,
}

/// Creates the (single) transport handle for a workspace. The endpoint
/// secret is the persisted one from `generate_endpoint_secret` (§5).
#[uniffi::export]
pub fn new_transport_handle(
    core: Arc<CoreHandle>,
    endpoint_secret_base64: String,
) -> Result<Arc<TransportHandle>, CoreError> {
    let secret = parse_endpoint_secret(&endpoint_secret_base64)?;
    let workspace = core.workspace();
    let device = workspace
        .with(|_db, engine| engine.device().clone())
        .map_err(|e| failure(&e.to_string()))?;
    Ok(Arc::new(TransportHandle {
        workspace,
        device,
        secret,
        runtime: Mutex::new(None),
        running: AtomicBool::new(false),
        cancel: Mutex::new(None),
        progress: Arc::new(Mutex::new(SessionStats::default())),
        phase: Mutex::new("idle".to_string()),
        listener: Mutex::new(None),
        inbound_revision: Arc::new(AtomicU64::new(0)),
    }))
}

struct RunningGuard<'a>(&'a AtomicBool);

impl Drop for RunningGuard<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

impl TransportHandle {
    fn runtime(&self) -> Result<Arc<Runtime>, CoreError> {
        let mut slot = self
            .runtime
            .lock()
            .map_err(|_| failure("transport runtime lock poisoned"))?;
        if let Some(runtime) = slot.as_ref() {
            return Ok(Arc::clone(runtime));
        }
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|_| failure("failed to start sync runtime"))?;
        let runtime = Arc::new(runtime);
        *slot = Some(Arc::clone(&runtime));
        Ok(runtime)
    }

    /// The synced opt-in relay preference, read fresh from the store on
    /// every bind so a flip takes effect on the next dial / listener
    /// restart. Defaults to LAN-only (`false`) on any read failure.
    fn allow_relay(&self) -> bool {
        self.workspace
            .with(|db, _engine| db.sync_prefs().map(|prefs| prefs.allow_relay))
            .ok()
            .and_then(Result::ok)
            .unwrap_or(false)
    }

    fn set_phase(&self, phase: &str) {
        if let Ok(mut guard) = self.phase.lock() {
            *guard = phase.to_string();
        }
    }

    fn request_pairing_inner(
        &self,
        peer_node_id: &str,
        label: &str,
        public_key_base64: &str,
    ) -> Result<PairRequestOutcomeFfi, CoreError> {
        let peer: iroh::EndpointId = peer_node_id
            .parse()
            .map_err(|_| failure("invalid peer node id"))?;
        if label.trim().is_empty() {
            return Err(failure("device label is required"));
        }
        let public = URL_SAFE_NO_PAD
            .decode(public_key_base64.as_bytes())
            .map_err(|_| failure("public key is not valid base64"))?;
        if public.len() != 32 {
            return Err(failure("public key must be 32 bytes"));
        }
        // Fresh vault + device from the live engine every call, so a
        // vault merge performed since handle creation is honored.
        let (device, vault) = self
            .workspace
            .with(|_db, engine| (engine.device().clone(), engine.vault().clone()))
            .map_err(|e| failure(&e.to_string()))?;
        let payload = PairRequestPayload {
            device_id: device.clone(),
            label: label.to_owned(),
            public_key_b64: public_key_base64.to_owned(),
            node_id: self.secret.public().to_string(),
        };
        let runtime = self.runtime()?;
        let secret = self.secret.clone();
        let allow_relay = self.allow_relay();
        let session = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            runtime.block_on(async move {
                let (endpoint, discovery) =
                    bind_endpoint_lan_with_relay(&device, Some(secret), allow_relay).await?;
                let out = send_pair_request(&endpoint, peer, &payload, &vault).await;
                drop(endpoint);
                drop(discovery);
                out
            })
        }));
        match session {
            Err(_) => Err(failure("pair request panicked")),
            Ok(Err(error)) => Err(failure(&error.to_string())),
            Ok(Ok(accepted)) => Ok(PairRequestOutcomeFfi { accepted }),
        }
    }

    fn sync_peer_inner(
        &self,
        peer_node_id: &str,
        blob_dir: &str,
    ) -> Result<SyncOutcomeFfi, CoreError> {
        let peer: iroh::EndpointId = peer_node_id
            .parse()
            .map_err(|_| failure("invalid peer node id"))?;
        // Defense in depth: only dial paired node ids. The session's
        // remote-id authentication against paired_devices remains the
        // authority (ADR-0003 §1).
        let paired = self
            .workspace
            .with(|db, _engine| {
                db.paired_devices()
                    .map(|devices| {
                        devices
                            .iter()
                            .any(|d| d.node_id.as_deref() == Some(peer_node_id))
                    })
                    .unwrap_or(false)
            })
            .map_err(|e| failure(&e.to_string()))?;
        if !paired {
            return Err(failure("peer is not paired"));
        }

        // Dynamic post-batch exchange: the session recomputes
        // offers (blob files in `blob_dir`, streamed from disk — no
        // whole-file buffering) and wants (referenced hashes missing
        // locally, filtered by the synced `SyncPrefs`) after both
        // sides finish batches, so media synced in this session —
        // and prefs flips — take effect in the same session.
        let dir = Path::new(blob_dir);

        let token = Arc::new(CancelToken::new());
        if let Ok(mut slot) = self.cancel.lock() {
            *slot = Some(Arc::clone(&token));
        }
        if let Ok(mut cell) = self.progress.lock() {
            *cell = SessionStats::default();
        }
        self.set_phase("syncing");
        let control = SessionControl {
            cancel: Some(token),
            progress: Some(Arc::clone(&self.progress)),
        };

        let runtime = self.runtime()?;
        let workspace = Arc::clone(&self.workspace);
        let device = self.device.clone();
        let secret = self.secret.clone();
        let exchange = BlobExchange::dynamic(dir.to_path_buf());
        let allow_relay = self.allow_relay();
        let session = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            runtime.block_on(async move {
                let (endpoint, discovery) =
                    bind_endpoint_lan_with_relay(&device, Some(secret), allow_relay).await?;
                let out =
                    sync_now_with_blobs_controlled(&endpoint, peer, &workspace, exchange, control)
                        .await;
                drop(endpoint);
                drop(discovery);
                out
            })
        }));

        if let Ok(mut slot) = self.cancel.lock() {
            *slot = None;
        }

        match session {
            Err(_) => Err(failure("sync session panicked")),
            Ok(Err(IrohError::Cancelled(stats))) => Ok(outcome_from(stats, true)),
            Ok(Err(error)) => Err(failure(&error.to_string())),
            Ok(Ok((stats, received))) => {
                // Persist only hash-verified blobs (the receiver already
                // verified BLAKE3; completed hashes are strict hex),
                // each atomically via temp file + rename.
                persist_received_blobs(dir, &received)
                    .map_err(|_| failure("failed to store received blob"))?;
                Ok(outcome_from(stats, false))
            }
        }
    }
}

#[uniffi::export]
impl TransportHandle {
    /// Starts the foreground-only LAN listener: binds an endpoint
    /// (`bind_endpoint_lan_with_relay`, preset from the synced
    /// `SyncPrefs.allow_relay`) and loops accepting
    /// `essencia-sync/v1` sessions with a dynamic post-batch
    /// `BlobExchange::dynamic(blob_dir)`, persisting every verified
    /// received blob into `blob_dir` and bumping `inbound_revision`
    /// whenever a session applied events or received blobs. Transient
    /// aborted handshakes are ignored. Idempotent: starting an
    /// already-running listener is a no-op. Blocks only for the bind;
    /// call from IO, never the UI thread. The shell owns the
    /// lifecycle — foreground resume starts it, background pause must
    /// call `stop_lan_listener` so no multicast drains in background.
    pub fn start_lan_listener(&self, blob_dir: String) -> Result<(), CoreError> {
        if blob_dir.trim().is_empty() {
            return Err(failure("blob directory is required"));
        }
        {
            let slot = self
                .listener
                .lock()
                .map_err(|_| failure("transport listener lock poisoned"))?;
            if slot.is_some() {
                return Ok(());
            }
        }
        let dir = PathBuf::from(&blob_dir);
        std::fs::create_dir_all(&dir).map_err(|_| failure("failed to create blob directory"))?;
        let runtime = self.runtime()?;
        let device = self.device.clone();
        let secret = self.secret.clone();
        let allow_relay = self.allow_relay();
        let bound = runtime.block_on(async move {
            bind_endpoint_lan_with_relay(&device, Some(secret), allow_relay).await
        });
        let (endpoint, discovery) = bound.map_err(|e| failure(&e.to_string()))?;
        let cancel = Arc::new(CancelToken::new());
        let workspace = Arc::clone(&self.workspace);
        let revision = Arc::clone(&self.inbound_revision);
        let cb_dir = dir.clone();
        let task_cancel = Arc::clone(&cancel);
        let join = runtime.spawn(async move {
            serve_loop_with_blobs(
                &endpoint,
                &workspace,
                dir,
                task_cancel,
                move |stats, received| {
                    // The callback cannot return an error, so a failed
                    // persist is logged (secret-free: no hash, no
                    // bytes, no path) instead of swallowed — the blob
                    // stays missing and a later session re-offers it.
                    for (hash, bytes) in received {
                        if let Err(err) = persist_received_blob(&cb_dir, hash, bytes) {
                            eprintln!("essencia: failed to store received blob: {err}");
                        }
                    }
                    if stats.applied > 0 || stats.blobs_received > 0 {
                        revision.fetch_add(1, Ordering::SeqCst);
                    }
                },
            )
            .await;
            endpoint.close().await;
            drop(discovery);
        });
        let mut slot = self
            .listener
            .lock()
            .map_err(|_| failure("transport listener lock poisoned"))?;
        if slot.is_some() {
            // Lost a start race: cancel the duplicate we just spawned.
            cancel.cancel();
            join.abort();
            return Ok(());
        }
        *slot = Some(ListenerState { cancel, join });
        Ok(())
    }

    /// Stops the foreground LAN listener: cancels the accept loop,
    /// waits for the task (which closes the endpoint and drops LAN
    /// discovery), and clears the slot. Idempotent. Blocks until the
    /// listener task exits (bounded); call from IO.
    pub fn stop_lan_listener(&self) -> Result<(), CoreError> {
        let state = {
            let mut slot = self
                .listener
                .lock()
                .map_err(|_| failure("transport listener lock poisoned"))?;
            slot.take()
        };
        let Some(state) = state else {
            return Ok(());
        };
        state.cancel.cancel();
        let join = state.join;
        let runtime = {
            let slot = self
                .runtime
                .lock()
                .map_err(|_| failure("transport runtime lock poisoned"))?;
            slot.clone()
        };
        if let Some(runtime) = runtime {
            runtime.block_on(async move {
                let _ = tokio::time::timeout(std::time::Duration::from_secs(10), join).await;
            });
        } else {
            join.abort();
        }
        Ok(())
    }

    /// Restarts the foreground listener when one is running, so a
    /// `SyncPrefs.allow_relay` flip rebinds with the new preset
    /// immediately (the fresh bind reads the synced prefs). No-op when
    /// no listener is running. Blocks for stop + bind; call from IO.
    pub fn restart_lan_listener_if_running(&self, blob_dir: String) -> Result<(), CoreError> {
        let running = {
            let slot = self
                .listener
                .lock()
                .map_err(|_| failure("transport listener lock poisoned"))?;
            slot.is_some()
        };
        if !running {
            return Ok(());
        }
        self.stop_lan_listener()?;
        self.start_lan_listener(blob_dir)
    }

    /// Monotonic counter bumped whenever an inbound listener session
    /// applied events or received blobs (`applied > 0 ||
    /// blobs_received > 0`). The shell polls it while foreground and
    /// refreshes the UI when it advances.
    pub fn inbound_revision(&self) -> u64 {
        self.inbound_revision.load(Ordering::SeqCst)
    }

    /// Syncs with a paired peer: binds endpoint + LAN discovery, runs
    /// the full symmetric session (batches + blob phase), unbinds.
    /// Blocks until the session ends or `cancel()` lands. Blobs live
    /// as files in `blob_dir` named by their BLAKE3 hash.
    pub fn sync_peer(
        &self,
        peer_node_id: String,
        blob_dir: String,
    ) -> Result<SyncOutcomeFfi, CoreError> {
        if self.running.swap(true, Ordering::SeqCst) {
            return Err(failure("sync already in progress"));
        }
        let _guard = RunningGuard(&self.running);
        let result = self.sync_peer_inner(&peer_node_id, &blob_dir);
        self.set_phase(match &result {
            Ok(outcome) if outcome.cancelled => "cancelled",
            Ok(_) => "done",
            Err(_) => "failed",
        });
        result
    }

    /// Sends a vault-authenticated pair request (`essencia-pair/v1`)
    /// to `peer_node_id` and waits for the peer's decision (dial
    /// retry up to 20 s, decision wait up to 60 s). `label` and
    /// `public_key_base64` identify *this* device in the peer's
    /// prompt. The vault key is read from the live engine, never
    /// passed in. Blocks the calling thread; call from IO.
    pub fn request_pairing(
        &self,
        peer_node_id: String,
        label: String,
        public_key_base64: String,
    ) -> Result<PairRequestOutcomeFfi, CoreError> {
        if self.running.swap(true, Ordering::SeqCst) {
            return Err(failure("pairing or sync already in progress"));
        }
        let _guard = RunningGuard(&self.running);
        self.set_phase("pairing");
        let result = self.request_pairing_inner(&peer_node_id, &label, &public_key_base64);
        self.set_phase(match &result {
            Ok(outcome) if outcome.accepted => "done",
            Ok(_) => "idle",
            Err(_) => "failed",
        });
        result
    }

    /// Pre-warms the resident engines (ADR-0011): loads the text model
    /// (and whisper model via the facade) into memory so the next
    /// process starts at prefill. Best-effort by design — failures here
    /// surface honestly at process time, so this returns Ok unless the
    /// engine panicked (a panic would abort the process).
    /// Empty paths (no model selected / CPU gate) are no-ops.
    pub fn warm_processing_engine(
        &self,
        text_model_path: String,
        speech_model_path: String,
    ) -> Result<(), CoreError> {
        guard_engine_call(|| {
            warm_engine_paths(&text_model_path, &speech_model_path);
            Ok(())
        })
    }

    /// Drops the resident engines, freeing their memory (ADR-0011):
    /// the text-model cache and the whisper facade's resident context.
    /// Panic-contained like the best-effort entry points above: the
    /// engines simply stay resident if the drop panics.
    pub fn unload_processing_engine(&self) {
        let _ = guard_engine_call(|| {
            #[cfg(feature = "native")]
            essencia_inference::native_llama::unload_text_engine();
            whisper_facade_unload();
            Ok(())
        });
    }

    /// Processes one capture on-device and applies the result
    /// (ADR-0008): user fields (title/body/tags/image-asset) through
    /// the normal save path, AI fields through `enrich_capture`
    /// (this device becomes the AI-group writer), extracted tasks as
    /// new task records. Auto-discarded screenshot blobs are never
    /// deleted: the blob stays in `blob_dir`, its hash travels back
    /// in the outcome for the shell's one-tap restore, and the
    /// Local AI auto-discard setting can suppress discarding
    /// entirely (image stays attached). With the `native` feature
    /// and a non-empty
    /// `text_model_path` (a GGUF file the registry selected), the
    /// llama.cpp engine runs the extraction; a non-empty
    /// `speech_model_path` (whisper `.bin`) is transcribed through
    /// the separate whisper facade library first (slice 4), and a
    /// non-empty `vision_projector_path` (mmproj GGUF) enables the
    /// mtmd vision attempt for image captures (slice 5) — without
    /// one, vision attempts reject and the ladder degrades to text.
    /// Otherwise — or on any engine failure — the deterministic
    /// fallback backend applies, honest `ai_status = "fallback"`,
    /// never fabricated model output. `text_threads = 0` means the
    /// default (4) or the calibrated winner the shell persisted.
    /// Blocks the calling thread; call from IO. Panic-guarded at the JNI
    /// boundary: a native engine panic surfaces as a `CoreError` (and the
    /// half-applied run rolls back with its transaction) instead of
    /// aborting the process.
    pub fn process_and_apply_capture(
        &self,
        request: ProcessCaptureRequestFfi,
    ) -> Result<ProcessOutcomeFfi, CoreError> {
        guard_engine_call(|| {
            let backend = make_backend(
                &request.text_model_path,
                request.text_threads,
                request.text_threads_batch,
                &request.speech_model_path,
                &request.vision_projector_path,
                request.engine_config.n_ctx,
                request.engine_config.max_tokens,
            );
            // The shell flips this while the blocking call runs (inspector
            // Stop); every write guard in `process_and_apply_inner` reads it.
            let cancel = EngineCancel::snapshot();
            self.process_and_apply_inner(request, backend, &|| cancel.cancelled())
        })
    }

    /// Same pipeline run as `process_and_apply_capture`, with the text
    /// generation delegated to a Kotlin-hosted [`ExternalLlmDriver`]
    /// (experimental LiteRT-LM engine) instead of the linked llama.cpp
    /// backend. Every prompt stage, parse/retry ladder, and apply step
    /// is the shared `process_and_apply_inner` body — zero duplicated
    /// logic. Speech still transcribes through the whisper facade, and
    /// the driver's `release()` hook runs before it (RAM mutual
    /// exclusion). The request's `text_model_path`/`vision_projector_path`
    /// are ignored by this backend; `speech_model_path` and
    /// `text_threads` still select the whisper model and its threads.
    /// Blocks the calling thread; call from IO. Panic-guarded like
    /// `process_and_apply_capture`: a panic from the linked engine, the
    /// whisper facade, or the Kotlin driver becomes a `CoreError`.
    pub fn process_and_apply_capture_with_driver(
        &self,
        request: ProcessCaptureRequestFfi,
        driver: Arc<dyn crate::inference::ExternalLlmDriver>,
    ) -> Result<ProcessOutcomeFfi, CoreError> {
        guard_engine_call(|| {
            let backend = crate::inference::ExternalBackend::new(
                driver,
                request.speech_model_path.clone(),
                driver_stt_threads(&request),
            );
            let cancel = EngineCancel::snapshot();
            self.process_and_apply_inner(request, Box::new(backend), &|| cancel.cancelled())
        })
    }

    /// Additive Tape Mode diarization step (ADR-0112 Slice 2): runs chunked
    /// whisper transcription with segment timestamps over the whisper facade
    /// while reporting `"transcribe"` progress and honoring `cancel_processing_engine()`.
    pub fn transcribe_wav_chunked_timed(
        &self,
        capture_id: String,
        speech_model_path: String,
        wav_path: String,
        threads: u32,
        initial_prompt: Option<String>,
    ) -> Result<Vec<essencia_core::ffi::TimedSegmentFfi>, CoreError> {
        if speech_model_path.trim().is_empty() {
            return Err(failure("no speech model selected"));
        }
        guard_engine_call(|| {
            let _progress_guard = crate::inference::ProcessingProgressGuard;
            let cancel = EngineCancel::snapshot();
            let cancelled = || cancel.cancelled();
            let mut observer = ShellObserver {
                capture_id,
                cancelled: &cancelled,
            };
            let segments = crate::whisper_dlopen::whisper_facade_transcribe_chunked_timed(
                &speech_model_path,
                &wav_path,
                threads.max(1),
                initial_prompt.as_deref(),
                &mut observer,
            )
            .map_err(|err| failure(&err.to_string()))?;
            Ok(segments
                .into_iter()
                .map(|s| essencia_core::ffi::TimedSegmentFfi {
                    start_ms: s.start_ms,
                    end_ms: s.end_ms,
                    text: s.text,
                })
                .collect())
        })
    }
}

/// Formats already-deduped timed Whisper segments into the standard `[MM:SS]`
/// transcript (Kotlin fail-open fallback when diarization fails or finds 0 turns).
#[uniffi::export]
pub fn format_plain_timed_transcript(segments: Vec<essencia_core::ffi::TimedSegmentFfi>) -> String {
    format_plain_timed_transcript_with_markers(segments, Vec::new())
}

/// Formats already-deduped timed Whisper segments into `[MM:SS]` lines,
/// forcing inline anchors near each user marker timestamp.
#[uniffi::export]
pub fn format_plain_timed_transcript_with_markers(
    segments: Vec<essencia_core::ffi::TimedSegmentFfi>,
    marker_ms: Vec<u64>,
) -> String {
    let mapped: Vec<essencia_core::diarization::TimedTranscriptSegment> = segments
        .into_iter()
        .map(|s| essencia_core::diarization::TimedTranscriptSegment {
            start_ms: s.start_ms,
            end_ms: s.end_ms,
            text: s.text,
        })
        .collect();
    essencia_inference::tape::format_plain_timed_segments_with_markers(&mapped, &marker_ms)
}

/// Whisper STT thread count for the driver bridge: full prefill cores
/// — `max(text_threads_batch, text_threads)` — matching
/// `CombinedBackend::transcribe`; calibrating LLM decode down (e.g. 2)
/// must never throttle transcription (the old code passed the decode
/// count, halving STT threads on split-thread winners).
fn driver_stt_threads(request: &ProcessCaptureRequestFfi) -> u32 {
    request.text_threads_batch.max(request.text_threads)
}

/// Runs a blocking engine call with a panic guard: a panic escaping
/// into JNI would abort the whole process, so it surfaces as a
/// secret-free [`CoreError`] carrying the one-line panic reason instead —
/// the same style as `sync_peer`/`request_pairing` and the inference
/// bridge's own guard.
fn guard_engine_call<T>(work: impl FnOnce() -> Result<T, CoreError>) -> Result<T, CoreError> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(work)).map_err(|payload| {
        failure(&format!(
            "engine operation panicked: {}",
            essencia_inference::panic_payload_message(payload)
        ))
    })?
}

/// Shell-side pipeline observer (ADR-0111 Phase 1): writes stage progress
/// into the process-scoped slot the shell polls, and reads the run's cancel
/// token so Stop lands between chunks. Counts and stage labels only.
struct ShellObserver<'a> {
    capture_id: String,
    cancelled: &'a dyn Fn() -> bool,
}

impl essencia_inference::PipelineObserver for ShellObserver<'_> {
    fn on_progress(&mut self, stage: &'static str, completed: u64, total: u64) {
        crate::inference::set_processing_progress(crate::inference::ProcessingProgressFfi {
            capture_id: self.capture_id.clone(),
            stage: stage.to_owned(),
            completed,
            total,
        });
    }

    fn is_cancelled(&self) -> bool {
        (self.cancelled)()
    }
}

impl TransportHandle {
    /// Shared body of `process_and_apply_capture`: takes the resolved
    /// backend so unit tests can inject a fake vision gate without
    /// linking a real engine. The exported entry point builds the
    /// combined engine backend via `make_backend`.
    fn process_and_apply_inner(
        &self,
        request: ProcessCaptureRequestFfi,
        mut backend: Box<dyn essencia_inference::InferenceBackend>,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ProcessOutcomeFfi, CoreError> {
        let ProcessCaptureRequestFfi {
            capture_id,
            blob_dir,
            engine_config,
            precomputed_transcript,
            ignore_existing_transcript,
            ..
        } = request;
        use essencia_core::domain::{CaptureKind, SyncStamp, Task};
        use essencia_core::ids::EntityId;

        let entity = EntityId::parse(capture_id)?;
        let capture = self
            .workspace
            .with(|db, _engine| db.capture(&entity))
            .map_err(|e| failure(&e.to_string()))?
            .map_err(|e| failure(&e.to_string()))?
            .ok_or_else(|| failure("capture not found"))?;

        let dir = Path::new(&blob_dir);
        let image_path = capture.image_asset.as_ref().and_then(|hash| {
            let path = dir.join(hash);
            path.is_file().then(|| path.to_string_lossy().into_owned())
        });
        let audio_path = capture
            .audio_path
            .as_ref()
            .filter(|path| Path::new(path).is_file())
            .cloned()
            .or_else(|| {
                capture.audio_asset.as_ref().and_then(|hash| {
                    let path = dir.join(hash);
                    path.is_file().then(|| path.to_string_lossy().into_owned())
                })
            });

        // Tape/Meeting Mode (ADR-0111 Phase 1, Tape Mode slice 3): the
        // canonical `tape` tag (legacy `meeting` read-compat) routes the
        // transcript through Map-Reduce; the context window sizes the
        // Map chunks. Progress is polled from the slot the observer fills;
        // the guard clears it even when this run fails or panics.
        let is_meeting = capture
            .tags
            .iter()
            .any(|tag| essencia_inference::is_tape_tag(tag));
        let input = essencia_inference::CapturePipelineInput {
            capture_id: entity.to_string(),
            text: capture.body.clone(),
            image_path,
            audio_path,
            extra_instructions: engine_config.extra_instructions.clone(),
            temperature: engine_config.temperature,
            enable_reasoning: engine_config.enable_reasoning,
            is_meeting,
            context_window_tokens: engine_config.n_ctx,
            // Transcript-fed runs (debug harness tape bench or Slice 2
            // speaker diarization): a precomputed or stored transcript rides
            // straight into the pipeline and skips the speech backend.
            existing_transcript: precomputed_transcript
                .as_deref()
                .filter(|t| !t.trim().is_empty())
                .map(str::to_owned)
                .or_else(|| {
                    if ignore_existing_transcript {
                        None
                    } else {
                        capture.transcript.clone()
                    }
                }),
            tape_kind_override: essencia_inference::parse_tape_kind_preference(
                &engine_config.tape_kind_default,
            ),
        };
        let _progress_guard = crate::inference::ProcessingProgressGuard;
        let mut observer = ShellObserver {
            capture_id: entity.to_string(),
            cancelled,
        };
        let out = essencia_inference::process_capture_with_hooks(
            &input,
            &mut *backend,
            essencia_inference::datetime::now_local(),
            &mut observer,
        );

        // Non-destructive auto-discard (2026-12-18): the pipeline only
        // *decides* discard (the pure crate never touches disk). With
        // the Local AI setting off, the decision is suppressed — the
        // image stays attached. With it on, the blob file stays in
        // `blob_dir` (never `remove_file`d): only the capture's
        // attachment is cleared below, and the preserved hash travels
        // back for the shell's one-tap restore.
        let discard_image = engine_config.auto_discard_screenshots && out.ai_discarded_image;
        let discarded_image_hash = if discard_image {
            capture.image_asset.clone()
        } else {
            None
        };

        // User-group fields, AI-group fields, and extracted tasks commit
        // under a single workspace lock so Stop cannot land between
        // `save_capture` and `enrich_capture` and leave a partial write.
        // Both reads guard `stamp.deleted` and `trashed_at.is_some()`, so
        // a capture trashed or deleted mid-run is never written back or
        // enriched by a late AI result.
        let tasks_created = self
            .workspace
            .with(|db, engine| -> Result<i64, CoreError> {
                if cancelled() {
                    return Err(failure("capture processing cancelled"));
                }
                let mut updated = db
                    .capture(&entity)?
                    .ok_or_else(|| failure("capture not found"))?;
                if updated.stamp.deleted || updated.trashed_at.is_some() {
                    return Err(failure("capture not found"));
                }
                updated.title = out.title.clone();
                updated.body = out.body.clone();
                if !out.tags.is_empty() {
                    updated.tags = out.tags.clone();
                }
                // Tape Mode invariant (ADR-0111 §3, slice 3): the canonical
                // `tape` tag always survives, even if a future tag path drops
                // it. A legacy `meeting` tag already counts (read-compat), so
                // it is never re-stamped alongside.
                if is_meeting
                    && !updated
                        .tags
                        .iter()
                        .any(|tag| essencia_inference::is_tape_tag(tag))
                {
                    updated
                        .tags
                        .insert(0, essencia_inference::TAPE_TAG.to_owned());
                }
                if discard_image {
                    updated.image_asset = None;
                }
                engine.save_capture(db, &mut updated)?;

                let mut enrichment = db
                    .capture_raw(&entity)?
                    .ok_or_else(|| failure("capture not found"))?;
                if enrichment.stamp.deleted || enrichment.trashed_at.is_some() {
                    return Err(failure("capture not found"));
                }
                enrichment.summary = out.summary.clone();
                enrichment.transcript = out.transcript.clone();
                if capture.kind == CaptureKind::Screenshot {
                    enrichment.image_caption = Some(out.summary.clone());
                }
                enrichment.ai_status = out.ai_status.clone();
                enrichment.ai_discarded_image = discard_image;
                engine.enrich_capture(db, &enrichment)?;
                if is_meeting
                    && (out.transcript.is_none()
                        || (ignore_existing_transcript && precomputed_transcript.is_none()))
                {
                    db.replace_tape_segments(&entity.to_string(), &[])?;
                }

                let mut seen_titles: std::collections::HashSet<String> = db
                    .tasks_for_capture(&entity.to_string())?
                    .into_iter()
                    .map(|task| task.title.trim().to_lowercase())
                    .collect();
                let mut tasks_created: i64 = 0;
                for spec in &out.extracted_tasks {
                    let key = spec.title.trim().to_lowercase();
                    if !seen_titles.insert(key) {
                        continue;
                    }
                    let mut task = Task {
                        id: EntityId::new(),
                        source_id: "local".to_owned(),
                        title: spec.title.clone(),
                        due_at: spec.due_at.clone(),
                        due_label: spec.due_label.clone(),
                        status: spec.status,
                        capture_id: Some(entity.clone()),
                        stamp: SyncStamp::legacy(),
                    };
                    engine.save_task(db, &mut task)?;
                    tasks_created += 1;
                }
                Ok(tasks_created)
            })
            .map_err(|e| failure(&e.to_string()))??;

        Ok(ProcessOutcomeFfi {
            capture_id: entity.to_string(),
            mode: out.mode.as_str().to_owned(),
            ai_status: out.ai_status,
            ai_discarded_image: discard_image,
            discarded_image_hash,
            tasks_created,
            title: out.title,
        })
    }
}

#[uniffi::export]
impl TransportHandle {
    /// Post-download engine calibration for one text model (ADR-0008
    /// §6): benchmarks CPU thread counts (and a GPU candidate when
    /// this build has a GPU backend), disqualifies wrong answers, and
    /// returns the winning config for the shell to persist. Without
    /// the `native` feature, or when no candidate passes, `backend`
    /// is empty and `summary` says so honestly. Blocks; call from IO.
    /// Panic-guarded at the JNI boundary: an engine panic surfaces as
    /// a `CoreError`, never aborts the process (same style as
    /// `sync_peer`/`request_pairing`).
    pub fn benchmark_text_model(&self, model_path: String) -> Result<BenchOutcomeFfi, CoreError> {
        guard_engine_call(|| benchmark_text_model_inner(model_path))
    }

    /// Requests cancellation of the running session (no-op when idle).
    /// `sync_peer` then returns promptly with `cancelled = true`.
    pub fn cancel(&self) -> Result<(), CoreError> {
        let token = self
            .cancel
            .lock()
            .map_err(|_| failure("transport lock poisoned"))?
            .clone();
        if let Some(token) = token {
            token.cancel();
        }
        Ok(())
    }

    /// Current phase + counters so far (safe to poll during a session).
    pub fn status(&self) -> Result<SyncStatusFfi, CoreError> {
        let stats = *self
            .progress
            .lock()
            .map_err(|_| failure("transport lock poisoned"))?;
        let phase = self
            .phase
            .lock()
            .map_err(|_| failure("transport lock poisoned"))?
            .clone();
        let outcome = outcome_from(stats, false);
        Ok(SyncStatusFfi {
            phase,
            applied: outcome.applied,
            duplicate: outcome.duplicate,
            stale: outcome.stale,
            failed: outcome.failed,
            batches_sent: outcome.batches_sent,
            events_sent: outcome.events_sent,
            blobs_sent: outcome.blobs_sent,
            blobs_received: outcome.blobs_received,
            blob_bytes_received: outcome.blob_bytes_received,
            blob_failed: outcome.blob_failed,
        })
    }

    /// Releases the runtime (call when idle, e.g. service teardown).
    /// The handle must not be used for sync afterwards. Named
    /// `shutdown`, not `close`: UniFFI's Kotlin objects already
    /// implement `AutoCloseable.close()` for pointer disposal.
    pub fn shutdown(&self) -> Result<(), CoreError> {
        let _ = self.stop_lan_listener();
        self.cancel()?;
        if let Ok(mut slot) = self.runtime.lock() {
            *slot = None;
        }
        if let Ok(mut cell) = self.progress.lock() {
            *cell = SessionStats::default();
        }
        self.set_phase("idle");
        Ok(())
    }
}

/// Unguarded benchmark body (the exported [`TransportHandle::
/// benchmark_text_model`] wraps this in [`guard_engine_call`]).
fn benchmark_text_model_inner(model_path: String) -> Result<BenchOutcomeFfi, CoreError> {
    #[cfg(feature = "native")]
    {
        let results =
            essencia_inference::native_llama::benchmark_text_model(&model_path, &[1, 2, 4]);
        let candidates = results
            .iter()
            .map(|r| {
                // Split candidates (decode != prefill) surface the
                // pair so the on-device toast shows the 2d/4p probe
                // alongside the symmetric thread runs.
                let thread_label = if r.threads_batch != r.threads {
                    format!("{}d/{}p", r.threads, r.threads_batch)
                } else {
                    format!("{}t", r.threads)
                };
                // A contained native panic (ADR-0101) names itself here,
                // so a failed candidate is diagnosable instead of silent.
                let panic_note = r
                    .panic_reason
                    .as_ref()
                    .map(|reason| format!(" panic: {reason}"))
                    .unwrap_or_default();
                format!(
                    "{} {} L{}: prefill {:.0} tok/s decode {:.0} tok/s \
                     ttft {} ms load_ok={} correct={}{}",
                    r.backend.as_str(),
                    thread_label,
                    r.gpu_layers
                        .map(|l| l.to_string())
                        .unwrap_or_else(|| "-".into()),
                    r.prefill_tok_s,
                    r.decode_tok_s,
                    r.time_to_first_token_ms,
                    r.load_ok,
                    r.correct_text,
                    panic_note,
                )
            })
            .collect::<Vec<_>>()
            .join("\n");
        let file_name = Path::new(&model_path)
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_else(|| model_path.clone());
        Ok(
            match essencia_inference::bench::choose_config(&results, &file_name) {
                Some(config) => BenchOutcomeFfi {
                    backend: config.backend.as_str().to_owned(),
                    threads: config.threads,
                    threads_batch: config.threads_batch,
                    summary: config.summary,
                    candidates,
                },
                None => BenchOutcomeFfi {
                    backend: String::new(),
                    threads: 0,
                    threads_batch: 0,
                    summary: "Engine check: no backend passed the correctness probe \
                              on this device. Processing will use the deterministic \
                              fallback."
                        .to_owned(),
                    candidates,
                },
            },
        )
    }
    #[cfg(not(feature = "native"))]
    {
        let _ = &model_path;
        Ok(BenchOutcomeFfi {
            backend: String::new(),
            threads: 0,
            threads_batch: 0,
            summary: "Engine check unavailable in this build (native engine not compiled in)."
                .to_owned(),
            candidates: String::new(),
        })
    }
}

#[cfg(test)]
#[path = "transport_tests.rs"]
mod tests;
