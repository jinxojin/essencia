//! On-device inference bridge (ADR-0008/0011): the combined
//! llama/whisper backend plus the engine pre-warm shared by the
//! service-side and handle-side warm entry points. Also hosts the
//! experimental external-engine bridge: a Kotlin-implemented
//! [`ExternalLlmDriver`] (LiteRT-LM) plugged into the same
//! `pipeline.rs`/`extraction.rs` stages, with whisper kept as the
//! universal audio engine.

use std::path::Path;
use std::sync::Arc;
use std::sync::Mutex;

use crate::whisper_dlopen::{
    whisper_facade_transcribe, whisper_facade_transcribe_chunked, whisper_facade_warm,
};

/// Live Meeting Mode progress (ADR-0111 Phase 1): the stage/counter the
/// shell polls while a long map/reduce run is in flight. Counts and stage
/// labels only — never transcripts or user content.
#[derive(Clone, Debug, uniffi::Record)]
pub struct ProcessingProgressFfi {
    pub capture_id: String,
    /// `transcribe` / `map` / `reduce`.
    pub stage: String,
    pub completed: u64,
    pub total: u64,
}

/// Process-scoped progress slot: one run at a time, cleared by
/// [`ProcessingProgressGuard`] on the way out so a stale snapshot never
/// outlives its run.
static PROCESSING_PROGRESS: Mutex<Option<ProcessingProgressFfi>> = Mutex::new(None);

pub(crate) fn set_processing_progress(progress: ProcessingProgressFfi) {
    if let Ok(mut guard) = PROCESSING_PROGRESS.lock() {
        *guard = Some(progress);
    }
}

pub(crate) fn clear_processing_progress() {
    if let Ok(mut guard) = PROCESSING_PROGRESS.lock() {
        *guard = None;
    }
}

/// Clears the progress slot when a processing run ends (normal return or
/// unwind), so [`current_processing_progress`] never reports a finished
/// run.
pub(crate) struct ProcessingProgressGuard;

impl Drop for ProcessingProgressGuard {
    fn drop(&mut self) {
        clear_processing_progress();
    }
}

/// Latest progress of the run in flight, or `None` when nothing is
/// processing. Poll-only: safe to call from any thread, never blocks.
#[uniffi::export]
pub fn current_processing_progress() -> Option<ProcessingProgressFfi> {
    PROCESSING_PROGRESS
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .clone()
}

/// Runs one native inference call under `catch_unwind`: llama.cpp, ggml,
/// and the whisper facade can panic instead of returning `Err` (ADR-0101
/// recorded one aborting the app across the UniFFI boundary), and a panic
/// crossing JNI kills the whole process — so it surfaces as an honest
/// [`InferenceFfiError::Failure`] carrying the one-line panic reason.
/// Same shape as the transport's `guard_engine_call`; the exported
/// signatures (and therefore the UniFFI ABI) are untouched. Entry points
/// that document "never fails" discard the result — containment is the
/// whole point there.
fn guard_inference_call<T>(
    what: &str,
    work: impl FnOnce() -> Result<T, InferenceFfiError>,
) -> Result<T, InferenceFfiError> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(work)).map_err(|payload| {
        InferenceFfiError::Failure {
            text: format!(
                "{what}: {}",
                essencia_inference::panic_payload_message(payload)
            ),
        }
    })?
}

/// Shared body of the ADR-0011 pre-warm: loads the text model (and
/// the whisper model via the facade) into the process-global resident
/// caches. Best-effort — empty or missing paths are no-ops and any
/// failure is ignored here, surfacing honestly at process time.
pub(crate) fn warm_engine_paths(text_model_path: &str, speech_model_path: &str) {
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
    // Best-effort by contract ("never fails"): a panic is contained here
    // and ignored, exactly like a failed model load.
    let _ = guard_inference_call("engine pre-warm panicked", || {
        warm_engine_paths(&text_model_path, &speech_model_path);
        Ok(())
    });
}

/// Debug capture harness telemetry snapshot (read-only): the last
/// text-engine run stats plus the last Stage 1 Vision Gate metadata.
/// Integers, bools, and short gate labels only — never prompts, OCR
/// text, transcripts, or user content. A `None` field means that stage
/// has not run since the last [`reset_debug_run_telemetry`]; the
/// harness never fabricates values for stages it skipped.
#[derive(Clone, Debug, uniffi::Record)]
pub struct DebugRunTelemetryFfi {
    pub prefill_ms: Option<u64>,
    pub decode_ms: Option<u64>,
    pub prompt_tokens: Option<u32>,
    pub generated_tokens: Option<u32>,
    pub prefix_cache_hit: Option<bool>,
    /// Where the prefix restore came from: "ram", "disk", or "miss"
    /// (cold prefix prefill). `None` when the run had no cacheable prefix.
    pub prefix_cache_source: Option<String>,
    /// Stage 2 extraction calls this run made (0 short-circuit, 1 fast
    /// path, 2 grammar retry) — honest for both engines. `None` when no
    /// Stage 1 snapshot exists since the last reset.
    pub stage2_attempts: Option<u32>,
    pub screen_type: Option<String>,
    pub discard_reason: Option<String>,
    pub ocr_chars: Option<u32>,
    pub ocr_seeded_whisper: Option<bool>,
    pub tape_kind: Option<String>,
    pub classify_failed_open: bool,
    pub reduce_error: Option<String>,
    /// Secret-free transcription failure class label ("no_speech",
    /// "no_speech_model", "wav_io", "whisper_unavailable", "timeout",
    /// "cancelled") — never file paths, raw transcripts, or user content.
    /// `None` when transcription succeeded, was seeded, or never ran.
    pub transcribe_error: Option<String>,
}

