//! Minimal WAV reader for the speech path (ADR-0008 §7) plus the
//! streaming chunk reader Meeting Mode uses (ADR-0111 Phase 1).
//!
//! The voice recorder contract is 16 kHz mono PCM16, but this reader
//! also accepts stereo PCM16 and float32 WAV, downmixing to mono and
//! linearly resampling to 16 kHz f32 samples for whisper.cpp — no
//! external audio crate. Pure logic, always compiled.
//!
//! [`WavChunkReader`] decodes 30 s windows (2 s overlap) straight off
//! disk with bounded peak memory: a whole meeting recording never has to
//! fit in RAM as PCM. Both readers share one sample-decode helper, so an
//! encoding decodes identically on either path.

use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};

use crate::extraction::InferenceError;

/// Canonical decode target: every WAV is resampled to 16 kHz mono f32.
pub const TARGET_RATE: u32 = 16_000;

/// Meeting chunk window length (ADR-0111 Phase 1): 30 s of audio per
/// whisper call so a long recording decodes in bounded steps.
pub const CHUNK_WINDOW_MS: u64 = 30_000;
/// Overlap carried between consecutive windows (2 s) so a sentence cut
/// at a window edge is still decodable with its context.
pub const CHUNK_OVERLAP_MS: u64 = 2_000;
/// [`CHUNK_WINDOW_MS`] in 16 kHz mono samples (480 000 ≈ 1.9 MB of f32).
pub const CHUNK_WINDOW_SAMPLES: usize = 480_000;
/// [`CHUNK_OVERLAP_MS`] in 16 kHz mono samples.
pub const CHUNK_OVERLAP_SAMPLES: usize = 32_000;
/// Forward step between window starts (window minus overlap).
pub const CHUNK_STEP_SAMPLES: usize = CHUNK_WINDOW_SAMPLES - CHUNK_OVERLAP_SAMPLES;
/// Frames decoded per read on the resampling path — keeps the source
/// buffer small while staying efficient on flash storage.
const DECODE_BLOCK_FRAMES: usize = 8_192;

fn io(message: impl Into<String>) -> InferenceError {
    InferenceError::Io(message.into())
}

/// Bytes per sample for a supported encoding, or `None` for one this
/// reader rejects. Single owner for the whole-file decoder and
/// [`read_wav_info`] so the two parsers cannot disagree on support.
fn sample_frame_bytes(audio_format: u16, bits_per_sample: u16) -> Option<usize> {
    match (audio_format, bits_per_sample) {
        (1, 16) => Some(2),
        (3, 32) => Some(4),
        (1, 8) => Some(1),
        _ => None,
    }
}

/// Decodes one sample of a supported encoding (see
/// [`sample_frame_bytes`]) from its little-endian bytes to f32. Shared
/// by the whole-file decoder and [`WavChunkReader`] so both paths
/// produce identical samples for the same file. `bytes` must hold at
/// least the encoding's frame size; callers validate the encoding and
/// frame bounds before decoding.
fn decode_sample(audio_format: u16, bits_per_sample: u16, bytes: &[u8]) -> f32 {
    match (audio_format, bits_per_sample) {
        (1, 16) => f32::from(i16::from_le_bytes([bytes[0], bytes[1]])) / 32768.0,
        (3, 32) => f32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]),
        // 8-bit PCM is unsigned: 128 is silence, so subtract it in f32 —
        // subtracting in u8 underflows for every below-silence sample.
        _ => (f32::from(bytes[0]) - 128.0) / 128.0,
    }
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
    // Saturating subtraction: a corrupt chunk size can saturate `offset`
    // to usize::MAX below, and `offset + 8` would then overflow.
    while bytes.len().saturating_sub(offset) >= 8 {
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
            // A declared size of 0 (unpatched streaming writer) means the
            // payload runs to end of file, as in `read_wav_info`; nothing
            // after it is a chunk header, so stop walking here.
            b"data" if size == 0 => {
                data = Some(&bytes[body_start..]);
                break;
            }
            b"data" => data = Some(&bytes[body_start..body_end]),
            _ => {}
        }
        // Chunks are word-aligned (padded to even sizes). Saturating so
        // a corrupt size near u32::MAX cannot overflow usize on 32-bit.
        offset = body_start.saturating_add(size).saturating_add(size % 2);
    }

    let data = data.ok_or_else(|| io("WAV file has no data chunk"))?;
    if channels == 0 || sample_rate == 0 {
        return Err(io("WAV file has no fmt chunk"));
    }
    let channels = channels as usize;
    let Some(frame_bytes) = sample_frame_bytes(audio_format, bits_per_sample) else {
        return Err(InferenceError::Unavailable(format!(
            "unsupported WAV encoding (format {audio_format}, {bits_per_sample}-bit)"
        )));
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
            sum += decode_sample(audio_format, bits_per_sample, &data[at..at + frame_bytes]);
        }
        mono.push(sum / channels as f32);
    }
    Ok(resample(&mono, sample_rate, TARGET_RATE))
}

