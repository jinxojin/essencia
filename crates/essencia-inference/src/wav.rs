//! Minimal WAV reader for the speech path (ADR-0008 §7).
//!
//! The voice recorder contract is 16 kHz mono PCM16, but this reader
//! also accepts stereo PCM16 and float32 WAV, downmixing to mono and
//! linearly resampling to 16 kHz f32 samples for whisper.cpp — no
//! external audio crate. Pure logic, always compiled.

use crate::extraction::InferenceError;

const TARGET_RATE: u32 = 16_000;

fn io(message: &str) -> InferenceError {
    InferenceError::Io(message.to_owned())
}

/// Reads a WAV file from disk and decodes it to 16 kHz mono f32.
pub fn read_wav_16k_mono(path: &str) -> Result<Vec<f32>, InferenceError> {
    let bytes = std::fs::read(path)
        .map_err(|err| InferenceError::Io(format!("reading WAV file failed: {err}")))?;
    decode_wav_to_16k_mono(&bytes)
}

/// Decodes WAV bytes (PCM16 or float32, mono or stereo, any rate) to
/// 16 kHz mono f32 samples in [-1, 1].
pub fn decode_wav_to_16k_mono(bytes: &[u8]) -> Result<Vec<f32>, InferenceError> {
    if bytes.len() < 44 || &bytes[0..4] != b"RIFF" || &bytes[8..12] != b"WAVE" {
        return Err(io("not a WAV file"));
    }
    let mut channels: u16 = 0;
    let mut sample_rate: u32 = 0;
    let mut audio_format: u16 = 0;
    let mut bits_per_sample: u16 = 0;
    let mut data: Option<&[u8]> = None;

    let mut offset = 12usize;
    while offset + 8 <= bytes.len() {
        let id = &bytes[offset..offset + 4];
        let size = u32::from_le_bytes([
            bytes[offset + 4],
            bytes[offset + 5],
            bytes[offset + 6],
            bytes[offset + 7],
        ]) as usize;
        let body_start = offset + 8;
        let body_end = body_start.saturating_add(size).min(bytes.len());
        match id {
            b"fmt " => {
                if body_end - body_start < 16 {
                    return Err(io("truncated WAV fmt chunk"));
                }
                let fmt = &bytes[body_start..body_end];
                audio_format = u16::from_le_bytes([fmt[0], fmt[1]]);
                channels = u16::from_le_bytes([fmt[2], fmt[3]]);
                sample_rate = u32::from_le_bytes([fmt[4], fmt[5], fmt[6], fmt[7]]);
                bits_per_sample = u16::from_le_bytes([fmt[14], fmt[15]]);
            }
            b"data" => data = Some(&bytes[body_start..body_end]),
            _ => {}
        }
        // Chunks are word-aligned (padded to even sizes).
        offset = body_start + size + (size % 2);
    }

    let data = data.ok_or_else(|| io("WAV file has no data chunk"))?;
    if channels == 0 || sample_rate == 0 {
        return Err(io("WAV file has no fmt chunk"));
    }
    let channels = channels as usize;
    let frame_bytes = match (audio_format, bits_per_sample) {
        (1, 16) => 2,
        (3, 32) => 4,
        (1, 8) => 1,
        _ => {
            return Err(InferenceError::Unavailable(format!(
                "unsupported WAV encoding (format {audio_format}, {bits_per_sample}-bit)"
            )));
        }
    };
    let frames = data.len() / (frame_bytes * channels);
    if frames == 0 {
        return Err(io("WAV file has no audio frames"));
    }
    let mut mono = Vec::with_capacity(frames);
    for frame in 0..frames {
        let base = frame * frame_bytes * channels;
        let mut sum = 0.0f32;
        for channel in 0..channels {
            let at = base + channel * frame_bytes;
            let value = match (audio_format, bits_per_sample) {
                (1, 16) => {
                    let raw = i16::from_le_bytes([data[at], data[at + 1]]);
                    f32::from(raw) / 32768.0
                }
                (3, 32) => f32::from_le_bytes([data[at], data[at + 1], data[at + 2], data[at + 3]]),
                _ => f32::from(data[at] - 128) / 128.0,
            };
            sum += value;
        }
        mono.push(sum / channels as f32);
    }
    Ok(resample(&mono, sample_rate, TARGET_RATE))
}