/// Last text-run stats as plain FFI field values, read from the
/// reset-scoped capture accumulator (summed across Stage 2 retries, first
/// attempt's prefix tier preserved) so a case reports its real total cost.
/// The native engine is feature-gated, so the gated read is a
/// statement-level cfg and the fallback below is the only expression in
/// pure builds.
struct TextRunFields {
    prefill_ms: Option<u64>,
    decode_ms: Option<u64>,
    prompt_tokens: Option<u32>,
    generated_tokens: Option<u32>,
    prefix_cache_hit: Option<bool>,
    prefix_cache_source: Option<String>,
}

fn last_text_run_fields() -> TextRunFields {
    #[cfg(feature = "native")]
    if let Some(t) = essencia_inference::native_llama::last_capture_text_run_telemetry() {
        return TextRunFields {
            prefill_ms: Some(t.prefill_ms),
            decode_ms: Some(t.decode_ms),
            prompt_tokens: Some(t.prompt_tokens as u32),
            generated_tokens: Some(t.generated_tokens as u32),
            prefix_cache_hit: Some(t.prefix_cache_hit),
            prefix_cache_source: t.prefix_cache_source.map(str::to_owned),
        };
    }
    TextRunFields {
        prefill_ms: None,
        decode_ms: None,
        prompt_tokens: None,
        generated_tokens: None,
        prefix_cache_hit: None,
        prefix_cache_source: None,
    }
}

/// Clear both debug telemetry snapshots (text-run stats and Stage 1
/// gate metadata) so a harness run reads only its own numbers.
#[uniffi::export]
pub fn reset_debug_run_telemetry() {
    #[cfg(feature = "native")]
    essencia_inference::native_llama::reset_text_run_telemetry();
    essencia_inference::pipeline::reset_pipeline_telemetry();
}

/// Read the latest debug telemetry snapshot. Never fails; missing
/// stages report `None` honestly.
#[uniffi::export]
pub fn last_debug_run_telemetry() -> DebugRunTelemetryFfi {
    let text = last_text_run_fields();
    let pipeline = essencia_inference::pipeline::last_pipeline_telemetry();
    DebugRunTelemetryFfi {
        prefill_ms: text.prefill_ms,
        decode_ms: text.decode_ms,
        prompt_tokens: text.prompt_tokens,
        generated_tokens: text.generated_tokens,
        prefix_cache_hit: text.prefix_cache_hit,
        prefix_cache_source: text.prefix_cache_source,
        stage2_attempts: pipeline.as_ref().map(|p| p.stage2_attempts),
        screen_type: pipeline.as_ref().and_then(|p| p.screen_type.clone()),
        discard_reason: pipeline.as_ref().and_then(|p| p.discard_reason.clone()),
        ocr_chars: pipeline.as_ref().and_then(|p| p.ocr_chars),
        ocr_seeded_whisper: pipeline.as_ref().map(|p| p.ocr_seeded_whisper),
        tape_kind: pipeline.as_ref().and_then(|p| p.tape_kind.clone()),
        classify_failed_open: pipeline.as_ref().is_some_and(|p| p.classify_failed_open),
        reduce_error: pipeline.as_ref().and_then(|p| p.reduce_error.clone()),
        transcribe_error: pipeline.as_ref().and_then(|p| p.transcribe_error.clone()),
    }
}

/// Point the inference disk tier (SYSTEM_PROMPT prefix snapshot,
/// `cacheDir/prefix_cache/<key>.bin`) at `path`. Empty string clears it
/// (RAM-only behavior). Invisible + automatic: no UI, no capture-logic
/// change — the native engine saves/restores snapshots under the hood.
#[uniffi::export]
pub fn set_prefix_cache_dir(path: String) {
    let _ = guard_inference_call("prefix cache setting panicked", || {
        #[cfg(feature = "native")]
        essencia_inference::native_llama::set_prefix_cache_dir(if path.is_empty() {
            None
        } else {
            Some(std::path::PathBuf::from(path))
        });
        #[cfg(not(feature = "native"))]
        let _ = &path;
        Ok(())
    });
}