/// Linear-interpolation resampler (adequate for speech-to-text; the
/// recorder contract is already 16 kHz, so this is a safety path).
/// A zero rate on either side is not a decodable stream, so it yields
/// no samples instead of dividing by zero.
pub fn resample(samples: &[f32], from_rate: u32, to_rate: u32) -> Vec<f32> {
    if from_rate == 0 || to_rate == 0 {
        return Vec::new();
    }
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

/// Speech-energy threshold for the whisper initial prompt: below this
/// RMS the samples are silence/background noise and whisper's prompt
/// conditioning only risks hallucinated words (OCR seed dropped).
pub const SPEECH_RMS_THRESHOLD: f64 = 0.005;
/// Peak guard paired with the RMS check: a single stray spike can lift
/// RMS above threshold without any sustained speech, so require at least
/// this peak amplitude too.
pub const SPEECH_PEAK_THRESHOLD: f32 = 0.01;

/// Sub-window size (500 ms at 16 kHz) for [`audio_has_speech_energy`] so a
/// brief quiet remark inside a 30 s chunk is not diluted below threshold by
/// surrounding silence.
pub const SPEECH_ENERGY_SUBWINDOW_SAMPLES: usize = (TARGET_RATE / 2) as usize;

/// True when the samples carry audible speech energy (RMS at or above
/// [`SPEECH_RMS_THRESHOLD`] plus a [`SPEECH_PEAK_THRESHOLD`] peak guard).
fn slice_has_speech_energy(samples: &[f32]) -> bool {
    let sum_sq: f64 = samples.iter().map(|&s| f64::from(s) * f64::from(s)).sum();
    let rms = (sum_sq / samples.len() as f64).sqrt();
    let peak = samples.iter().fold(0.0f32, |peak, &s| peak.max(s.abs()));
    rms >= SPEECH_RMS_THRESHOLD && peak >= SPEECH_PEAK_THRESHOLD
}

/// True when the samples carry audible speech energy (RMS at or above
/// [`SPEECH_RMS_THRESHOLD`] plus a [`SPEECH_PEAK_THRESHOLD`] peak guard).
/// Silent/low-noise audio returns false so callers drop the initial
/// prompt instead of seeding whisper.cpp with OCR vocabulary it would
/// hallucinate into silence, and Meeting Mode's chunk loop skips silent
/// windows instead of spending a decode on them (ADR-0111 Phase 1).
///
/// The check runs per [`SPEECH_ENERGY_SUBWINDOW_SAMPLES`] (500 ms)
/// sub-window and accepts when ANY window qualifies: a brief quiet remark
/// inside a 30 s chunk must not be diluted below threshold by the
/// surrounding silence.
pub fn audio_has_speech_energy(samples: &[f32]) -> bool {
    if samples.is_empty() {
        return false;
    }
    if samples.len() <= SPEECH_ENERGY_SUBWINDOW_SAMPLES {
        return slice_has_speech_energy(samples);
    }
    samples
        .chunks(SPEECH_ENERGY_SUBWINDOW_SAMPLES)
        .any(slice_has_speech_energy)
}

/// Decoded WAV geometry, read from the header without loading audio.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WavInfo {
    pub channels: u16,
    pub sample_rate: u32,
    pub bits_per_sample: u16,
    /// WAVEFORMATEX format tag (1 = PCM, 3 = float32).
    pub audio_format: u16,
    /// Bytes per frame (all channels together).
    pub frame_bytes: usize,
    /// Byte offset of the `data` chunk payload.
    pub data_offset: u64,
    /// Effective payload bytes: the declared size clamped to the file
    /// end, or the whole remainder when the writer never patched the
    /// size field (a common streaming-recorder bug — ADR-0111).
    pub data_bytes: u64,
    /// Decodable frames in the payload.
    pub frame_count: u64,
    /// Payload duration in milliseconds.
    pub duration_ms: u64,
}

/// Reads only the WAV header and reports the payload duration. Cheap
/// enough to gate Meeting Mode's long-audio decision before any decode.
pub fn inspect_wav_duration_ms(path: &str) -> Result<u64, InferenceError> {
    Ok(read_wav_info(path)?.duration_ms)
}

