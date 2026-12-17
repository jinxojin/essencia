//! Android bridge library (ADR-0006).
//!
//! This crate exists so the Android shell ships **one** cdylib
//! (`libessencia_mobile.so`) whose UniFFI metadata merges the existing
//! `essencia-core` surface (`CoreHandle`, records, `CoreError`) with the
//! transport surface defined here. `essencia-transport` stays UniFFI-free
//! (desktop consumes it as plain Rust); `essencia-core` cannot host the
//! transport object (it would be a dependency cycle: transport → core).
//!
//! Slices so far: 1 (spike — packaging/bindgen merge proven end-to-end)
//! and 4 (endpoint secret helpers below). The `TransportHandle` session
//! façade is slice 5; the Android foreground service is slice 6.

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
#[cfg(test)]
use essencia_transport::lan_discovery::bind_endpoint_lan;
use essencia_transport::lan_discovery::bind_endpoint_lan_with_relay;
use essencia_transport::pairing::PairRequestPayload;
use iroh::SecretKey;
use tokio::runtime::Runtime;

fn failure(text: &str) -> CoreError {
    CoreError::Failure {
        text: text.to_string(),
    }
}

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

/// Shared body of the ADR-0011 pre-warm: loads the text model (and
/// the whisper model via the facade) into the process-global resident
/// caches. Best-effort — empty or missing paths are no-ops and any
/// failure is ignored here, surfacing honestly at process time.
fn warm_engine_paths(text_model_path: &str, speech_model_path: &str) {
    #[cfg(feature = "native")]
    if !text_model_path.is_empty() && Path::new(text_model_path).is_file() {
        let _ = essencia_inference::native_llama::warm_text_engine(text_model_path, 0);
    }
    #[cfg(not(feature = "native"))]
    let _ = text_model_path;
    if !speech_model_path.is_empty() && Path::new(speech_model_path).is_file() {
        let _ = whisper_facade_warm(speech_model_path);
    }
}

