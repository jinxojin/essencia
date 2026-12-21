//! On-device inference bridge (ADR-0008/0011): the combined
//! llama/whisper backend plus the engine pre-warm shared by the
//! service-side and handle-side warm entry points. Also hosts the
//! experimental external-engine bridge: a Kotlin-implemented
//! [`ExternalLlmDriver`] (LiteRT-LM) plugged into the same
//! `pipeline.rs`/`extraction.rs` stages, with whisper kept as the
//! universal audio engine.

use std::path::Path;
use std::sync::Arc;

use crate::whisper_dlopen::{whisper_facade_transcribe, whisper_facade_warm};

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
    warm_engine_paths(&text_model_path, &speech_model_path);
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
        ocr_seeded_whisper: pipeline.map(|p| p.ocr_seeded_whisper),
    }
}

/// Point the inference disk tier (SYSTEM_PROMPT prefix snapshot,
/// `cacheDir/prefix_cache/<key>.bin`) at `path`. Empty string clears it
/// (RAM-only behavior). Invisible + automatic: no UI, no capture-logic
/// change — the native engine saves/restores snapshots under the hood.
#[uniffi::export]
pub fn set_prefix_cache_dir(path: String) {
    #[cfg(feature = "native")]
    essencia_inference::native_llama::set_prefix_cache_dir(if path.is_empty() {
        None
    } else {
        Some(std::path::PathBuf::from(path))
    });
    #[cfg(not(feature = "native"))]
    let _ = path;
}

/// Debug reset hook (DEBUG_CAPTURE `clear_cache` only): wipes the RAM
/// prefix snapshot AND every `.bin`/`.tmp` file under the configured
/// cache dir. Deliberately separate from `unloadProcessingEngine`,
/// which is RAM-only so the 120 s idle unload preserves the disk
/// snapshot for instant reload.
#[uniffi::export]
pub fn clear_prefix_cache() {
    #[cfg(feature = "native")]
    essencia_inference::native_llama::clear_prefix_cache();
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
        whisper_facade_transcribe(
            &self.speech_model_path,
            wav_path,
            self.threads,
            initial_prompt,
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