/// Parses the RIFF header of `path` into a [`WavInfo`], never loading
/// audio bytes. Errors for a non-WAV file, a missing `fmt `/`data`
/// chunk, an unsupported encoding, or an empty payload.
pub fn read_wav_info(path: &str) -> Result<WavInfo, InferenceError> {
    let mut file = File::open(path).map_err(|err| io(format!("opening WAV file failed: {err}")))?;
    let file_len = file
        .metadata()
        .map(|meta| meta.len())
        .map_err(|err| io(format!("reading WAV file size failed: {err}")))?;
    let mut head = [0u8; 12];
    read_exact_into(&mut file, &mut head)?;
    if &head[0..4] != b"RIFF" || &head[8..12] != b"WAVE" {
        return Err(io("not a WAV file"));
    }
    let mut channels: u16 = 0;
    let mut sample_rate: u32 = 0;
    let mut audio_format: u16 = 0;
    let mut bits_per_sample: u16 = 0;
    let mut data: Option<(u64, u64)> = None;

    let mut offset = 12u64;
    while offset + 8 <= file_len {
        file.seek(SeekFrom::Start(offset))
            .map_err(|err| io(format!("seeking WAV chunk header failed: {err}")))?;
        let mut chunk_head = [0u8; 8];
        read_exact_into(&mut file, &mut chunk_head)?;
        let size =
            u32::from_le_bytes([chunk_head[4], chunk_head[5], chunk_head[6], chunk_head[7]]) as u64;
        let body_start = offset + 8;
        match &chunk_head[0..4] {
            b"fmt " => {
                if size < 16 {
                    return Err(io("truncated WAV fmt chunk"));
                }
                let mut fmt = [0u8; 16];
                read_exact_into(&mut file, &mut fmt)?;
                audio_format = u16::from_le_bytes([fmt[0], fmt[1]]);
                channels = u16::from_le_bytes([fmt[2], fmt[3]]);
                sample_rate = u32::from_le_bytes([fmt[4], fmt[5], fmt[6], fmt[7]]);
                bits_per_sample = u16::from_le_bytes([fmt[14], fmt[15]]);
            }
            b"data" => data = Some((body_start, size)),
            _ => {}
        }
        // Chunks are word-aligned (padded to even sizes).
        offset = body_start.saturating_add(size).saturating_add(size % 2);
        if chunk_head[0..4] == *b"data" {
            break;
        }
    }

    let (data_offset, declared) = data.ok_or_else(|| io("WAV file has no data chunk"))?;
    if channels == 0 || sample_rate == 0 {
        return Err(io("WAV file has no fmt chunk"));
    }
    let Some(frame_bytes) = sample_frame_bytes(audio_format, bits_per_sample) else {
        return Err(InferenceError::Unavailable(format!(
            "unsupported WAV encoding (format {audio_format}, {bits_per_sample}-bit)"
        )));
    };
    let remainder = file_len.saturating_sub(data_offset);
    // A declared size of 0 (unpatched streaming writer) or one that runs
    // past the end of the file both fall back to the bytes actually there.
    let data_bytes = if declared == 0 || declared > remainder {
        remainder
    } else {
        declared
    };
    let frame_count = data_bytes / u64::try_from(frame_bytes * usize::from(channels)).unwrap_or(1);
    if frame_count == 0 {
        return Err(io("WAV file has no audio frames"));
    }
    let duration_ms = frame_count.saturating_mul(1000) / u64::from(sample_rate);
    Ok(WavInfo {
        channels,
        sample_rate,
        bits_per_sample,
        audio_format,
        frame_bytes,
        data_offset,
        data_bytes,
        frame_count,
        duration_ms,
    })
}

/// Reads exactly `buf.len()` bytes, mapping a short read (truncated file)
/// to an I/O error instead of silently decoding partial audio.
fn read_exact_into(file: &mut File, buf: &mut [u8]) -> Result<(), InferenceError> {
    let mut filled = 0usize;
    while filled < buf.len() {
        match file.read(&mut buf[filled..]) {
            Ok(0) => return Err(io("truncated WAV file")),
            Ok(n) => filled += n,
            Err(err) => return Err(io(format!("reading WAV file failed: {err}"))),
        }
    }
    Ok(())
}

/// Streaming WAV decoder for Meeting Mode (ADR-0111 Phase 1): hands out
/// [`CHUNK_WINDOW_SAMPLES`] (30 s) of 16 kHz mono f32 per call, advancing
/// [`CHUNK_STEP_SAMPLES`] (28 s) so consecutive windows overlap by
/// [`CHUNK_OVERLAP_SAMPLES`] (2 s). Nothing but one window is ever in
/// memory (~1.9 MB of samples plus one decode block), so a one-hour
/// recording costs the same RAM as a 30 s clip.
pub struct WavChunkReader {
    file: BufReader<File>,
    info: WavInfo,
    /// 16 kHz sample index where the next window starts.
    next_start: u64,
    done: bool,
    /// True when the source needs no resampling (16 kHz mono PCM16).
    fast_path: bool,
    scratch: Vec<u8>,
}

impl WavChunkReader {
    /// Opens `path` and parses its header. Fails for a non-WAV file, an
    /// unsupported encoding, or a file with no audio frames.
    pub fn open(path: &str) -> Result<Self, InferenceError> {
        let info = read_wav_info(path)?;
        let mut file = BufReader::with_capacity(
            64 * 1024,
            File::open(path).map_err(|err| io(format!("opening WAV file failed: {err}")))?,
        );
        file.seek(SeekFrom::Start(info.data_offset))
            .map_err(|err| io(format!("seeking WAV payload failed: {err}")))?;
        let fast_path = info.audio_format == 1
            && info.bits_per_sample == 16
            && info.channels == 1
            && info.sample_rate == TARGET_RATE;
        Ok(Self {
            file,
            info,
            next_start: 0,
            done: false,
            fast_path,
            scratch: Vec::new(),
        })
    }

