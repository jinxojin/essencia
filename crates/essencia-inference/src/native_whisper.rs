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

// The speech-energy gate lives in the pure `wav` module (Meeting Mode's
// chunk loop skips silent windows without the native feature); re-exported
// here so the whisper path and its callers keep one spelling.
pub use crate::wav::{SPEECH_PEAK_THRESHOLD, SPEECH_RMS_THRESHOLD, audio_has_speech_energy};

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

/// Last characters of a chunk kept as the next chunk's whisper hint, so
/// vocabulary carries across the 2 s window overlap without dragging the
/// whole previous transcript into every decode.
const CHUNK_HINT_TAIL_CHARS: usize = 80;

/// Meeting Mode (ADR-0111 Phase 1): transcribes a long recording one
/// [`crate::wav::WavChunkReader`] window at a time, so only one 30 s window
/// of samples is ever resident. Checks `is_cancelled` before every window
/// (Stop lands between windows, never mid-decode), skips windows with no
/// speech energy, and stamps the joined transcript with absolute meeting
/// time via [`crate::meeting::format_chunked_transcript`]. Each window is
/// decoded with `no_context` on (no rolling history) and, after the first
/// non-empty window, seeded with the tail of the previous window's text so
/// the seam vocabulary survives. `on_window` (optional) reports
/// `(windows_finished, total_windows)` after every window — silent windows
/// included, they cost a window too.
pub fn transcribe_wav_chunked(
    model_path: &str,
    wav_path: &str,
    threads: u32,
    initial_prompt: Option<&str>,
    is_cancelled: &dyn Fn() -> bool,
    mut on_window: Option<&mut dyn FnMut(u64, u64)>,
) -> Result<String, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "speech model file not found: {model_path}"
        )));
    }
    let mut reader = crate::wav::WavChunkReader::open(wav_path)?;
    // Total window count from the header: 16 kHz samples per step, rounded
    // up (a partial tail window still costs a decode).
    let info = reader.info();
    let total_samples_16k = u64::try_from(
        (info.frame_count as u128).saturating_mul(u128::from(crate::wav::TARGET_RATE))
            / u128::from(info.sample_rate),
    )
    .unwrap_or(u64::MAX);
    let total_windows = total_samples_16k.saturating_add(crate::wav::CHUNK_STEP_SAMPLES as u64 - 1)
        / crate::wav::CHUNK_STEP_SAMPLES as u64;
    let mut blocks: Vec<crate::meeting::TranscriptBlock> = Vec::new();
    // Tail of the previous non-empty window: whisper's continuity hint.
    let mut previous_tail = String::new();
    // True when the previous window was silent (or decoded empty), so the
    // next block must re-stamp its absolute position even inside the
    // 60 s window.
    let mut prev_skipped = false;
    let mut windows_done: u64 = 0;
    loop {
        if is_cancelled() {
            return Err(InferenceError::Cancelled(
                "transcription cancelled".to_owned(),
            ));
        }
        let Some((start_ms, samples)) = reader.next_chunk()? else {
            break;
        };
        windows_done = windows_done.saturating_add(1);
        if let Some(report) = on_window.as_mut() {
            report(windows_done, total_windows);
        }
        if !audio_has_speech_energy(&samples) {
            prev_skipped = true;
            continue;
        }
        let hint = if previous_tail.is_empty() {
            initial_prompt
        } else {
            Some(previous_tail.as_str())
        };
        let text = transcribe_samples(model_path, &samples, threads, hint)?;
        let text = text.trim();
        if text.is_empty() {
            prev_skipped = true;
            continue;
        }
        blocks.push(crate::meeting::TranscriptBlock {
            start_ms,
            text: text.to_owned(),
            after_silence: prev_skipped,
        });
        prev_skipped = false;
        let tail: String = text
            .chars()
            .rev()
            .take(CHUNK_HINT_TAIL_CHARS)
            .collect::<String>()
            .chars()
            .rev()
            .collect();
        previous_tail = tail;
    }
    Ok(crate::meeting::format_chunked_transcript(&blocks))
}

