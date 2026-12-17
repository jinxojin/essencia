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
    pub threads: u32,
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
                gpu_layers: self.gpu_layers,
                max_tokens: self.max_tokens,
            };
            return crate::native_llama::generate_with_image(
                model,
                projector,
                image_path,
                &prompt,
                &config,
                request.temperature,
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
                gpu_layers: self.gpu_layers,
                max_tokens: self.max_tokens,
            };
            crate::native_llama::generate_text(model, &prompt, &config, request.temperature)
        }
        #[cfg(not(feature = "native-llama"))]
        {
            let _ = request;
            Err(InferenceError::Unavailable(
                "text engine not compiled into this build".to_owned(),
            ))
        }
    }

    fn transcribe(&mut self, wav_path: &str) -> Result<String, InferenceError> {
        #[cfg(feature = "native-whisper")]
        {
            let Some(model) = self.speech_model.as_deref() else {
                return Err(InferenceError::Unavailable(
                    "no speech model selected".to_owned(),
                ));
            };
            crate::native_whisper::transcribe_wav_file(model, wav_path, self.threads).and_then(
                |text| {
                    if text.trim().is_empty() {
                        Err(InferenceError::Unavailable(
                            "no speech detected in audio".to_owned(),
                        ))
                    } else {
                        Ok(text)
                    }
                },
            )
        }
        #[cfg(not(feature = "native-whisper"))]
        {
            let _ = wav_path;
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
            backend.transcribe("/tmp/none.wav"),
            Err(InferenceError::Unavailable(_))
        ));
    }
}