/// Debug reset hook (DEBUG_CAPTURE `clear_cache` only): wipes the RAM
/// prefix snapshot AND every `.bin`/`.tmp` file under the configured
/// cache dir. Deliberately separate from `unloadProcessingEngine`,
/// which is RAM-only so the 120 s idle unload preserves the disk
/// snapshot for instant reload.
#[uniffi::export]
pub fn clear_prefix_cache() {
    let _ = guard_inference_call("prefix cache reset panicked", || {
        #[cfg(feature = "native")]
        essencia_inference::native_llama::clear_prefix_cache();
        Ok(())
    });
}

/// Cooperative cancel of the running capture-processing engine (the
/// Capture Inspector's Stop): bumps the process-wide cancel generation
/// so the resident llama.cpp decode loop halts at its next step and the
/// transport's DB writes are skipped for the run in flight. Additive and
/// argument-free — the existing ABI is untouched. Never an error, safe
/// with nothing running, and it keeps the resident engine + KV cache
/// healthy (no unload, no context teardown).
#[uniffi::export]
pub fn cancel_processing_engine() {
    essencia_inference::cancel::request_cancel();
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
    /// Decode (token-generation) thread count.
    threads: u32,
    /// Prefill/batch thread count (vision encoder + whisper); 0 =
    /// fall back to `threads` at use sites.
    threads_batch: u32,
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
            if self.threads_batch > 0 {
                backend.threads_batch = self.threads_batch;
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

    fn transcribe(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
    ) -> Result<String, essencia_inference::InferenceError> {
        if self.speech_model_path.is_empty() {
            return Err(essencia_inference::InferenceError::Unavailable(
                "no speech model selected".to_owned(),
            ));
        }
        // Whisper stays on full prefill cores: calibrating LLM decode
        // down (e.g. 2 threads) must never throttle transcription.
        whisper_facade_transcribe(
            &self.speech_model_path,
            wav_path,
            self.threads_batch.max(self.threads),
            initial_prompt,
        )
    }

    /// Meeting Mode (ADR-0111 Phase 1): windowed facade transcription with
    /// cooperative cancel + per-window progress through the observer.
    fn transcribe_with_hooks(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
        observer: &mut dyn essencia_inference::PipelineObserver,
    ) -> Result<String, essencia_inference::InferenceError> {
        if self.speech_model_path.is_empty() {
            return Err(essencia_inference::InferenceError::Unavailable(
                "no speech model selected".to_owned(),
            ));
        }
        whisper_facade_transcribe_chunked(
            &self.speech_model_path,
            wav_path,
            self.threads_batch.max(self.threads),
            initial_prompt,
            observer,
        )
    }
}

pub(crate) fn make_backend(
    text_model_path: &str,
    text_threads: u32,
    text_threads_batch: u32,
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
        threads_batch: text_threads_batch,
        #[cfg(feature = "native")]
        n_ctx,
        #[cfg(feature = "native")]
        max_tokens,
    })
}

/// Error surface for the external-engine bridge. Declared in THIS
/// component on purpose: a foreign trait returning `CoreError`
/// (owned by `essencia-core`) makes uniffi 0.33 emit a callback
/// scaffold whose `lowerError` lambda returns the core package's
/// `RustBuffer.ByValue` against this package's helper — two distinct
/// classes, uncompilable. Same shape as `CoreError` (secret-free
/// `Failure{text}`); the bridge maps it onto
/// `InferenceError::Unavailable` for the pipeline. Manual Display/
/// Error impls (no thiserror dep in this crate).
#[derive(Debug, uniffi::Error)]
pub enum InferenceFfiError {
    /// Any external-engine failure, human-readable and secret-free.
    Failure {
        /// What went wrong.
        text: String,
    },
}

impl std::fmt::Display for InferenceFfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Failure { text } => f.write_str(text),
        }
    }
}

impl std::error::Error for InferenceFfiError {}

/// Embedding model family for the GGUF embedder (ADR-0109 §2); mirrors
/// `essencia_inference::EmbeddingProfile` across the UniFFI boundary.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum EmbeddingProfileFfi {
    /// `multilingual-e5-small` family (`query: ` / `passage: ` prefixes).
    E5,
    /// EmbeddingGemma family (`task: search result | query: ` /
    /// `title: none | text: ` prefixes).
    EmbeddingGemma,
}

impl From<EmbeddingProfileFfi> for essencia_inference::EmbeddingProfile {
    fn from(profile: EmbeddingProfileFfi) -> Self {
        match profile {
            EmbeddingProfileFfi::E5 => Self::E5,
            EmbeddingProfileFfi::EmbeddingGemma => Self::EmbeddingGemma,
        }
    }
}