/// Additive Tape Mode diarization path (ADR-0112 Slice 2): transcribes 16 kHz
/// mono f32 samples and returns segment-level timestamps in milliseconds.
/// whisper.cpp timestamps are in centiseconds (`* 10` for `ms`).
pub fn transcribe_samples_timed(
    model_path: &str,
    samples: &[f32],
    threads: u32,
    initial_prompt: Option<&str>,
) -> Result<Vec<essencia_core::diarization::TimedTranscriptSegment>, InferenceError> {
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

    let mut segments = Vec::new();
    for segment in state.as_iter() {
        let text = segment.to_string();
        let trimmed = text.trim();
        if trimmed.is_empty() {
            continue;
        }
        let start_ms = u64::try_from(segment.start_timestamp().max(0))
            .unwrap_or(0)
            .saturating_mul(10);
        let raw_end_ms = u64::try_from(segment.end_timestamp().max(0))
            .unwrap_or(0)
            .saturating_mul(10);
        segments.push(essencia_core::diarization::TimedTranscriptSegment {
            start_ms,
            end_ms: raw_end_ms.max(start_ms),
            text: trimmed.to_owned(),
        });
    }
    Ok(segments)
}

/// Additive chunked timed transcription (ADR-0112 Slice 2): runs the same
/// 30 s / 2 s overlap [`crate::wav::WavChunkReader`] loop as
/// [`transcribe_wav_chunked`], offsets each segment by the window's `start_ms`,
/// and strips 2 s seam repeats via [`crate::meeting::dedupe_window_segments`].
pub fn transcribe_wav_chunked_timed(
    model_path: &str,
    wav_path: &str,
    threads: u32,
    initial_prompt: Option<&str>,
    is_cancelled: &dyn Fn() -> bool,
    mut on_window: Option<&mut dyn FnMut(u64, u64)>,
) -> Result<Vec<essencia_core::diarization::TimedTranscriptSegment>, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "speech model file not found: {model_path}"
        )));
    }
    let mut reader = crate::wav::WavChunkReader::open(wav_path)?;
    let info = reader.info();
    let total_samples_16k = u64::try_from(
        (info.frame_count as u128).saturating_mul(u128::from(crate::wav::TARGET_RATE))
            / u128::from(info.sample_rate),
    )
    .unwrap_or(u64::MAX);
    let total_windows = total_samples_16k.saturating_add(crate::wav::CHUNK_STEP_SAMPLES as u64 - 1)
        / crate::wav::CHUNK_STEP_SAMPLES as u64;
    let mut out: Vec<essencia_core::diarization::TimedTranscriptSegment> = Vec::new();
    let mut previous_tail = String::new();
    let mut previous_raw = String::new();
    let mut prev_skipped = false;
    let mut windows_done: u64 = 0;
    loop {
        if is_cancelled() {
            return Err(InferenceError::Cancelled(
                "transcription cancelled".to_owned(),
            ));
        }
        let Some((start_ms, samples)) = reader.next_chunk()? else {
            break;
        };
        windows_done = windows_done.saturating_add(1);
        if let Some(report) = on_window.as_mut() {
            report(windows_done, total_windows);
        }
        if !audio_has_speech_energy(&samples) {
            prev_skipped = true;
            continue;
        }
        let hint = if previous_tail.is_empty() {
            initial_prompt
        } else {
            Some(previous_tail.as_str())
        };
        let window_segments = transcribe_samples_timed(model_path, &samples, threads, hint)?;
        let raw_joined = window_segments
            .iter()
            .map(|seg| seg.text.as_str())
            .collect::<Vec<_>>()
            .join(" ");
        let raw_trimmed = raw_joined.trim();
        if raw_trimmed.is_empty() {
            prev_skipped = true;
            continue;
        }
        let offset_segments: Vec<_> = window_segments
            .into_iter()
            .map(|seg| essencia_core::diarization::TimedTranscriptSegment {
                start_ms: start_ms.saturating_add(seg.start_ms),
                end_ms: start_ms.saturating_add(seg.end_ms),
                text: seg.text,
            })
            .collect();
        let deduped = if previous_raw.is_empty() || prev_skipped {
            offset_segments
        } else {
            crate::meeting::dedupe_window_segments(&previous_raw, offset_segments)
        };
        out.extend(deduped);
        previous_raw = raw_trimmed.to_owned();
        prev_skipped = false;
        let tail: String = raw_trimmed
            .chars()
            .rev()
            .take(CHUNK_HINT_TAIL_CHARS)
            .collect::<String>()
            .chars()
            .rev()
            .collect();
        previous_tail = tail;
    }
    Ok(out)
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
