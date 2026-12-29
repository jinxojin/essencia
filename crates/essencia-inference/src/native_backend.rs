//! Combined [`InferenceBackend`] over the native engines.
//!
//! Engines are loaded per call (mmap-backed) and therefore never
//! co-resident — the mutually-exclusive discipline from the X0D4N
//! reference study, achieved by construction. A vision request
//! runs the multimodal engine when a projector is configured
//! (slice 5); without one it is rejected with `Rejected` so the
//! pipeline's degraded ladder falls through to its text-only
//! attempt — never silently answered without the image.

use crate::extraction::InferenceError;
use crate::pipeline::InferenceBackend;
use crate::prompt::ExtractionRequest;

/// Native on-device backend (ADR-0008). Model paths are the files the
/// registry selected (pack or custom import); `None` for a task means
/// honestly unavailable for that task.
#[derive(Debug, Clone)]
pub struct NativeBackend {
    pub text_model: Option<String>,
    /// Multimodal projector (mmproj GGUF) paired with `text_model`
    /// for vision attempts; `None` keeps vision honestly rejected.
    pub vision_projector: Option<String>,
    pub speech_model: Option<String>,
    /// Decode (token-generation) thread count.
    pub threads: u32,
    /// Prefill/batch thread count (vision encoder + whisper stay on
    /// full prefill cores even when decode is calibrated lower).
    pub threads_batch: u32,
    pub gpu_layers: i32,
    pub n_ctx: u32,
    pub max_tokens: u32,
}

/// Offered context sizes (ADR-0084); unknown values fall back to
/// the 4096 default the engine always used.
pub fn clamp_n_ctx(value: u32) -> u32 {
    match value {
        4096 | 8192 | 16384 => value,
        _ => 4096,
    }
}

/// Offered reply lengths (ADR-0084); unknown values fall back to
/// the 1024 default.
pub fn clamp_max_tokens(value: u32) -> u32 {
    match value {
        512 | 1024 | 2048 => value,
        _ => 1024,
    }
}

impl Default for NativeBackend {
    fn default() -> Self {
        Self {
            text_model: None,
            vision_projector: None,
            speech_model: None,
            threads: 4,
            threads_batch: 4,
            gpu_layers: 0,
            n_ctx: 4096,
            max_tokens: 1024,
        }
    }
}

impl NativeBackend {
    pub fn new(text_model: Option<String>, speech_model: Option<String>) -> Self {
        Self {
            text_model,
            speech_model,
            ..Self::default()
        }
    }
}

/// Attach the JSON grammar only on explicit retry (`enforce_grammar`) for
/// strict extended, thinking-off attempts. Avoiding the 248k-vocab grammar
/// scan on the initial happy-path attempt keeps mobile CPU decode fast,
/// while malformed JSON is still deterministically repaired on retry.
pub fn schema_for_request(request: &ExtractionRequest) -> Option<&'static str> {
    if request.enforce_grammar && request.extended && !request.enable_reasoning {
        crate::prompt::json_schema_for_system_prompt(&request.system_prompt)
    } else {
        None
    }
}

/// Apply an optional per-stage token cap to the backend's configured budget.
pub fn effective_max_tokens(configured: u32, stage_cap: Option<u32>) -> u32 {
    match stage_cap {
        Some(cap) => configured.min(cap),
        None => configured,
    }
}