/// Embeds one text with the optional GGUF embedder (ADR-0109 §2): applies
/// the profile's asymmetric query/document prefix, truncates to
/// `target_dims`, and L2-normalizes. `threads` clamps to 1..=16 inside the
/// runner. The text never reaches logs or errors (secret-free contract);
/// a missing model file, a pure build, or an engine panic all surface as an
/// honest [`InferenceFfiError::Failure`] so hybrid search can fall back to
/// expanded FTS5 — a vector is never fabricated.
#[uniffi::export]
pub fn embed_text(
    model_path: String,
    profile: EmbeddingProfileFfi,
    is_query: bool,
    text: String,
    target_dims: u32,
    threads: u32,
) -> Result<Vec<f32>, InferenceFfiError> {
    guard_inference_call("embedding engine panicked", || {
        run_embed(&model_path, profile, is_query, &text, target_dims, threads)
    })
}

#[cfg(feature = "native")]
fn run_embed(
    model_path: &str,
    profile: EmbeddingProfileFfi,
    is_query: bool,
    text: &str,
    target_dims: u32,
    threads: u32,
) -> Result<Vec<f32>, InferenceFfiError> {
    essencia_inference::native_embed::embed_text(
        model_path,
        profile.into(),
        is_query,
        text,
        target_dims as usize,
        threads as i32,
    )
    .map_err(|err| InferenceFfiError::Failure {
        text: err.to_string(),
    })
}

#[cfg(not(feature = "native"))]
fn run_embed(
    model_path: &str,
    profile: EmbeddingProfileFfi,
    is_query: bool,
    text: &str,
    target_dims: u32,
    threads: u32,
) -> Result<Vec<f32>, InferenceFfiError> {
    let _ = (model_path, profile, is_query, text, target_dims, threads);
    Err(InferenceFfiError::Failure {
        text: "native embedding engine not compiled into this build".to_string(),
    })
}

/// Drops the resident embedding model, freeing RAM for the next engine
/// (ADR-0109 §4 handoff). No-op in pure builds; never fails.
#[uniffi::export]
pub fn unload_embedding_engine() {
    let _ = guard_inference_call("embedding engine unload panicked", || {
        #[cfg(feature = "native")]
        essencia_inference::native_embed::unload_embedding_engine();
        Ok(())
    });
}

/// One prior question/answer pair of the ephemeral Ask Vault session
/// (ADR-0109 §5; local-only, never synced). Mirrors
/// `essencia_inference::AskTurn` across the UniFFI boundary.
#[derive(Clone, Debug, uniffi::Record)]
pub struct AskTurnFfi {
    pub question: String,
    pub answer: String,
}

/// One retrieved capture as a grounded Ask context block: `[n] Title
/// (date)` plus its text. Mirrors `essencia_inference::AskCaptureContext`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct AskCaptureContextFfi {
    pub title: String,
    pub date: Option<String>,
    pub text: String,
}

/// One retrieved task as a grounded Ask context block: `[Tn] Title
/// (due ...)`. Mirrors `essencia_inference::AskTaskContext`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct AskTaskContextFfi {
    pub title: String,
    pub due: Option<String>,
}

/// The rendered grounded Ask prompt (system grounding rules + the
/// budgeted user turn). Mirrors `essencia_inference::AskPrompt`.
#[derive(Clone, Debug, uniffi::Record)]
pub struct AskPromptFfi {
    pub system_prompt: String,
    pub user_prompt: String,
    /// 0-based indices of the captures actually rendered inside the
    /// char budget (T32; citation number = index + 1). The shell
    /// filters its source list / citation validation to these — a
    /// budget-dropped tail item was never shown to the model.
    pub rendered_capture_indices: Vec<u32>,
    /// Same contract for tasks (citation `[T{index + 1}]`).
    pub rendered_task_indices: Vec<u32>,
}

/// Builds the grounded Ask Vault prompt (ADR-0109 §5) with the pure
/// Rust budgeter: <= 5 captures (`[1]`..`[5]`), <= 5 tasks
/// (`[T1]`..`[T5]`), the last 2 prior turns, UTF-8-safe truncation
/// inside `max_context_chars` (pass [`essencia_inference`]'s Lite /
/// Standard budgets). Pure on every build — no engine involved.
#[uniffi::export]
pub fn build_ask_prompt(
    question: String,
    captures: Vec<AskCaptureContextFfi>,
    tasks: Vec<AskTaskContextFfi>,
    turns: Vec<AskTurnFfi>,
    max_context_chars: u32,
) -> AskPromptFfi {
    let captures: Vec<essencia_inference::AskCaptureContext> = captures
        .into_iter()
        .map(|capture| essencia_inference::AskCaptureContext {
            title: capture.title,
            date: capture.date,
            text: capture.text,
        })
        .collect();
    let tasks: Vec<essencia_inference::AskTaskContext> = tasks
        .into_iter()
        .map(|task| essencia_inference::AskTaskContext {
            title: task.title,
            due: task.due,
        })
        .collect();
    let turns: Vec<essencia_inference::AskTurn> = turns
        .into_iter()
        .map(|turn| essencia_inference::AskTurn {
            question: turn.question,
            answer: turn.answer,
        })
        .collect();
    let prompt = essencia_inference::build_ask_prompt(
        &question,
        &captures,
        &tasks,
        &turns,
        max_context_chars as usize,
    );
    AskPromptFfi {
        system_prompt: prompt.system_prompt,
        user_prompt: prompt.user_prompt,
        rendered_capture_indices: prompt
            .rendered_capture_indices
            .iter()
            .map(|index| *index as u32)
            .collect(),
        rendered_task_indices: prompt
            .rendered_task_indices
            .iter()
            .map(|index| *index as u32)
            .collect(),
    }
}

