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

pub mod ask;
pub mod bench;
pub mod cancel;
pub mod datetime;
pub mod embed;
pub mod extraction;
pub mod meeting;
#[cfg(any(feature = "native-llama", feature = "native-whisper"))]
pub mod native_backend;
#[cfg(feature = "native-llama")]
pub mod native_embed;
#[cfg(feature = "native-llama")]
pub mod native_llama;
#[cfg(feature = "native-whisper")]
pub mod native_whisper;
pub mod panic_guard;
pub mod pipeline;
mod postprocess;
pub mod prompt;
pub mod wav;

pub use ask::{
    ASK_CONTEXT_CHARS_LITE, ASK_CONTEXT_CHARS_STANDARD, ASK_SYSTEM_PROMPT, AskCaptureContext,
    AskPrompt, AskTaskContext, AskTurn, build_ask_prompt, extract_cited_indices, has_temporal_hint,
};
pub use bench::{BackendBench, BackendKind, BenchConfig, choose_config};
pub use cancel::CancelToken;

pub use embed::{EmbeddingProfile, finalize_embedding, format_embedding_input};

pub use extraction::{
    ExtractedTaskCandidate, InferenceError, LlmExtraction, NO_SPEECH_SUMMARY, NO_SPEECH_TITLE,
    ScreenType, VisionGate, parse_llm_json, parse_vision_gate_json,
};
pub use meeting::{
    MEETING_CHUNK_OVERLAP_CHARS, MEETING_LONG_AUDIO_THRESHOLD_MS, MEETING_SINGLE_PASS_CHARS,
    MEETING_TAG, MeetingMapNotes, MeetingReduceNotes, TranscriptBlock, assemble_meeting_highlights,
    assemble_meeting_summary, chunk_excerpt_fallback, format_chunked_transcript,
    format_timestamp_ms, map_chunk_char_budget, meeting_tags, parse_meeting_map_notes,
    parse_meeting_reduce_notes, split_transcript_chunks, stitch_chunk_overlap, user_body_markers,
};
#[cfg(any(feature = "native-llama", feature = "native-whisper"))]
pub use native_backend::{NativeBackend, clamp_max_tokens, clamp_n_ctx};
pub use panic_guard::panic_payload_message;
pub use pipeline::{
    AI_STATUS_COMPLETED, AI_STATUS_FALLBACK, AI_STATUS_IDLE, AI_STATUS_PROCESSING, CaptureMode,
    CapturePipelineInput, CapturePipelineOutput, ExtractedTaskSpec, InferenceBackend, NoopObserver,
    PipelineObserver, PipelineProgress, UnavailableBackend, VOICE_NO_SPEECH_LABEL,
    ensure_trailing_period, fallback_process, normalize_extraction_tags, pre_llm_non_speech_gate,
    process_capture, process_capture_with_hooks,
};
pub use prompt::{
    EXTRACTION_JSON_SCHEMA, ExtractionAttempt, ExtractionRequest, MEETING_MAP_JSON_SCHEMA,
    MEETING_MAP_PROMPT, MEETING_REDUCE_JSON_SCHEMA, MEETING_REDUCE_PROMPT, SYSTEM_PROMPT,
    VISION_GATE_JSON_SCHEMA, VISION_GATE_PROMPT, VISION_GATE_USER_PROMPT, attempt_ladder,
    json_schema_for_system_prompt,
};