/// Pre-warms the resident engines without a `TransportHandle`
/// (ADR-0033): the accessibility service calls this at gesture
/// decision time — before the app necessarily opens — so the model
/// load overlaps the user's capture input. The caches warmed are the
/// same process-global ones `warm_processing_engine` uses, so a
/// later warm through the handle is a cache hit. Empty/missing paths
/// are no-ops; never fails.
#[uniffi::export]
pub fn warm_engine_at_paths(text_model_path: String, speech_model_path: String) {
    warm_engine_paths(&text_model_path, &speech_model_path);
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

/// Aggregate outcome of one finished (or cancelled) sync session.
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct SyncOutcomeFfi {
    pub applied: i64,
    pub duplicate: i64,
    pub stale: i64,
    /// Events that failed to decode (secret-free count).
    pub failed: i64,
    pub batches_sent: i64,
    pub events_sent: i64,
    pub blobs_sent: i64,
    pub blobs_received: i64,
    pub blob_bytes_received: u64,
    pub blob_failed: i64,
    /// The user cancelled this session (partial stats above).
    pub cancelled: bool,
}

/// Outcome of one `request_pairing` call: `accepted` is the peer's
/// decision (`false` = declined or rejected unauthenticatable).
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct PairRequestOutcomeFfi {
    pub accepted: bool,
}

/// Calibration outcome for one text model (ADR-0008 §6): the winning
/// backend label + threads, or empty backend when no candidate passed
/// the correctness probe. `summary` is always human-readable.
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct BenchOutcomeFfi {
    /// `cpu` / `gpu` / `npu`, or empty when nothing passed.
    pub backend: String,
    /// Winning thread count (0 when nothing passed).
    pub threads: u32,
    pub summary: String,
    /// Per-candidate diagnostics (2026-12-15): one line per bench
    /// candidate actually tried — backend, threads, GPU layers,
    /// load/correctness, prefill/decode/TTFT. The shell shows it in
    /// the engine-check result banner but persists only `summary`.
    pub candidates: String,
}

/// Basic engine tuning from Settings > Local AI (ADR-0084):
/// context size, reply length, temperature, and extra prompt
/// instructions. `0`/unknown values mean the engine defaults
/// (4096 / 1024 / 0.1) — clamped in the bridge.
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct EngineConfigFfi {
    pub n_ctx: u32,
    pub max_tokens: u32,
    pub temperature: f32,
    pub extra_instructions: String,
    pub enable_reasoning: bool,
}

/// All inputs for one `process_and_apply_capture` call (ADR-0084:
/// bundled so the FFI signature stays a single record).
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct ProcessCaptureRequestFfi {
    pub capture_id: String,
    pub blob_dir: String,
    pub text_model_path: String,
    pub text_threads: u32,
    pub speech_model_path: String,
    pub vision_projector_path: String,
    pub engine_config: EngineConfigFfi,
}

/// Outcome of one on-device processing run (ADR-0008).
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct ProcessOutcomeFfi {
    pub capture_id: String,
    /// Capture mode processed (`text`, `voice`, `image`, combos).
    pub mode: String,
    /// `completed` (model) or `fallback` (deterministic/no engine).
    pub ai_status: String,
    pub ai_discarded_image: bool,
    pub tasks_created: i64,
    pub title: String,
}

/// Live snapshot while a session runs (polled by the foreground
/// service only during an active, user-started session — ADR-0006 §4).
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct SyncStatusFfi {
    /// `idle` / `syncing` / `done` / `failed` / `cancelled`.
    pub phase: String,
    pub applied: i64,
    pub duplicate: i64,
    pub stale: i64,
    pub failed: i64,
    pub batches_sent: i64,
    pub events_sent: i64,
    pub blobs_sent: i64,
    pub blobs_received: i64,
    pub blob_bytes_received: u64,
    pub blob_failed: i64,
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

/// Combined on-device backend (ADR-0008 slices 3–4): text extraction
/// runs the linked llama.cpp engine; speech transcription goes to
/// the separate whisper facade library (dlopened below — two ggml
/// copies cannot link into one binary). Any missing piece degrades
/// honestly to `Unavailable`, and the pipeline falls back
/// deterministically; fabricating output is never an option.
struct CombinedBackend {
    text_model_path: String,
    // Only read by the native text path; absent in default builds
    // so the field is never dead code there (audit fix).
    #[cfg(feature = "native")]
    vision_projector_path: String,
    speech_model_path: String,
    threads: u32,
    // Only read by the native text path (see vision field above).
    #[cfg(feature = "native")]
    n_ctx: u32,
    #[cfg(feature = "native")]
    max_tokens: u32,
}

impl essencia_inference::InferenceBackend for CombinedBackend {
    fn extract(
        &mut self,
        request: &essencia_inference::ExtractionRequest,
    ) -> Result<String, essencia_inference::InferenceError> {
        #[cfg(feature = "native")]
        if !self.text_model_path.is_empty() && Path::new(&self.text_model_path).is_file() {
            let mut backend =
                essencia_inference::NativeBackend::new(Some(self.text_model_path.clone()), None);
            if !self.vision_projector_path.is_empty() {
                backend.vision_projector = Some(self.vision_projector_path.clone());
            }
            if self.threads > 0 {
                backend.threads = self.threads;
            }
            backend.n_ctx = essencia_inference::clamp_n_ctx(self.n_ctx);
            backend.max_tokens = essencia_inference::clamp_max_tokens(self.max_tokens);
            return backend.extract(request);
        }
        #[cfg(not(feature = "native"))]
        let _ = request;
        Err(essencia_inference::InferenceError::Unavailable(
            if self.text_model_path.is_empty() {
                "no text model selected".to_owned()
            } else {
                "native text engine not compiled into this build".to_owned()
            },
        ))
    }

    fn transcribe(&mut self, wav_path: &str) -> Result<String, essencia_inference::InferenceError> {
        if self.speech_model_path.is_empty() {
            return Err(essencia_inference::InferenceError::Unavailable(
                "no speech model selected".to_owned(),
            ));
        }
        whisper_facade_transcribe(&self.speech_model_path, wav_path, self.threads)
    }
}

fn make_backend(
    text_model_path: &str,
    text_threads: u32,
    speech_model_path: &str,
    vision_projector_path: &str,
    n_ctx: u32,
    max_tokens: u32,
) -> Box<dyn essencia_inference::InferenceBackend> {
    #[cfg(not(feature = "native"))]
    let _ = (vision_projector_path, n_ctx, max_tokens);
    Box::new(CombinedBackend {
        text_model_path: text_model_path.to_owned(),
        #[cfg(feature = "native")]
        vision_projector_path: vision_projector_path.to_owned(),
        speech_model_path: speech_model_path.to_owned(),
        threads: text_threads,
        #[cfg(feature = "native")]
        n_ctx,
        #[cfg(feature = "native")]
        max_tokens,
    })
}

type WhisperTranscribeFn =
    unsafe extern "C" fn(*const libc::c_char, *const libc::c_char, u32) -> *mut libc::c_char;
type WhisperFreeFn = unsafe extern "C" fn(*mut libc::c_char);
type WhisperWarmFn = unsafe extern "C" fn(*const libc::c_char) -> i32;
type WhisperUnloadFn = unsafe extern "C" fn();

struct WhisperFacade {
    transcribe: WhisperTranscribeFn,
    free: WhisperFreeFn,
    // Optional (additive ADR-0011 symbols): absent in older facades.
    warm: Option<WhisperWarmFn>,
    unload: Option<WhisperUnloadFn>,
    // Kept alive for the process lifetime: dlopen handles are never
    // dlclosed here (the functions above must stay mapped).
    _handle: *mut libc::c_void,
}

// The facade function pointers are plain C function pointers; the
// handle is opaque. Sharing the loaded facade across threads is the
// facade's own contract (whisper contexts are created per call).
unsafe impl Send for WhisperFacade {}
unsafe impl Sync for WhisperFacade {}

fn whisper_facade() -> Result<&'static WhisperFacade, essencia_inference::InferenceError> {
    use essencia_inference::InferenceError;
    static FACADE: std::sync::OnceLock<Option<WhisperFacade>> = std::sync::OnceLock::new();
    let facade = FACADE.get_or_init(|| unsafe {
        let lib_path = std::env::var("ESSENCIA_WHISPER_LIB")
            .unwrap_or_else(|_| "libessencia_whisper.so".to_owned());
        let Ok(c_path) = std::ffi::CString::new(lib_path) else {
            return None;
        };
        let handle = libc::dlopen(c_path.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL);
        if handle.is_null() {
            return None;
        }
        let symbol = |name: &std::ffi::CStr| {
            let ptr = libc::dlsym(handle, name.as_ptr());
            if ptr.is_null() { None } else { Some(ptr) }
        };
        let (Some(transcribe_ptr), Some(free_ptr)) = (
            symbol(c"essencia_whisper_transcribe"),
            symbol(c"essencia_whisper_free_string"),
        ) else {
            return None;
        };
        let warm = symbol(c"essencia_whisper_warm")
            .map(|ptr| std::mem::transmute::<*mut libc::c_void, WhisperWarmFn>(ptr));
        let unload = symbol(c"essencia_whisper_unload")
            .map(|ptr| std::mem::transmute::<*mut libc::c_void, WhisperUnloadFn>(ptr));
        Some(WhisperFacade {
            transcribe: std::mem::transmute::<*mut libc::c_void, WhisperTranscribeFn>(
                transcribe_ptr,
            ),
            free: std::mem::transmute::<*mut libc::c_void, WhisperFreeFn>(free_ptr),
            warm,
            unload,
            _handle: handle,
        })
    });
    facade.as_ref().ok_or_else(|| {
        InferenceError::Unavailable(
            "speech engine library (libessencia_whisper.so) could not be loaded".to_owned(),
        )
    })
}

fn whisper_facade_transcribe(
    model_path: &str,
    wav_path: &str,
    threads: u32,
) -> Result<String, essencia_inference::InferenceError> {
    use essencia_inference::InferenceError;
    let facade = whisper_facade()?;
    let c_model = std::ffi::CString::new(model_path)
        .map_err(|_| InferenceError::Unavailable("speech model path invalid".to_owned()))?;
    let c_wav = std::ffi::CString::new(wav_path)
        .map_err(|_| InferenceError::Io("audio path invalid".to_owned()))?;
    // SAFETY: pointers are valid for the call; the returned string is
    // owned by us and freed through the facade's own free function.
    let raw = unsafe { (facade.transcribe)(c_model.as_ptr(), c_wav.as_ptr(), threads.max(1)) };
    if raw.is_null() {
        return Err(InferenceError::Unavailable(
            "speech transcription failed (model load or decode)".to_owned(),
        ));
    }
    let text = unsafe { std::ffi::CStr::from_ptr(raw) }
        .to_str()
        .map(ToOwned::to_owned)
        .unwrap_or_default();
    unsafe { (facade.free)(raw) };
    if text.trim().is_empty() {
        return Err(InferenceError::Unavailable(
            "no speech detected in audio".to_owned(),
        ));
    }
    Ok(text)
}

/// Best-effort speech-model warm via the facade (ADR-0011): false when
/// the facade is unavailable or predates the warm symbols.
fn whisper_facade_warm(model_path: &str) -> bool {
    let Ok(facade) = whisper_facade() else {
        return false;
    };
    let Some(warm) = facade.warm else {
        return false;
    };
    let Ok(c_model) = std::ffi::CString::new(model_path) else {
        return false;
    };
    // SAFETY: pointer valid for the call; facade copies what it needs.
    unsafe { warm(c_model.as_ptr()) == 1 }
}

/// Best-effort speech-model unload via the facade (ADR-0011).
fn whisper_facade_unload() {
    if let Some(unload) = whisper_facade().ok().and_then(|facade| facade.unload) {
        // SAFETY: plain C function, no arguments.
        unsafe { unload() };
    }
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
        wanted_hashes: Vec<String>,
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
        // and prefs flips — take effect in the same session. The
        // legacy `wanted_hashes` argument is superseded by that
        // recomputation and ignored.
        let _ = &wanted_hashes;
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
                // verified BLAKE3; completed hashes are strict hex).
                std::fs::create_dir_all(dir)
                    .map_err(|_| failure("failed to create blob directory"))?;
                for (hash, bytes) in &received {
                    std::fs::write(dir.join(hash), bytes)
                        .map_err(|_| failure("failed to store received blob"))?;
                }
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
                    let _ = std::fs::create_dir_all(&cb_dir);
                    for (hash, bytes) in received {
                        let _ = std::fs::write(cb_dir.join(hash), bytes);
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
        wanted_hashes: Vec<String>,
    ) -> Result<SyncOutcomeFfi, CoreError> {
        if self.running.swap(true, Ordering::SeqCst) {
            return Err(failure("sync already in progress"));
        }
        let _guard = RunningGuard(&self.running);
        let result = self.sync_peer_inner(&peer_node_id, &blob_dir, wanted_hashes);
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
    /// surface honestly at process time, so this always returns Ok.
    /// Empty paths (no model selected / CPU gate) are no-ops.
    pub fn warm_processing_engine(
        &self,
        text_model_path: String,
        text_threads: u32,
        speech_model_path: String,
        vision_projector_path: String,
    ) -> Result<(), CoreError> {
        let _ = text_threads;
        let _ = vision_projector_path;
        warm_engine_paths(&text_model_path, &speech_model_path);
        Ok(())
    }

    /// Drops the resident engines, freeing their memory (ADR-0011):
    /// the text-model cache and the whisper facade's resident context.
    pub fn unload_processing_engine(&self) {
        #[cfg(feature = "native")]
        essencia_inference::native_llama::unload_text_engine();
        whisper_facade_unload();
    }

    /// Processes one capture on-device and applies the result
    /// (ADR-0008): user fields (title/body/tags/image-asset) through
    /// the normal save path, AI fields through `enrich_capture`
    /// (this device becomes the AI-group writer), extracted tasks as
    /// new task records. Discarded image blobs are deleted from
    /// `blob_dir`. With the `native` feature and a non-empty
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
    /// Blocks the calling thread; call from IO.
    pub fn process_and_apply_capture(
        &self,
        request: ProcessCaptureRequestFfi,
    ) -> Result<ProcessOutcomeFfi, CoreError> {
        let ProcessCaptureRequestFfi {
            capture_id,
            blob_dir,
            text_model_path,
            text_threads,
            speech_model_path,
            vision_projector_path,
            engine_config,
        } = request;
        use essencia_core::domain::{CaptureKind, SyncStamp, Task};
        use essencia_core::ids::EntityId;
        use essencia_inference::InferenceBackend;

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
            .cloned();

        let input = essencia_inference::CapturePipelineInput {
            capture_id: entity.to_string(),
            text: capture.body.clone(),
            image_path,
            audio_path,
            extra_instructions: engine_config.extra_instructions.clone(),
            temperature: engine_config.temperature,
            enable_reasoning: engine_config.enable_reasoning,
        };
        let mut backend: Box<dyn InferenceBackend> = make_backend(
            &text_model_path,
            text_threads,
            &speech_model_path,
            &vision_projector_path,
            engine_config.n_ctx,
            engine_config.max_tokens,
        );
        let out = essencia_inference::process_capture(
            &input,
            &mut *backend,
            essencia_inference::datetime::now_local(),
        );

        // The pipeline only *decides* discard; deleting the blob file
        // is the apply layer's job (the pure crate never touches disk).
        if out.ai_discarded_image
            && let Some(hash) = &capture.image_asset
            && essencia_core::crypto::is_valid_blob_hash(hash)
        {
            let _ = std::fs::remove_file(dir.join(hash));
        }

        // User-group fields through the normal stamped save (the
        // engine preserves any newer AI fields, ADR-0005).
        self.workspace
            .with(|db, engine| -> Result<(), CoreError> {
                let mut updated = db
                    .capture(&entity)?
                    .ok_or_else(|| failure("capture not found"))?;
                updated.title = out.title.clone();
                updated.body = out.body.clone();
                if !out.tags.is_empty() {
                    updated.tags = out.tags.clone();
                }
                if out.ai_discarded_image {
                    updated.image_asset = None;
                }
                engine.save_capture(db, &mut updated)?;
                Ok(())
            })
            .map_err(|e| failure(&e.to_string()))??;

        // AI-group fields through enrich_capture (fresh ai_stamp).
        self.workspace
            .with(|db, engine| -> Result<(), CoreError> {
                let mut enrichment = db
                    .capture_raw(&entity)?
                    .ok_or_else(|| failure("capture not found"))?;
                enrichment.summary = out.summary.clone();
                enrichment.transcript = out.transcript.clone();
                if capture.kind == CaptureKind::Screenshot {
                    enrichment.image_caption = Some(out.summary.clone());
                }
                enrichment.ai_status = out.ai_status.clone();
                enrichment.ai_discarded_image = out.ai_discarded_image;
                engine.enrich_capture(db, &enrichment)?;
                Ok(())
            })
            .map_err(|e| failure(&e.to_string()))??;

        let mut tasks_created: i64 = 0;
        for spec in &out.extracted_tasks {
            self.workspace
                .with(|db, engine| -> Result<(), CoreError> {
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
                    Ok(())
                })
                .map_err(|e| failure(&e.to_string()))??;
            tasks_created += 1;
        }

        Ok(ProcessOutcomeFfi {
            capture_id: entity.to_string(),
            mode: out.mode.as_str().to_owned(),
            ai_status: out.ai_status,
            ai_discarded_image: out.ai_discarded_image,
            tasks_created,
            title: out.title,
        })
    }

    /// Post-download engine calibration for one text model (ADR-0008
    /// §6): benchmarks CPU thread counts (and a GPU candidate when
    /// this build has a GPU backend), disqualifies wrong answers, and
    /// returns the winning config for the shell to persist. Without
    /// the `native` feature, or when no candidate passes, `backend`
    /// is empty and `summary` says so honestly. Blocks; call from IO.
    pub fn benchmark_text_model(&self, model_path: String) -> Result<BenchOutcomeFfi, CoreError> {
        #[cfg(feature = "native")]
        {
            let results =
                essencia_inference::native_llama::benchmark_text_model(&model_path, &[1, 2, 4]);
            let candidates = results
                .iter()
                .map(|r| {
                    format!(
                        "{} {}t L{}: prefill {:.0} tok/s decode {:.0} tok/s \
                         ttft {} ms load_ok={} correct={}",
                        r.backend.as_str(),
                        r.threads,
                        r.gpu_layers
                            .map(|l| l.to_string())
                            .unwrap_or_else(|| "-".into()),
                        r.prefill_tok_s,
                        r.decode_tok_s,
                        r.time_to_first_token_ms,
                        r.load_ok,
                        r.correct_text,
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
                        summary: config.summary,
                        candidates,
                    },
                    None => BenchOutcomeFfi {
                        backend: String::new(),
                        threads: 0,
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
                summary: "Engine check unavailable in this build (native engine not compiled in)."
                    .to_owned(),
                candidates: String::new(),
            })
        }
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

uniffi::setup_scaffolding!();

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generated_secret_derives_a_stable_id() {
        let secret = generate_endpoint_secret();
        assert_eq!(URL_SAFE_NO_PAD.decode(secret.as_bytes()).unwrap().len(), 32);
        let id = endpoint_id_from_secret(secret.clone()).unwrap();
        assert_eq!(endpoint_id_from_secret(secret).unwrap(), id);
        // 64-char hex EndpointId, stable across derivations.
        assert_eq!(id.len(), 64);
    }

    /// ADR-0033: the service-side warm entry point must be a safe
    /// no-op with no models selected (empty paths) or missing files —
    /// it runs on the gesture path and can never fail capture.
    #[test]
    fn warm_engine_at_empty_or_missing_paths_is_a_noop() {
        warm_engine_at_paths(String::new(), String::new());
        warm_engine_at_paths(
            "/nonexistent/model.gguf".to_string(),
            "/nonexistent/speech.bin".to_string(),
        );
        warm_engine_paths("", "");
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
        let outcome =
            tokio::task::spawn_blocking(move || handle_a.sync_peer(node_b, dir_a_str, vec![]))
                .await
                .unwrap()
                .unwrap();
        let (serve_stats, received) =
            tokio::time::timeout(std::time::Duration::from_secs(30), serve)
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
        let outcome =
            tokio::task::spawn_blocking(move || handle_a.sync_peer(node_b, dir_a_str, vec![]))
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
                speech_model_path: String::new(),
                vision_projector_path: String::new(),
                engine_config: EngineConfigFfi::default(),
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

    /// Slice-4 host proof: the bridge dlopens the whisper facade
    /// cdylib and transcribes speech end to end.
    /// Run with: ESSENCIA_WHISPER_LIB=$PWD/target/debug/libessencia_whisper.so \
    ///   ESSENCIA_SPIKE_WHISPER=/path/to/ggml-tiny.bin \
    ///   ESSENCIA_SPIKE_WAV=/path/to/jfk.wav \
    ///   cargo test -p essencia-mobile-ffi --lib \
    ///   whisper_facade_transcribes -- --ignored --nocapture
    #[test]
    #[ignore = "requires ESSENCIA_WHISPER_LIB + ESSENCIA_SPIKE_WHISPER + ESSENCIA_SPIKE_WAV"]
    fn whisper_facade_transcribes_speech() {
        let model = std::env::var("ESSENCIA_SPIKE_WHISPER").expect("set ESSENCIA_SPIKE_WHISPER");
        let wav = std::env::var("ESSENCIA_SPIKE_WAV").expect("set ESSENCIA_SPIKE_WAV");
        let mut backend = make_backend("", 0, &model, "", 0, 0);
        let text = backend.transcribe(&wav).expect("facade transcription");
        eprintln!("facade transcript: {text:?}");
        assert!(
            text.contains("fellow Americans"),
            "unexpected transcript: {text}"
        );
    }

    #[test]
    fn benchmark_without_model_passes_nothing() {
        let (core_a, _core_b, secret_a, _secret_b, _device_b) = pair_handles();
        let handle = new_transport_handle(core_a.clone(), secret_a).unwrap();
        let outcome = handle.benchmark_text_model(String::new()).unwrap();
        assert!(outcome.backend.is_empty());
        assert_eq!(outcome.threads, 0);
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
        let syncing =
            tokio::task::spawn_blocking(move || handle2.sync_peer(node_b, dir_str, vec![]));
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
}
