//! whisper.cpp speech engine (ADR-0008 slice 1 spike; feature
//! `native-whisper`).
//!
//! Original Rust over the `whisper-rs` bindings: load a `.bin` model,
//! run greedy decoding over 16 kHz mono samples, join segment text.
//! CPU-only in this build (no Vulkan/CUDA/Metal features); GPU speech
//! is revisited only if calibration ever justifies it — whisper is
//! rarely the bottleneck next to LLM prefill.

use std::path::Path;
use std::sync::{Arc, Mutex};

use whisper_rs::{FullParams, SamplingStrategy, WhisperContext, WhisperContextParameters};

use crate::extraction::InferenceError;

fn unavailable(message: String) -> InferenceError {
    InferenceError::Unavailable(message)
}

/// Single-entry resident whisper context (ADR-0011 pre-warm): the model
/// stays loaded between transcriptions; a fresh state is created per
/// transcription (state carries the audio/KV, context is immutable).
struct CachedWhisper {
    key: String,
    ctx: Arc<WhisperContext>,
}

static WHISPER_CACHE: Mutex<Option<CachedWhisper>> = Mutex::new(None);

fn cached_whisper(model_path: &str) -> Result<Arc<WhisperContext>, InferenceError> {
    let mut guard = WHISPER_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let hit = guard
        .as_ref()
        .filter(|cached| cached.key == model_path)
        .map(|cached| cached.ctx.clone());
    if let Some(ctx) = hit {
        return Ok(ctx);
    }
    let ctx_params = WhisperContextParameters {
        use_gpu: false,
        flash_attn: false,
        ..Default::default()
    };
    let ctx = Arc::new(
        WhisperContext::new_with_params(model_path, ctx_params)
            .map_err(|err| unavailable(format!("failed to load speech model: {err}")))?,
    );
    *guard = Some(CachedWhisper {
        key: model_path.to_owned(),
        ctx: ctx.clone(),
    });
    Ok(ctx)
}

/// Pre-warms the resident whisper model (ADR-0011).
pub fn warm_whisper_model(model_path: &str) -> Result<(), InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "speech model file not found: {model_path}"
        )));
    }
    cached_whisper(model_path)?;
    Ok(())
}

/// Drops the resident whisper model, freeing its memory (ADR-0011 unload).
pub fn unload_whisper_model() {
    let mut guard = WHISPER_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    *guard = None;
}

/// Speech-energy threshold for the whisper initial prompt: below this
/// RMS the samples are silence/background noise and whisper's prompt
/// conditioning only risks hallucinated words (OCR seed dropped).
const SPEECH_RMS_THRESHOLD: f64 = 0.005;
/// Peak guard paired with the RMS check: a single stray spike can lift
/// RMS above threshold without any sustained speech, so require at least
/// this peak amplitude too.
const SPEECH_PEAK_THRESHOLD: f32 = 0.01;

/// True when the samples carry audible speech energy (RMS at or above
/// [`SPEECH_RMS_THRESHOLD`] plus a [`SPEECH_PEAK_THRESHOLD`] peak guard).
/// Silent/low-noise audio returns false so callers drop the initial
/// prompt instead of seeding whisper.cpp with OCR vocabulary it would
/// hallucinate into silence.
pub fn audio_has_speech_energy(samples: &[f32]) -> bool {
    if samples.is_empty() {
        return false;
    }
    let sum_sq: f64 = samples.iter().map(|&s| f64::from(s) * f64::from(s)).sum();
    let rms = (sum_sq / samples.len() as f64).sqrt();
    let peak = samples.iter().fold(0.0f32, |peak, &s| peak.max(s.abs()));
    rms >= SPEECH_RMS_THRESHOLD && peak >= SPEECH_PEAK_THRESHOLD
}