    /// Decoded geometry of the open file.
    pub fn info(&self) -> &WavInfo {
        &self.info
    }

    /// Next `(chunk_start_ms, samples)` window, or `None` once every
    /// frame has been handed out. `chunk_start_ms` is the position of the
    /// window's *first new* sample in the recording timeline, so callers
    /// can stamp transcript blocks with absolute meeting time.
    pub fn next_chunk(&mut self) -> Result<Option<(u64, Vec<f32>)>, InferenceError> {
        if self.done {
            return Ok(None);
        }
        // Total 16 kHz samples in the payload (integer-exact for the
        // recorder's own 16 kHz contract; a ratio for other rates).
        let total_samples = u64::try_from(
            (self.info.frame_count as u128).saturating_mul(u128::from(TARGET_RATE))
                / u128::from(self.info.sample_rate),
        )
        .unwrap_or(u64::MAX);
        // Stop once the window start is past the end of the audio.
        if self.next_start >= total_samples {
            self.done = true;
            return Ok(None);
        }
        let start_ms = self.next_start.saturating_mul(1000) / u64::from(TARGET_RATE);
        let ratio = self.info.sample_rate as f32 / TARGET_RATE as f32;
        let start_frame = ((self.next_start as f32) * ratio).floor() as u64;
        let payload_offset = self
            .info
            .data_offset
            .saturating_add(start_frame.saturating_mul(
                u64::try_from(self.info.frame_bytes * usize::from(self.info.channels)).unwrap_or(1),
            ));
        self.file
            .seek(SeekFrom::Start(payload_offset))
            .map_err(|err| io(format!("seeking WAV chunk failed: {err}")))?;
        let mut out: Vec<f32> = Vec::with_capacity(CHUNK_WINDOW_SAMPLES);
        if self.fast_path {
            self.read_fast_path(start_frame, &mut out)?;
        } else {
            self.read_resampled(start_frame, &mut out)?;
        }
        self.next_start = self
            .next_start
            .saturating_add(u64::try_from(CHUNK_STEP_SAMPLES).unwrap_or(0));
        if out.is_empty() {
            self.done = true;
            return Ok(None);
        }
        Ok(Some((start_ms, out)))
    }

    /// 16 kHz mono PCM16 straight decode (the recorder's own contract).
    /// Reads are clamped to the payload frames remaining after
    /// `start_frame`, so a trailing metadata chunk appended after `data`
    /// is never decoded as audio.
    fn read_fast_path(
        &mut self,
        start_frame: u64,
        out: &mut Vec<f32>,
    ) -> Result<(), InferenceError> {
        let remaining = self.info.frame_count.saturating_sub(start_frame);
        let want: usize = (CHUNK_WINDOW_SAMPLES as u64)
            .min(remaining)
            .try_into()
            .unwrap_or(0);
        let bytes = want.saturating_mul(2);
        self.scratch.clear();
        self.scratch.resize(bytes, 0);
        let mut filled = 0usize;
        while filled < self.scratch.len() {
            match self.file.read(&mut self.scratch[filled..]) {
                Ok(0) => break,
                Ok(n) => filled += n,
                Err(err) => return Err(io(format!("reading WAV chunk failed: {err}"))),
            }
        }
        let frames = filled / 2;
        out.reserve(frames);
        for frame in 0..frames {
            let at = frame * 2;
            // Fast path is PCM16 by construction (`fast_path` gate).
            out.push(decode_sample(1, 16, &self.scratch[at..at + 2]));
        }
        Ok(())
    }