impl InferenceBackend for NativeBackend {
    fn extract(&mut self, request: &ExtractionRequest) -> Result<String, InferenceError> {
        #[cfg(feature = "native-llama")]
        if let Some(image_path) = request.image_path.as_deref() {
            let Some(projector) = self.vision_projector.as_deref() else {
                // No projector selected: reject so the pipeline ladder
                // degrades to its text-only attempt (ADR-0008 slice 5).
                return Err(InferenceError::Rejected(
                    "no vision projector selected".to_owned(),
                ));
            };
            let Some(model) = self.text_model.as_deref() else {
                return Err(InferenceError::Unavailable(
                    "no text model selected".to_owned(),
                ));
            };
            let prompt = crate::prompt::build_chat_prompt_with_reasoning(
                &request.system_prompt,
                &request.user_text,
                true,
                request.enable_reasoning,
            );
            let config = crate::native_llama::LlamaConfig {
                n_ctx: self.n_ctx,
                threads: self.threads,
                threads_batch: self.threads_batch,
                gpu_layers: self.gpu_layers,
                max_tokens: effective_max_tokens(self.max_tokens, request.max_tokens_cap),
            };
            let schema = schema_for_request(request);
            let options = crate::native_llama::DecodeOptions {
                schema,
                stop_on_json_close: !request.enable_reasoning,
                deadline: Some(
                    std::time::Instant::now() + crate::native_llama::DEFAULT_CPU_DECODE_TIMEOUT,
                ),
            };
            return crate::native_llama::generate_with_image_with_options(
                model,
                projector,
                image_path,
                &prompt,
                &config,
                request.temperature,
                options,
            );
        }
        #[cfg(not(feature = "native-llama"))]
        if request.image_path.is_some() {
            return Err(InferenceError::Rejected(
                "vision (mtmd) engine not compiled into this build".to_owned(),
            ));
        }
        #[cfg(feature = "native-llama")]
        {
            let Some(model) = self.text_model.as_deref() else {
                return Err(InferenceError::Unavailable(
                    "no text model selected".to_owned(),
                ));
            };
            let prompt = crate::prompt::build_chat_prompt_with_reasoning(
                &request.system_prompt,
                &request.user_text,
                false,
                request.enable_reasoning,
            );
            let config = crate::native_llama::LlamaConfig {
                n_ctx: self.n_ctx,
                threads: self.threads,
                threads_batch: self.threads_batch,
                gpu_layers: self.gpu_layers,
                max_tokens: effective_max_tokens(self.max_tokens, request.max_tokens_cap),
            };
            let schema = schema_for_request(request);
            let options = crate::native_llama::DecodeOptions {
                schema,
                stop_on_json_close: !request.enable_reasoning,
                deadline: Some(
                    std::time::Instant::now() + crate::native_llama::DEFAULT_CPU_DECODE_TIMEOUT,
                ),
            };
            crate::native_llama::generate_text_with_options(
                model,
                &prompt,
                &config,
                request.temperature,
                options,
            )
        }
        #[cfg(not(feature = "native-llama"))]
        {
            let _ = request;
            Err(InferenceError::Unavailable(
                "text engine not compiled into this build".to_owned(),
            ))
        }
    }

