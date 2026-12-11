//! On-device capture processing (ADR-0008): prompting, extraction
//! parsing, pipeline modes/behaviors, and the deterministic fallback,
//! ported from Essencia Desktop's local-AI pipeline (same project,
//! GPL-3.0) so phone and desktop process captures identically.
//!
//! This crate is pure logic today: no native runtimes are linked yet
//! (llama.cpp / whisper.cpp bindings are the slice-1 spike behind the
//! `native` feature). [`UnavailableBackend`] drives the deterministic
//! fallback honestly until then — real titles/due extraction, never
//! fake AI output. `essencia-core` stays pure and unaffected.

pub mod bench;
pub mod datetime;
pub mod extraction;
pub mod pipeline;
pub mod prompt;

pub use bench::{BackendBench, BackendKind, BenchConfig, choose_config};

pub use extraction::{ExtractedTaskCandidate, InferenceError, LlmExtraction, parse_llm_json};
pub use pipeline::{
    AI_STATUS_COMPLETED, AI_STATUS_FALLBACK, AI_STATUS_IDLE, AI_STATUS_PROCESSING, CaptureMode,
    CapturePipelineInput, CapturePipelineOutput, ExtractedTaskSpec, InferenceBackend,
    UnavailableBackend, VOICE_NO_SPEECH_LABEL, fallback_process, process_capture,
};
pub use prompt::{ExtractionAttempt, ExtractionRequest, SYSTEM_PROMPT, attempt_ladder};