/// Inline `[n]` citations of one reply (ADR-0109 §5 Sources chips):
/// unique, ascending, only `1..=max_index`; `[Tn]` task citations and
/// out-of-range numbers never enter the list. Pure on every build.
#[uniffi::export]
pub fn extract_cited_indices(reply: String, max_index: u32) -> Vec<u32> {
    essencia_inference::extract_cited_indices(&reply, max_index as usize)
        .into_iter()
        .map(|index| index as u32)
        .collect()
}

/// Whether the question carries a temporal/due hint (ADR-0109 §5):
/// the shell merges upcoming tasks into the retrieval when true. Pure
/// on every build; word-boundary matched (no compound false positives).
#[uniffi::export]
pub fn has_temporal_hint(question: String) -> bool {
    essencia_inference::has_temporal_hint(&question)
}

/// Shell-side token sink for [`stream_ask_llama`]: called per decoded
/// text piece on the engine thread — never block inside it. Returning
/// `false` cancels the rest of the stream; generation halts cleanly
/// and returns the partial text (cancellation is never an error).
#[uniffi::export(with_foreign)]
pub trait AskTokenCallback: Send + Sync {
    /// One decoded text piece; `false` stops the stream.
    fn on_token(&self, piece: String) -> bool;
}

/// Streams one grounded Ask Vault turn on the linked llama.cpp engine
/// (ADR-0109 §5): renders the ChatML prompt (thinking off, matching the
/// LiteRT bridge's pinned `enableThinking = false`), reuses the
/// resident engine cache, and pushes each token through [AskTokenCallback].
/// A mid-stream `false` returns the partial text as `Ok`; engine failure
/// and pure builds surface as an honest [`InferenceFfiError::Failure`] —
/// an answer is never fabricated. The question/answer text never reaches
/// logs or errors (secret-free contract).
/// Runtime knobs for one [`stream_ask_llama`] call (`0` falls back to
/// `LlamaConfig::default()` so calibrated split-thread configs flow
/// cleanly across UniFFI without `too_many_arguments`).
#[derive(Clone, Copy, Debug, uniffi::Record)]
pub struct AskRuntimeConfigFfi {
    pub threads: u32,
    pub threads_batch: u32,
    pub n_ctx: u32,
    pub max_tokens: u32,
    pub temperature: f32,
}

#[uniffi::export]
pub fn stream_ask_llama(
    model_path: String,
    system_prompt: String,
    user_prompt: String,
    config: AskRuntimeConfigFfi,
    callback: Arc<dyn AskTokenCallback>,
) -> Result<String, InferenceFfiError> {
    guard_inference_call("ask engine panicked", || {
        run_stream_ask(&model_path, &system_prompt, &user_prompt, config, &callback)
    })
}

#[cfg(feature = "native")]
fn run_stream_ask(
    model_path: &str,
    system_prompt: &str,
    user_prompt: &str,
    config: AskRuntimeConfigFfi,
    callback: &Arc<dyn AskTokenCallback>,
) -> Result<String, InferenceFfiError> {
    let prompt = essencia_inference::prompt::build_chat_prompt_with_reasoning(
        system_prompt,
        user_prompt,
        false,
        false,
    );
    let defaults = essencia_inference::native_llama::LlamaConfig::default();
    let llama_config = essencia_inference::native_llama::LlamaConfig {
        threads: if config.threads == 0 {
            defaults.threads
        } else {
            config.threads
        },
        threads_batch: if config.threads_batch == 0 {
            defaults.threads_batch
        } else {
            config.threads_batch
        },
        n_ctx: if config.n_ctx == 0 {
            defaults.n_ctx
        } else {
            config.n_ctx
        },
        max_tokens: config.max_tokens.max(1),
        ..defaults
    };
    let mut bridge = |piece: &str| callback.on_token(piece.to_owned());
    essencia_inference::native_llama::stream_text_with_callback(
        model_path,
        &prompt,
        &llama_config,
        config.temperature,
        &mut bridge,
    )
    .map_err(|err| InferenceFfiError::Failure {
        text: err.to_string(),
    })
}

