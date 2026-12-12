//! On-device capture processing (ADR-0008): prompting, extraction
//! parsing, pipeline modes/behaviors, and the deterministic fallback,
//! ported from Essencia Desktop's local-AI pipeline (same project,
//! GPL-3.0) so phone and desktop process captures identically.
//!
//! The crate is pure logic by default. Native runtimes (llama.cpp
//! text, whisper.cpp speech) link only behind the `native-llama` /
//! `native-whisper` Cargo features (ADR-0008 slice-1 spike), so
//! desktop adoption and the pure pipeline tests never pull in ML
//! code. Without them, [`UnavailableBackend`] drives the
//! deterministic fallback honestly — real titles/due extraction,
//! never fake AI output. `essencia-core` stays pure and unaffected.

pub mod bench;
pub mod datetime;
pub mod extraction;
#[cfg(any(feature = "native-llama", feature = "native-whisper"))]
pub mod native_backend;
#[cfg(feature = "native-llama")]
pub mod native_llama;
#[cfg(feature = "native-whisper")]
pub mod native_whisper;
pub mod pipeline;
pub mod prompt;
pub mod wav;

pub use bench::{BackendBench, BackendKind, BenchConfig, choose_config};

pub use extraction::{ExtractedTaskCandidate, InferenceError, LlmExtraction, parse_llm_json};
#[cfg(any(feature = "native-llama", feature = "native-whisper"))]
pub use native_backend::{NativeBackend, clamp_max_tokens, clamp_n_ctx};
pub use pipeline::{
    AI_STATUS_COMPLETED, AI_STATUS_FALLBACK, AI_STATUS_IDLE, AI_STATUS_PROCESSING, CaptureMode,
    CapturePipelineInput, CapturePipelineOutput, ExtractedTaskSpec, InferenceBackend,
    UnavailableBackend, VOICE_NO_SPEECH_LABEL, fallback_process, process_capture,
};
pub use prompt::{ExtractionAttempt, ExtractionRequest, SYSTEM_PROMPT, attempt_ladder};
