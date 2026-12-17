//! UniFFI data records exposed to the Kotlin shell (ADR-0006).
//!
//! Plain data only — the bridge never ships rusqlite types or
//! secrets across this door; every error travels as `CoreError`.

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