#[cfg(not(feature = "native"))]
fn run_stream_ask(
    model_path: &str,
    system_prompt: &str,
    user_prompt: &str,
    config: AskRuntimeConfigFfi,
    callback: &Arc<dyn AskTokenCallback>,
) -> Result<String, InferenceFfiError> {
    let _ = (model_path, system_prompt, user_prompt, config, callback);
    Err(InferenceFfiError::Failure {
        text: "native ask engine not compiled into this build".to_string(),
    })
}

/// Kotlin-hosted text engine (experimental LiteRT-LM bridge): the
/// shell implements this foreign trait over its LiteRT-LM driver.
/// Every prompt stage (vision gate, extraction, retries) still runs
/// through `pipeline.rs`/`extraction.rs` unchanged — only the raw
/// generation call crosses into Kotlin. `release` is the mutual-
/// exclusion hook: the pipeline calls it before whisper loads so the
/// two engines never hold model RAM at the same time.
#[uniffi::export(with_foreign)]
pub trait ExternalLlmDriver: Send + Sync {
    /// One raw generation for an already mode-resolved prompt stage.
    /// Failures travel as [`InferenceFfiError`] (secret-free).
    fn generate(
        &self,
        system_prompt: String,
        user_text: String,
        image_path: Option<String>,
        max_tokens: u32,
        temperature: f32,
        enable_reasoning: bool,
    ) -> Result<String, InferenceFfiError>;

    /// Free the external engine's model memory before the speech
    /// stage runs (RAM mutual-exclusion rule).
    fn release(&self);
}

/// Per-call generation cap when the pipeline sets no stage cap
/// (reasoning-on extraction): the mobile default reply length.
const EXTERNAL_DEFAULT_MAX_TOKENS: u32 = 1024;

/// Backend adapter pairing the Kotlin [`ExternalLlmDriver`] with the
/// whisper facade for speech. Reuses 100% of the pure pipeline:
/// `extract` delegates the generation call, `transcribe` releases the
/// external engine first, then runs the same facade transcription as
/// [`CombinedBackend`].
pub struct ExternalBackend {
    driver: Arc<dyn ExternalLlmDriver>,
    speech_model_path: String,
    threads: u32,
}

impl ExternalBackend {
    pub fn new(
        driver: Arc<dyn ExternalLlmDriver>,
        speech_model_path: String,
        threads: u32,
    ) -> Self {
        Self {
            driver,
            speech_model_path,
            threads,
        }
    }
}

impl essencia_inference::InferenceBackend for ExternalBackend {
    fn extract(
        &mut self,
        request: &essencia_inference::ExtractionRequest,
    ) -> Result<String, essencia_inference::InferenceError> {
        let max_tokens = request
            .max_tokens_cap
            .unwrap_or(EXTERNAL_DEFAULT_MAX_TOKENS);
        self.driver
            .generate(
                request.system_prompt.clone(),
                request.user_text.clone(),
                request.image_path.clone(),
                max_tokens,
                request.temperature,
                request.enable_reasoning,
            )
            // Engine-level failure (init/JNI): honest `Unavailable` —
            // the pipeline's deterministic fallback applies, never a
            // fabricated reply.
            .map_err(|e| {
                essencia_inference::InferenceError::Unavailable(format!(
                    "external engine failed: {e}"
                ))
            })
    }

    fn transcribe(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
    ) -> Result<String, essencia_inference::InferenceError> {
        // RAM mutual exclusion: the external text engine lets go of
        // its model memory BEFORE whisper loads its own context.
        self.driver.release();
        // Honest "no model selected" (same check as CombinedBackend):
        // the pipeline's deterministic fallback applies and the Kotlin
        // notice layer can point at the real fix (install Whisper),
        // instead of blaming the text engine for silence.
        if self.speech_model_path.is_empty() {
            return Err(essencia_inference::InferenceError::Unavailable(
                "no speech model selected".to_owned(),
            ));
        }
        whisper_facade_transcribe(
            &self.speech_model_path,
            wav_path,
            self.threads,
            initial_prompt,
        )
    }