/// Transcribes 16 kHz mono f32 samples with the model at `model_path`.
/// Returns the joined segment text (may be empty for silence — callers
/// treat blank as no-speech, matching desktop parity). `initial_prompt`
/// is the optional OCR-seeded hint (vision-first hand-off); it is only
/// passed to whisper.cpp when [`audio_has_speech_energy`] says the audio
/// carries speech, and always alongside `no_context` (no rolling history).
pub fn transcribe_samples(
    model_path: &str,
    samples: &[f32],
    threads: u32,
    initial_prompt: Option<&str>,
) -> Result<String, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "speech model file not found: {model_path}"
        )));
    }
    if samples.is_empty() {
        return Err(InferenceError::Io(
            "no audio samples to transcribe".to_owned(),
        ));
    }
    let ctx = cached_whisper(model_path)?;

    let mut params = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
    params.set_n_threads(i32::try_from(threads.clamp(1, 16)).unwrap_or(4));
    params.set_print_progress(false);
    params.set_print_realtime(false);
    params.set_print_timestamps(false);
    params.set_no_context(true);
    if let Some(hint) = initial_prompt.filter(|_| audio_has_speech_energy(samples)) {
        params.set_initial_prompt(hint);
    }

    let mut state = ctx
        .create_state()
        .map_err(|err| unavailable(format!("whisper state failed: {err}")))?;
    state
        .full(params, samples)
        .map_err(|err| unavailable(format!("whisper transcription failed: {err}")))?;

    let mut text = String::new();
    for segment in state.as_iter() {
        let piece = segment.to_string();
        let piece = piece.trim();
        if !piece.is_empty() {
            if !text.is_empty() {
                text.push(' ');
            }
            text.push_str(piece);
        }
    }
    Ok(text.trim().to_owned())
}

/// Transcribes a WAV audio file (see [`crate::wav`]) end to end.
/// `initial_prompt` is the optional OCR-seeded whisper hint.
pub fn transcribe_wav_file(
    model_path: &str,
    wav_path: &str,
    threads: u32,
    initial_prompt: Option<&str>,
) -> Result<String, InferenceError> {
    let samples = crate::wav::read_wav_16k_mono(wav_path)?;
    transcribe_samples(model_path, &samples, threads, initial_prompt)
}

#[cfg(test)]
mod spike_tests {
    use super::*;

    /// Slice-1 host proof: loads a tiny whisper model and transcribes.
    /// With ESSENCIA_SPIKE_WAV set it transcribes that speech file;
    /// otherwise it runs 2 s of silence (proves load + full run; a
    /// silence transcript may legitimately be empty).
    /// Run with: ESSENCIA_SPIKE_WHISPER=/path/to/ggml-tiny.bin \
    ///   cargo test -p essencia-inference --features native-whisper \
    ///   spike_tiny_whisper -- --ignored --nocapture
    #[test]
    #[ignore = "requires a whisper model via ESSENCIA_SPIKE_WHISPER"]
    fn spike_tiny_whisper_transcribes() {
        let model = std::env::var("ESSENCIA_SPIKE_WHISPER")
            .expect("set ESSENCIA_SPIKE_WHISPER to a whisper .bin path");
        let text = if let Ok(wav) = std::env::var("ESSENCIA_SPIKE_WAV") {
            transcribe_wav_file(&model, &wav, 4, None).expect("transcription")
        } else {
            let silence = vec![0.0f32; 16_000 * 2];
            transcribe_samples(&model, &silence, 4, None).expect("transcription")
        };
        eprintln!("transcript: {text:?}");
        // With a speech WAV the tiny model must produce words; with
        // silence, completing the run at all is the spike proof.
        if std::env::var_os("ESSENCIA_SPIKE_WAV").is_some() {
            assert!(!text.is_empty(), "speech WAV produced no transcript");
        }
    }

    /// OCR-seed gate: silence/low noise carry no speech energy (the
    /// initial prompt is dropped), speech-amplitude audio does.
    #[test]
    fn audio_has_speech_energy_gates_silence_and_noise() {
        assert!(!audio_has_speech_energy(&[]), "empty audio has no energy");
        assert!(
            !audio_has_speech_energy(&vec![0.0f32; 16_000]),
            "all-zero silence must be rejected"
        );
        let low_noise: Vec<f32> = (0..16_000).map(|i| ((i % 7) as f32 - 3.0) * 1e-4).collect();
        assert!(
            !audio_has_speech_energy(&low_noise),
            "low-noise background must be rejected"
        );
        let speech: Vec<f32> = (0..16_000)
            .map(|i| ((i as f32) * 0.05).sin() * 0.25)
            .collect();
        assert!(
            audio_has_speech_energy(&speech),
            "speech amplitude must pass"
        );
    }
}