    fn transcribe(
        &mut self,
        wav_path: &str,
        initial_prompt: Option<&str>,
    ) -> Result<String, InferenceError> {
        #[cfg(feature = "native-whisper")]
        {
            let Some(model) = self.speech_model.as_deref() else {
                return Err(InferenceError::Unavailable(
                    "no speech model selected".to_owned(),
                ));
            };
            // Whisper stays on full prefill cores: calibrating LLM
            // decode down (e.g. 2 threads) must never throttle
            // transcription.
            crate::native_whisper::transcribe_wav_file(
                model,
                wav_path,
                self.threads_batch.max(self.threads),
                initial_prompt,
            )
            .and_then(|text| {
                if text.trim().is_empty() {
                    Err(InferenceError::Unavailable(
                        "no speech detected in audio".to_owned(),
                    ))
                } else {
                    Ok(text)
                }
            })
        }
        #[cfg(not(feature = "native-whisper"))]
        {
            let _ = (wav_path, initial_prompt);
            Err(InferenceError::Unavailable(
                "speech engine not compiled into this build".to_owned(),
            ))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::prompt::ExtractionRequest;

    fn request(image: bool) -> ExtractionRequest {
        ExtractionRequest {
            system_prompt: "sys".to_owned(),
            user_text: "hello".to_owned(),
            image_path: image.then(|| "/tmp/shot.png".to_owned()),
            extended: true,
            temperature: 0.1,
            enable_reasoning: false,
            enforce_grammar: false,
            max_tokens_cap: None,
        }
    }

    #[test]
    fn vision_request_is_rejected_not_answered() {
        let mut backend = NativeBackend::default();
        assert!(matches!(
            backend.extract(&request(true)),
            Err(InferenceError::Rejected(_))
        ));
    }

    #[test]
    fn vision_gate_request_degrades_without_projector_and_thinking_off() {
        let mut backend = NativeBackend::default();
        let mut gate_request = request(true);
        gate_request.system_prompt = crate::prompt::VISION_GATE_PROMPT.to_owned();
        gate_request.user_text = crate::prompt::VISION_GATE_USER_PROMPT.to_owned();
        gate_request.enable_reasoning = false;
        assert!(matches!(
            backend.extract(&gate_request),
            Err(InferenceError::Rejected(_))
        ));
    }

    #[test]
    fn schema_grammar_attaches_only_on_retry_for_extended_non_reasoning_requests() {
        let mut req = request(false);
        req.system_prompt = crate::prompt::SYSTEM_PROMPT.to_owned();
        req.extended = true;
        req.enable_reasoning = false;
        // Initial fast path leaves grammar off.
        req.enforce_grammar = false;
        assert_eq!(schema_for_request(&req), None);

        // Retry turns grammar on to deterministically repair malformed JSON.
        req.enforce_grammar = true;
        assert_eq!(
            schema_for_request(&req),
            Some(crate::prompt::EXTRACTION_JSON_SCHEMA)
        );

        let mut gate_req = request(true);
        gate_req.system_prompt = crate::prompt::VISION_GATE_PROMPT.to_owned();
        gate_req.extended = true;
        gate_req.enable_reasoning = false;
        gate_req.enforce_grammar = false;
        assert_eq!(schema_for_request(&gate_req), None);
        gate_req.enforce_grammar = true;
        assert_eq!(
            schema_for_request(&gate_req),
            Some(crate::prompt::VISION_GATE_JSON_SCHEMA)
        );
    }

    #[test]
    fn tape_stages_attach_their_json_schema_on_extended_grammar_requests() {
        // The tape classify/Map/Reduce stages run extended +
        // enforce_grammar + reasoning-off (pipeline.rs), so each stage
        // system prompt attaches its own JSON schema. The Map schema is
        // kind-independent; the Reduce prompt varies across all four
        // TapeKind variants and every variant maps to the same schema.
        fn tape_request(system_prompt: &str) -> ExtractionRequest {
            ExtractionRequest {
                system_prompt: system_prompt.to_owned(),
                user_text: "excerpt".to_owned(),
                image_path: None,
                extended: true,
                temperature: 0.0,
                enable_reasoning: false,
                enforce_grammar: true,
                max_tokens_cap: None,
            }
        }
        assert_eq!(
            schema_for_request(&tape_request(crate::prompt::TAPE_CLASSIFY_PROMPT)),
            Some(crate::prompt::TAPE_CLASSIFY_JSON_SCHEMA)
        );
        assert_eq!(
            schema_for_request(&tape_request(crate::prompt::MEETING_MAP_PROMPT)),
            Some(crate::prompt::MEETING_MAP_JSON_SCHEMA)
        );
        for kind in [
            crate::meeting::TapeKind::Meeting,
            crate::meeting::TapeKind::Lecture,
            crate::meeting::TapeKind::Interview,
            crate::meeting::TapeKind::General,
        ] {
            assert_eq!(
                schema_for_request(&tape_request(
                    crate::prompt::tape_reduce_prompt(kind).as_str()
                )),
                Some(crate::prompt::MEETING_REDUCE_JSON_SCHEMA)
            );
        }
    }

    #[test]
    fn schema_grammar_is_none_for_reasoning_degraded_and_custom_requests() {
        let mut req = request(false);
        req.system_prompt = crate::prompt::SYSTEM_PROMPT.to_owned();
        req.enforce_grammar = true;

        req.extended = true;
        req.enable_reasoning = true;
        assert_eq!(schema_for_request(&req), None);

        req.extended = false;
        req.enable_reasoning = false;
        assert_eq!(schema_for_request(&req), None);

        req.extended = false;
        req.enable_reasoning = true;
        assert_eq!(schema_for_request(&req), None);

        req.extended = true;
        req.enable_reasoning = false;
        req.system_prompt = "custom".to_owned();
        assert_eq!(schema_for_request(&req), None);
    }

    #[test]
    fn effective_max_tokens_respects_stage_cap() {
        assert_eq!(effective_max_tokens(1024, Some(256)), 256);
        assert_eq!(effective_max_tokens(512, Some(256)), 256);
        assert_eq!(effective_max_tokens(128, Some(256)), 128);
        assert_eq!(effective_max_tokens(1024, Some(512)), 512);
        assert_eq!(effective_max_tokens(2048, None), 2048);
    }

    #[test]
    fn engine_clamps_accept_only_offered_options() {
        assert_eq!(clamp_n_ctx(4096), 4096);
        assert_eq!(clamp_n_ctx(8192), 8192);
        assert_eq!(clamp_n_ctx(16384), 16384);
        assert_eq!(clamp_n_ctx(0), 4096);
        assert_eq!(clamp_n_ctx(999_999), 4096);
        assert_eq!(clamp_max_tokens(512), 512);
        assert_eq!(clamp_max_tokens(2048), 2048);
        assert_eq!(clamp_max_tokens(0), 1024);
        assert_eq!(clamp_max_tokens(12_345), 1024);
    }

    #[test]
    fn no_model_selected_is_unavailable() {
        let mut backend = NativeBackend::default();
        assert!(matches!(
            backend.extract(&request(false)),
            Err(InferenceError::Unavailable(_))
        ));
        assert!(matches!(
            backend.transcribe("/tmp/none.wav", None),
            Err(InferenceError::Unavailable(_))
        ));
    }
}