/// Linear-interpolation resampler (adequate for speech-to-text; the
/// recorder contract is already 16 kHz, so this is a safety path).
pub fn resample(samples: &[f32], from_rate: u32, to_rate: u32) -> Vec<f32> {
    if from_rate == to_rate || samples.len() < 2 {
        return samples.to_vec();
    }
    let ratio = from_rate as f32 / to_rate as f32;
    let out_len = ((samples.len() as f32) / ratio) as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let position = i as f32 * ratio;
        let index = position as usize;
        let frac = position - index as f32;
        let a = samples[index];
        let b = samples[(index + 1).min(samples.len() - 1)];
        out.push(a + (b - a) * frac);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn wav_header(format: u16, channels: u16, rate: u32, bits: u16, data_len: usize) -> Vec<u8> {
        let mut wav = Vec::new();
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&u32::try_from(36 + data_len).unwrap_or(0).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&format.to_le_bytes());
        wav.extend_from_slice(&channels.to_le_bytes());
        wav.extend_from_slice(&rate.to_le_bytes());
        let byte_rate = rate * u32::from(channels) * u32::from(bits) / 8;
        wav.extend_from_slice(&byte_rate.to_le_bytes());
        let block_align = channels * bits / 8;
        wav.extend_from_slice(&block_align.to_le_bytes());
        wav.extend_from_slice(&bits.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&u32::try_from(data_len).unwrap_or(0).to_le_bytes());
        wav
    }

    #[test]
    fn pcm16_mono_16k_decodes() {
        let samples: Vec<i16> = vec![0, 16384, -16384, 32767];
        let mut bytes = wav_header(1, 1, 16_000, 16, samples.len() * 2);
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let decoded = decode_wav_to_16k_mono(&bytes).expect("decode");
        assert_eq!(decoded.len(), 4);
        assert!((decoded[1] - 0.5).abs() < 1e-6);
        assert!((decoded[3] - 32767.0 / 32768.0).abs() < 1e-6);
    }

    #[test]
    fn stereo_is_downmixed_and_resampled() {
        // 32 kHz stereo, 320 frames -> 160 mono frames at 16 kHz.
        let mut bytes = wav_header(1, 2, 32_000, 16, 320 * 2 * 2);
        for _ in 0..320 {
            bytes.extend_from_slice(&16384i16.to_le_bytes());
            bytes.extend_from_slice(&(-16384i16).to_le_bytes());
        }
        let decoded = decode_wav_to_16k_mono(&bytes).expect("decode");
        assert_eq!(decoded.len(), 160);
        assert!(decoded.iter().all(|v| v.abs() < 1e-6));
    }

    #[test]
    fn float32_decodes() {
        let mut bytes = wav_header(3, 1, 16_000, 32, 8);
        bytes.extend_from_slice(&0.25f32.to_le_bytes());
        bytes.extend_from_slice(&(-0.5f32).to_le_bytes());
        let decoded = decode_wav_to_16k_mono(&bytes).expect("decode");
        assert!((decoded[0] - 0.25).abs() < 1e-6);
        assert!((decoded[1] + 0.5).abs() < 1e-6);
    }

    #[test]
    fn rejects_non_wav_and_unsupported() {
        assert!(decode_wav_to_16k_mono(b"not a wav file at all......").is_err());
        let mut bytes = wav_header(6, 1, 16_000, 8, 4); // mu-law: unsupported
        bytes.extend_from_slice(&[128, 128, 128, 128]);
        assert!(matches!(
            decode_wav_to_16k_mono(&bytes),
            Err(InferenceError::Unavailable(_))
        ));
    }
}