    /// Downmix + linear resample of one window, block by block, so only a
    /// decode block plus the output window are ever resident. `start_frame`
    /// is the payload frame index this window begins at.
    fn read_resampled(
        &mut self,
        start_frame: u64,
        out: &mut Vec<f32>,
    ) -> Result<(), InferenceError> {
        let ratio = self.info.sample_rate as f32 / TARGET_RATE as f32;
        let frame_bytes = self.info.frame_bytes;
        let channels = usize::from(self.info.channels);
        let stride = frame_bytes * channels;
        // Mono frames decoded but not yet consumed by the output cursor.
        let mut pending: Vec<f32> = Vec::new();
        // Fractional index into `pending` of the next output sample.
        let mut cursor: f32 = 0.0;
        // Payload frames already decoded for this window.
        let mut frames_read: u64 = 0;
        while out.len() < CHUNK_WINDOW_SAMPLES {
            // Ensure two source frames are available for interpolation.
            while (cursor as usize) + 1 >= pending.len() {
                let remaining = self
                    .info
                    .frame_count
                    .saturating_sub(start_frame)
                    .saturating_sub(frames_read);
                let want = DECODE_BLOCK_FRAMES.min(remaining as usize);
                if want == 0 {
                    break;
                }
                let bytes = want.saturating_mul(stride);
                self.scratch.clear();
                self.scratch.resize(bytes, 0);
                let mut filled = 0usize;
                while filled < self.scratch.len() {
                    match self.file.read(&mut self.scratch[filled..]) {
                        Ok(0) => break,
                        Ok(n) => filled += n,
                        Err(err) => {
                            return Err(io(format!("reading WAV chunk failed: {err}")));
                        }
                    }
                }
                let got = filled / stride;
                if got == 0 {
                    break;
                }
                frames_read += got as u64;
                let base = pending.len();
                pending.reserve(base + got);
                for frame in 0..got {
                    let frame_at = frame * stride;
                    let mut sum = 0.0f32;
                    for channel in 0..channels {
                        let at = frame_at + channel * frame_bytes;
                        sum += decode_sample(
                            self.info.audio_format,
                            self.info.bits_per_sample,
                            &self.scratch[at..at + frame_bytes],
                        );
                    }
                    pending.push(sum / channels as f32);
                }
            }
            let index = cursor as usize;
            if index + 1 >= pending.len() {
                break;
            }
            let frac = cursor - index as f32;
            let a = pending[index];
            let b = pending[index + 1];
            out.push(a + (b - a) * frac);
            cursor += ratio;
            // Compact consumed frames so `pending` stays bounded.
            if index > DECODE_BLOCK_FRAMES {
                pending.drain(0..index);
                cursor -= index as f32;
            }
        }
        Ok(())
    }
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
    fn pcm8_decodes_signed_below_silence() {
        // 8-bit PCM is unsigned: 128 is silence, so bytes below it are
        // negative amplitudes. The old whole-file decode subtracted 128
        // in u8 and underflowed (panic in debug, wrap in release); the
        // chunk reader's signed decode is pinned separately by
        // `chunk_reader_decodes_pcm8_signed`, and both now share
        // `decode_sample`.
        let raw = [0u8, 64, 128, 192, 255];
        let mut bytes = wav_header(1, 1, 16_000, 8, raw.len());
        bytes.extend_from_slice(&raw);
        let decoded = decode_wav_to_16k_mono(&bytes).expect("decode");
        assert_eq!(decoded.len(), raw.len());
        let expected = [-1.0f32, -0.5, 0.0, 0.5, 127.0 / 128.0];
        for (value, want) in decoded.iter().zip(expected) {
            assert!((value - want).abs() < 1e-6, "got {value}, want {want}");
        }
    }

    #[test]
    fn declared_zero_data_size_decodes_to_end_of_file() {
        // Streaming recorders often leave the `data` size at 0 (never
        // patched); `read_wav_info` falls back to the file remainder and
        // the whole-file decoder must agree instead of erroring with
        // "no audio frames".
        let samples: Vec<i16> = vec![0, 16384, -16384, 32767];
        let mut bytes = wav_header(1, 1, 16_000, 16, 0);
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let decoded = decode_wav_to_16k_mono(&bytes).expect("decode");
        assert_eq!(decoded.len(), samples.len());
        assert!((decoded[1] - 0.5).abs() < 1e-6);
        assert!((decoded[2] + 0.5).abs() < 1e-6);
        assert!((decoded[3] - 32767.0 / 32768.0).abs() < 1e-6);
    }

