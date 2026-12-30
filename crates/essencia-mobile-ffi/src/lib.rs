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

use essencia_core::ffi::CoreError;

mod inference;
mod local_api;
mod records;
mod transport;
mod whisper_dlopen;

pub use inference::{AskTokenCallback, ExternalLlmDriver, InferenceFfiError, warm_engine_at_paths};
pub use local_api::{
    LocalApiHandle, LocalApiMutationKindFfi, LocalApiMutationObserver, LocalApiScopesFfi,
    LocalApiStatusFfi, generate_local_api_token, new_local_api_handle,
};
pub use records::{
    BenchOutcomeFfi, EngineConfigFfi, PairRequestOutcomeFfi, ProcessCaptureRequestFfi,
    ProcessOutcomeFfi, SyncOutcomeFfi, SyncStatusFfi,
};
pub use transport::{
    TransportHandle, endpoint_id_from_secret, format_plain_timed_transcript,
    generate_endpoint_secret, new_transport_handle,
};

/// Bridges an internal failure onto the shared `CoreError` surface:
/// every message here is secret-free by construction.
pub(crate) fn failure(text: &str) -> CoreError {
    CoreError::Failure {
        text: text.to_string(),
    }
}

uniffi::setup_scaffolding!();