    /// Meeting Mode (ADR-0111 Phase 1): same RAM hand-off, then windowed
    /// facade transcription with cancel + progress hooks.
    fn transcribe_with_hooks(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
        observer: &mut dyn essencia_inference::PipelineObserver,
    ) -> Result<String, essencia_inference::InferenceError> {
        self.driver.release();
        if self.speech_model_path.is_empty() {
            return Err(essencia_inference::InferenceError::Unavailable(
                "no speech model selected".to_owned(),
            ));
        }
        whisper_facade_transcribe_chunked(
            &self.speech_model_path,
            wav_path,
            self.threads,
            initial_prompt,
            observer,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use essencia_inference::InferenceBackend;
    use std::sync::Mutex;

    /// Mock driver recording every cross-boundary call, so the
    /// delegation + release-before-transcribe contract is proven
    /// on the JVM-free host without any native engine.
    struct MockExternalDriver {
        events: Arc<Mutex<Vec<String>>>,
    }

    impl ExternalLlmDriver for MockExternalDriver {
        fn generate(
            &self,
            system_prompt: String,
            user_text: String,
            image_path: Option<String>,
            max_tokens: u32,
            _temperature: f32,
            _enable_reasoning: bool,
        ) -> Result<String, InferenceFfiError> {
            self.events.lock().unwrap().push(format!(
                "generate:{system_prompt}|{user_text}|{}|{max_tokens}",
                image_path.unwrap_or_default(),
            ));
            Ok("{\"title\":\"Mock\",\"summary\":\"s\",\"tags\":[],\"extracted_tasks\":[],\"due_text\":null}".to_owned())
        }

        fn release(&self) {
            self.events.lock().unwrap().push("release".to_owned());
        }
    }

    fn mock_backend(speech_model_path: &str) -> (Arc<Mutex<Vec<String>>>, ExternalBackend) {
        let events: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        let driver = Arc::new(MockExternalDriver {
            events: Arc::clone(&events),
        });
        let backend = ExternalBackend::new(driver, speech_model_path.to_owned(), 0);
        (events, backend)
    }

    /// The external bridge must delegate `extract()` verbatim to the
    /// Kotlin driver (prompt text, image path, and the stage cap all
    /// travel unchanged) and hand the raw reply back for parsing.
    #[test]
    fn external_backend_extract_delegates_to_driver() {
        let (events, mut backend) = mock_backend("");
        let request = essencia_inference::ExtractionRequest {
            system_prompt: "SYS".to_owned(),
            user_text: "USER".to_owned(),
            image_path: Some("/tmp/shot.png".to_owned()),
            extended: false,
            temperature: 0.1,
            enable_reasoning: false,
            enforce_grammar: false,
            max_tokens_cap: Some(512),
        };
        let reply = backend.extract(&request).expect("driver reply");
        assert!(reply.contains("\"title\":\"Mock\""));
        let recorded = events.lock().unwrap();
        assert_eq!(recorded.as_slice(), ["generate:SYS|USER|/tmp/shot.png|512"],);
    }

    /// RAM mutual exclusion: `transcribe()` must call the driver's
    /// `release()` hook BEFORE touching whisper. On the host the
    /// whisper facade is absent, so the transcription itself fails —
    /// the recorded `release` is the ordering proof.
    #[test]
    fn external_backend_transcribe_releases_driver_before_whisper() {
        let (events, mut backend) = mock_backend("/nonexistent/speech.bin");
        let result = backend.transcribe("/nonexistent.wav", None);
        assert!(result.is_err(), "host whisper facade must be unavailable");
        let recorded = events.lock().unwrap();
        assert_eq!(recorded.as_slice(), ["release"]);
    }

    /// An empty speech-model path is the same honest `Unavailable`
    /// class as [`CombinedBackend`] (the pipeline records it as
    /// "no_speech_model" and the notice layer points at the fix), and
    /// the driver is still released first (RAM rule).
    #[test]
    fn external_backend_transcribe_without_speech_model_is_unavailable() {
        let (events, mut backend) = mock_backend("");
        let err = backend
            .transcribe("/nonexistent.wav", None)
            .expect_err("empty speech model must be unavailable");
        assert!(
            matches!(err, essencia_inference::InferenceError::Unavailable(_)),
            "expected Unavailable, got {err:?}"
        );
        assert!(err.to_string().contains("no speech model selected"));
        let recorded = events.lock().unwrap();
        assert_eq!(recorded.as_slice(), ["release"]);
    }

    /// The debug telemetry getters must be honest: after a reset with
    /// no run in between, every field reports `None` — the harness
    /// never reads fabricated numbers for stages that did not run.
    #[test]
    fn debug_run_telemetry_reset_is_honest() {
        reset_debug_run_telemetry();
        let telemetry = last_debug_run_telemetry();
        assert_eq!(telemetry.prefill_ms, None);
        assert_eq!(telemetry.decode_ms, None);
        assert_eq!(telemetry.prompt_tokens, None);
        assert_eq!(telemetry.generated_tokens, None);
        assert_eq!(telemetry.prefix_cache_hit, None);
        assert_eq!(telemetry.prefix_cache_source, None);
        assert_eq!(telemetry.stage2_attempts, None);
        assert_eq!(telemetry.screen_type, None);
        assert_eq!(telemetry.discard_reason, None);
        assert_eq!(telemetry.ocr_chars, None);
        assert_eq!(telemetry.ocr_seeded_whisper, None);
        assert_eq!(telemetry.tape_kind, None);
        assert!(!telemetry.classify_failed_open);
        assert_eq!(telemetry.reduce_error, None);
        assert_eq!(telemetry.transcribe_error, None);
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

    /// ADR-0109 §2: the embedding bridge fails honestly when the model
    /// file is missing (and, in pure builds, when no native engine is
    /// compiled) — it never fabricates a vector, so hybrid search can
    /// fall back to expanded FTS5. Also proves the unload hook is a safe
    /// no-op on both sides.
    #[test]
    fn embed_text_missing_model_fails_honestly() {
        unload_embedding_engine();
        let result = embed_text(
            "/nonexistent/embedding.gguf".to_string(),
            EmbeddingProfileFfi::E5,
            false,
            "root canal filling".to_string(),
            256,
            4,
        );
        assert!(result.is_err());
        let failure = result.err().unwrap();
        assert!(!failure.to_string().is_empty());
    }

    /// ADR-0109 §5: the grounded prompt bridge is pure — the same
    /// budget and grounding contract on every build, no engine needed.
    #[test]
    fn build_ask_prompt_bridge_is_pure_and_grounded() {
        let prompt = build_ask_prompt(
            "What did I note about the dentist?".to_string(),
            vec![AskCaptureContextFfi {
                title: "Root canal".to_string(),
                date: Some("2026-12-20".to_string()),
                text: "Filling scheduled Tuesday".to_string(),
            }],
            vec![AskTaskContextFfi {
                title: "Call clinic".to_string(),
                due: None,
            }],
            vec![],
            6_400,
        );
        assert!(
            prompt
                .system_prompt
                .contains("ONLY the numbered vault items")
        );
        assert!(prompt.user_prompt.contains("[1] Root canal (2026-12-20)"));
        assert!(prompt.user_prompt.contains("[T1] Call clinic"));
        // T32: both blocks fit the Standard budget and report rendered.
        assert_eq!(prompt.rendered_capture_indices, vec![0]);
        assert_eq!(prompt.rendered_task_indices, vec![0]);
        assert!(
            prompt
                .user_prompt
                .contains("Question: What did I note about the dentist?")
        );
    }

    /// ADR-0109 §5: the citation and temporal-hint bridges mirror the
    /// pure Rust semantics exactly (bounds, dedupe, word boundaries).
    #[test]
    fn citation_and_temporal_bridges_match_pure_semantics() {
        assert_eq!(
            extract_cited_indices("Yes [1] and [2], again [1] and [9]".to_string(), 5),
            vec![1, 2]
        );
        assert!(has_temporal_hint("what is due tomorrow".to_string()));
        assert!(!has_temporal_hint("validate the form".to_string()));
    }

    struct NoopTokenCallback;

    impl AskTokenCallback for NoopTokenCallback {
        fn on_token(&self, _piece: String) -> bool {
            true
        }
    }

    /// ADR-0109 §5: the streaming bridge fails honestly without a model
    /// file (and in pure builds without the native engine) — it never
    /// fabricates answer text.
    #[test]
    fn stream_ask_llama_missing_model_fails_honestly() {
        let result = stream_ask_llama(
            "/nonexistent/ask.gguf".to_string(),
            "SYS".to_string(),
            "USER".to_string(),
            AskRuntimeConfigFfi {
                threads: 2,
                threads_batch: 4,
                n_ctx: 2048,
                max_tokens: 64,
                temperature: 0.1,
            },
            Arc::new(NoopTokenCallback),
        );
        assert!(result.is_err());
        let failure = result.err().unwrap();
        assert!(!failure.to_string().is_empty());
    }

    /// ADR-0101 robustness follow-up: a native panic escaping into JNI
    /// aborts the whole process, so every inference entry point runs
    /// under the guard. It must return the typed failure carrying the
    /// panic reason, pass healthy results through untouched, and contain
    /// panics for the best-effort (never-fails) entry points too.
    #[test]
    fn inference_guard_turns_panics_into_typed_failures() {
        let panicked: Result<u32, InferenceFfiError> =
            guard_inference_call("embedding engine panicked", || panic!("ggml shader assert"));
        let text = match panicked {
            Ok(value) => panic!("a panicking engine call must fail, got {value}"),
            Err(error) => error.to_string(),
        };
        assert!(text.starts_with("embedding engine panicked"), "got {text}");
        assert!(text.contains("ggml shader assert"), "got {text}");
        let healthy: Result<u32, InferenceFfiError> =
            guard_inference_call("embedding engine panicked", || Ok(7));
        assert_eq!(healthy.unwrap(), 7);
        let contained = guard_inference_call(
            "engine pre-warm panicked",
            || -> Result<(), InferenceFfiError> { panic!("warm boom") },
        );
        assert!(contained.is_err());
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
        let mut backend = make_backend("", 0, 0, &model, "", 0, 0);
        let text = backend
            .transcribe(&wav, None)
            .expect("facade transcription");
        eprintln!("facade transcript: {text:?}");
        assert!(
            text.contains("fellow Americans"),
            "unexpected transcript: {text}"
        );
    }
}
