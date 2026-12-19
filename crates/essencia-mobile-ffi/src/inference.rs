//! On-device inference bridge (ADR-0008/0011): the combined
//! llama/whisper backend plus the engine pre-warm shared by the
//! service-side and handle-side warm entry points.

use std::path::Path;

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
        whisper_facade_transcribe(
            &self.speech_model_path,
            wav_path,
            self.threads,
            initial_prompt,
        )
    }
}

pub(crate) fn make_backend(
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

#[cfg(test)]
mod tests {
    use super::*;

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
        let mut backend = make_backend("", 0, &model, "", 0, 0);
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