    #[test]
    fn odd_sized_junk_chunk_before_data_decodes() {
        // Chunks are word-aligned: an odd-sized JUNK chunk carries one
        // pad byte the walk must skip or it lands mid-header and never
        // finds `data`. (`read_wav_info` has the same case pinned by
        // `read_wav_info_skips_odd_sized_junk_chunk_with_pad_byte`.)
        let samples: Vec<i16> = vec![0, 16384, -16384, 8192];
        let junk_payload = b"hello"; // odd length (5) -> 1 pad byte
        let mut bytes = Vec::new();
        bytes.extend_from_slice(b"RIFF");
        bytes.extend_from_slice(&0u32.to_le_bytes()); // RIFF size ignored
        bytes.extend_from_slice(b"WAVEfmt ");
        bytes.extend_from_slice(&16u32.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes()); // PCM
        bytes.extend_from_slice(&1u16.to_le_bytes()); // mono
        bytes.extend_from_slice(&16_000u32.to_le_bytes());
        bytes.extend_from_slice(&32_000u32.to_le_bytes());
        bytes.extend_from_slice(&2u16.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(b"JUNK");
        bytes.extend_from_slice(&(junk_payload.len() as u32).to_le_bytes());
        bytes.extend_from_slice(junk_payload);
        bytes.push(0); // word-alignment pad byte
        bytes.extend_from_slice(b"data");
        bytes.extend_from_slice(&((samples.len() * 2) as u32).to_le_bytes());
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let decoded = decode_wav_to_16k_mono(&bytes).expect("decode");
        assert_eq!(decoded.len(), samples.len());
        assert!((decoded[1] - 0.5).abs() < 1e-6);
        assert!((decoded[3] - 0.25).abs() < 1e-6);
    }

    #[test]
    fn resample_zero_rates_yield_no_samples() {
        assert!(resample(&[0.0, 1.0], 0, 16_000).is_empty());
        assert!(resample(&[0.0, 1.0], 16_000, 0).is_empty());
        assert!(resample(&[0.0, 1.0], 0, 0).is_empty());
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

    /// Writes `bytes` to a unique temp file and returns its path.
    fn write_temp_wav(tag: &str, bytes: &[u8]) -> std::path::PathBuf {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path = std::env::temp_dir().join(format!("essencia_wav_{tag}_{nanos}.wav"));
        std::fs::write(&path, bytes).expect("write temp wav");
        path
    }

    /// PCM16 test signal at `rate`: a sine with real amplitude so
    /// [`audio_has_speech_energy`] accepts the decoded window.
    fn pcm16_samples(rate: u32, frames: usize) -> Vec<i16> {
        (0..frames)
            .map(|i| {
                let phase = (i as f64) * std::f64::consts::PI * 2.0 * 220.0 / f64::from(rate);
                (phase.sin() * 8000.0) as i16
            })
            .collect()
    }

    #[test]
    fn speech_energy_gate_matches_thresholds() {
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

    /// Sub-window gate: a 2 s quiet remark (0.015 sine) inside a 30 s
    /// chunk must survive the 500 ms sub-window scan — the whole-window
    /// RMS (2.7e-3) sits below SPEECH_RMS_THRESHOLD and would have been
    /// diluted into silence — while 30 s of steady 3e-4 room noise stays
    /// rejected (no sub-window ever clears both thresholds).
    #[test]
    fn speech_energy_subwindows_rescue_brief_quiet_remark() {
        // 30 s at 16 kHz: 14 s silence, 2 s quiet speech, 14 s silence.
        let total = 30 * 16_000usize;
        let speech_start = 14 * 16_000usize;
        let speech_len = 2 * 16_000usize;
        let diluted: Vec<f32> = (0..total)
            .map(|i| {
                if i >= speech_start && i < speech_start + speech_len {
                    ((i as f32) * 0.05).sin() * 0.015
                } else {
                    0.0
                }
            })
            .collect();
        assert!(
            audio_has_speech_energy(&diluted),
            "a quiet remark inside a long quiet chunk must pass"
        );
        // Sanity: the same signal over the whole window (old behaviour)
        // really is below the RMS threshold — the sub-window scan is what
        // rescues it.
        let sum_sq: f64 = diluted.iter().map(|&s| f64::from(s) * f64::from(s)).sum();
        let whole_rms = (sum_sq / diluted.len() as f64).sqrt();
        assert!(whole_rms < SPEECH_RMS_THRESHOLD);

        let room_noise: Vec<f32> = (0..total)
            .map(|i| (((i % 11) as f32) - 5.0) * 6e-5)
            .collect();
        assert!(
            !audio_has_speech_energy(&room_noise),
            "steady low room noise must stay rejected"
        );
    }

    #[test]
    fn inspect_wav_duration_reports_payload_length() {
        let frames = 48_000usize; // 3 s at 16 kHz
        let samples = pcm16_samples(16_000, frames);
        let mut bytes = wav_header(1, 1, 16_000, 16, samples.len() * 2);
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let path = write_temp_wav("duration", &bytes);
        assert_eq!(
            inspect_wav_duration_ms(path.to_str().unwrap()).unwrap(),
            3_000
        );
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn chunk_reader_fast_path_windows_and_overlap() {
        // 90 s at 16 kHz mono PCM16: three windows (0 s, 28 s, 56 s) with
        // the last one truncated to the payload end.
        let frames = 90 * 16_000usize;
        let samples = pcm16_samples(16_000, frames);
        let mut bytes = wav_header(1, 1, 16_000, 16, samples.len() * 2);
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let path = write_temp_wav("fastpath", &bytes);
        let mut reader = WavChunkReader::open(path.to_str().unwrap()).expect("open chunk reader");
        let mut starts = Vec::new();
        let mut total = 0usize;
        while let Some((start_ms, chunk)) = reader.next_chunk().expect("next chunk") {
            starts.push(start_ms);
            assert!(chunk.len() <= CHUNK_WINDOW_SAMPLES);
            total += chunk.len();
        }
        // Windows start every 28 s: 0/28/56/84 s, the last cut at 90 s.
        assert_eq!(starts, vec![0, 28_000, 56_000, 84_000]);
        // 30 + 30 + 30 + 6 s of samples; the three 2 s overlaps are decoded
        // twice (90 + 3*2 = 96 s), which is what makes edge sentences whole.
        assert_eq!(total, 96 * 16_000);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn chunk_reader_resamples_stereo_other_rate() {
        // 20 s of 48 kHz stereo PCM16 -> 20 s of 16 kHz mono in one window.
        let rate = 48_000u32;
        let frames = 20 * rate as usize;
        let mut bytes = wav_header(1, 2, rate, 16, frames * 2 * 2);
        for i in 0..frames {
            let value = ((i as f64) * 0.01).sin() * 8000.0;
            let left = (value) as i16;
            let right = (value * 0.5) as i16;
            bytes.extend_from_slice(&left.to_le_bytes());
            bytes.extend_from_slice(&right.to_le_bytes());
        }
        let path = write_temp_wav("stereo", &bytes);
        let mut reader = WavChunkReader::open(path.to_str().unwrap()).expect("open chunk reader");
        assert_eq!(reader.info().sample_rate, rate);
        let (start_ms, chunk) = reader.next_chunk().expect("first chunk").expect("samples");
        assert_eq!(start_ms, 0);
        // 20 s of 48 kHz stereo downmixes to 20 s of 16 kHz mono: shorter
        // than one window, so the whole payload arrives in the first chunk.
        assert_eq!(chunk.len(), 20 * 16_000);
        assert!(
            chunk.iter().any(|sample| sample.abs() > 0.1),
            "downmixed stereo must carry signal"
        );
        assert!(reader.next_chunk().expect("second chunk").is_none());
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn chunk_reader_recovers_unpatched_zero_data_size() {
        // Streaming recorders often leave the `data` size at 0; the reader
        // must fall back to the bytes actually present.
        let frames = 5 * 16_000usize;
        let samples = pcm16_samples(16_000, frames);
        let mut bytes = wav_header(1, 1, 16_000, 16, 0);
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let path = write_temp_wav("unpatched", &bytes);
        let info = read_wav_info(path.to_str().unwrap()).expect("info");
        assert_eq!(info.data_bytes, u64::try_from(frames * 2).unwrap());
        assert_eq!(info.duration_ms, 5_000);
        let (start_ms, chunk) = WavChunkReader::open(path.to_str().unwrap())
            .expect("open")
            .next_chunk()
            .expect("next")
            .expect("samples");
        assert_eq!(start_ms, 0);
        assert_eq!(chunk.len(), frames);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn chunk_reader_rejects_missing_and_non_wav() {
        assert!(WavChunkReader::open("/nonexistent/essencia.wav").is_err());
        let path = write_temp_wav("bad", b"not a wav file at all......");
        assert!(WavChunkReader::open(path.to_str().unwrap()).is_err());
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn chunk_reader_never_decodes_trailing_metadata_chunk() {
        // 4 frames of PCM16 with a correct declared size, then a LIST
        // chunk appended after `data` (some writers do this): the
        // remaining-frame clamp keeps the metadata bytes out of the
        // decode instead of swallowing them as audio.
        let samples = [0i16, 16384, -16384, 8192];
        let mut bytes = wav_header(1, 1, 16_000, 16, samples.len() * 2);
        for sample in samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        bytes.extend_from_slice(b"LIST");
        bytes.extend_from_slice(&8u32.to_le_bytes());
        bytes.extend_from_slice(b"junkjunk");
        let path = write_temp_wav("metadata-clamp", &bytes);
        let mut reader = WavChunkReader::open(path.to_str().unwrap()).expect("open");
        assert_eq!(reader.info().frame_count, 4);
        let (_, chunk) = reader.next_chunk().expect("next").expect("samples");
        assert_eq!(chunk.len(), 4, "metadata bytes must never decode");
        assert!((chunk[1] - 0.5).abs() < 1e-6);
        assert!(reader.next_chunk().expect("second").is_none());
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn chunk_reader_decodes_pcm8_signed() {
        // 8-bit PCM is unsigned: 128 is silence, so every byte below it
        // is a negative amplitude and must decode below zero — the old
        // saturating-subtract decode clamped them to silence instead.
        // (Six frames: the window decoder interpolates pairs, so the
        // final frame alone never emits — five samples come out.)
        let raw = [0u8, 64, 128, 192, 255, 255];
        let mut bytes = wav_header(1, 1, 16_000, 8, raw.len());
        bytes.extend_from_slice(&raw);
        let path = write_temp_wav("pcm8", &bytes);
        let (_, chunk) = WavChunkReader::open(path.to_str().unwrap())
            .expect("open")
            .next_chunk()
            .expect("next")
            .expect("samples");
        assert_eq!(chunk.len(), raw.len() - 1);
        assert!(
            (chunk[0] + 1.0).abs() < 1e-6,
            "byte 0 is full-scale negative"
        );
        assert!((chunk[1] + 0.5).abs() < 1e-6);
        assert!(chunk[1] < 0.0, "below-128 bytes must be negative");
        assert!(chunk[2].abs() < 1e-6, "byte 128 is silence");
        assert!(chunk[3] > 0.0);
        assert!(chunk[4] > 0.0);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn read_wav_info_skips_list_info_chunk_before_data() {
        let frames = 16_000usize;
        let samples = pcm16_samples(16_000, frames);
        let data_len = (frames * 2) as u32;
        let list_payload = b"INFOIART\x06\x00\x00\x00Aesop\x00";
        let total = 4 + (8 + 16) + (8 + list_payload.len()) + (8 + frames * 2);
        let mut bytes = Vec::with_capacity(8 + total);
        bytes.extend_from_slice(b"RIFF");
        bytes.extend_from_slice(&(total as u32).to_le_bytes());
        bytes.extend_from_slice(b"WAVE");
        bytes.extend_from_slice(b"fmt ");
        bytes.extend_from_slice(&16u32.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes()); // PCM
        bytes.extend_from_slice(&1u16.to_le_bytes()); // mono
        bytes.extend_from_slice(&16_000u32.to_le_bytes());
        bytes.extend_from_slice(&32_000u32.to_le_bytes());
        bytes.extend_from_slice(&2u16.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(b"LIST");
        bytes.extend_from_slice(&(list_payload.len() as u32).to_le_bytes());
        bytes.extend_from_slice(list_payload);
        bytes.extend_from_slice(b"data");
        bytes.extend_from_slice(&data_len.to_le_bytes());
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let path = write_temp_wav("list-info", &bytes);
        let info = read_wav_info(path.to_str().unwrap()).expect("info");
        assert_eq!(info.duration_ms, 1_000);
        assert_eq!(
            inspect_wav_duration_ms(path.to_str().unwrap()).expect("dur"),
            1_000
        );
        let (_, chunk) = WavChunkReader::open(path.to_str().unwrap())
            .expect("open")
            .next_chunk()
            .expect("next")
            .expect("samples");
        assert_eq!(chunk.len(), frames);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn read_wav_info_skips_odd_sized_junk_chunk_with_pad_byte() {
        let frames = 8_000usize;
        let samples = pcm16_samples(16_000, frames);
        let data_len = (frames * 2) as u32;
        let junk_payload = b"hello"; // odd length (5) -> 1 pad byte on disk
        let total = 4 + (8 + 16) + (8 + 6) + (8 + frames * 2);
        let mut bytes = Vec::with_capacity(8 + total);
        bytes.extend_from_slice(b"RIFF");
        bytes.extend_from_slice(&(total as u32).to_le_bytes());
        bytes.extend_from_slice(b"WAVE");
        bytes.extend_from_slice(b"fmt ");
        bytes.extend_from_slice(&16u32.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes());
        bytes.extend_from_slice(&16_000u32.to_le_bytes());
        bytes.extend_from_slice(&32_000u32.to_le_bytes());
        bytes.extend_from_slice(&2u16.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(b"JUNK");
        bytes.extend_from_slice(&(junk_payload.len() as u32).to_le_bytes());
        bytes.extend_from_slice(junk_payload);
        bytes.push(0); // word-alignment pad byte
        bytes.extend_from_slice(b"data");
        bytes.extend_from_slice(&data_len.to_le_bytes());
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let path = write_temp_wav("odd-junk", &bytes);
        assert_eq!(
            inspect_wav_duration_ms(path.to_str().unwrap()).expect("dur"),
            500
        );
        let (_, chunk) = WavChunkReader::open(path.to_str().unwrap())
            .expect("open")
            .next_chunk()
            .expect("next")
            .expect("samples");
        assert_eq!(chunk.len(), frames);
        std::fs::remove_file(&path).ok();
    }

    #[test]
    fn read_wav_info_skips_extended_fmt_chunk() {
        let frames = 16_000usize;
        let samples = pcm16_samples(16_000, frames);
        let data_len = (frames * 2) as u32;
        let total = 4 + (8 + 18) + (8 + frames * 2);
        let mut bytes = Vec::with_capacity(8 + total);
        bytes.extend_from_slice(b"RIFF");
        bytes.extend_from_slice(&(total as u32).to_le_bytes());
        bytes.extend_from_slice(b"WAVE");
        bytes.extend_from_slice(b"fmt ");
        bytes.extend_from_slice(&18u32.to_le_bytes()); // cbSize=0 trailing 2 bytes
        bytes.extend_from_slice(&1u16.to_le_bytes());
        bytes.extend_from_slice(&1u16.to_le_bytes());
        bytes.extend_from_slice(&16_000u32.to_le_bytes());
        bytes.extend_from_slice(&32_000u32.to_le_bytes());
        bytes.extend_from_slice(&2u16.to_le_bytes());
        bytes.extend_from_slice(&16u16.to_le_bytes());
        bytes.extend_from_slice(&0u16.to_le_bytes()); // cbSize
        bytes.extend_from_slice(b"data");
        bytes.extend_from_slice(&data_len.to_le_bytes());
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let path = write_temp_wav("ext-fmt", &bytes);
        let info = read_wav_info(path.to_str().unwrap()).expect("info");
        assert_eq!(info.duration_ms, 1_000);
        let (_, chunk) = WavChunkReader::open(path.to_str().unwrap())
            .expect("open")
            .next_chunk()
            .expect("next")
            .expect("samples");
        assert_eq!(chunk.len(), frames);
        std::fs::remove_file(&path).ok();
    }
}
