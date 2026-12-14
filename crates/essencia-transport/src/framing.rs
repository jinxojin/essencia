//! Length-prefixed JSON frames for the wire (`SYNC_PROTOCOL.md` §5).
//!
//! Frame = `u32` big-endian payload length + one JSON `Message`. Every
//! transport (LAN socket, iroh stream, node HTTP body) carries the same frames;
//! the codec is streaming-safe, so a reader may hand it arbitrary chunks.

use essencia_core::ids::{DeviceId, EntityId};
use essencia_core::sync::EventBatch;
use serde::{Deserialize, Serialize};
use thiserror::Error;

/// ACK addressed to `for_device`, sent by `acked_by`, confirming that the
/// receiver durably logged everything up to and including `last_event_id`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Ack {
    /// Device sending this ACK.
    pub acked_by: DeviceId,
    /// Device whose event log this ACK advances.
    pub for_device: DeviceId,
    /// Highest event id the receiver logged.
    pub last_event_id: EntityId,
}

/// One wire message. Internally tagged with `"t"` so logs stay greppable.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Message {
    /// First frame of every session: announces the sender's device id, so
    /// both sides know the peer-device cursor key before paging starts.
    /// Transport framing only (ADR-0002); not part of the frozen batch wire
    /// format.
    Hello { device: DeviceId },
    /// A page of sealed events in ascending log order.
    Batch { batch: EventBatch },
    /// Receipt for a delivered batch.
    Ack { ack: Ack },
    /// Our outbound side is finished; the stream is closed right after.
    Done,
    /// Our outbound batches are finished and ACKed by the peer. Sent
    /// before the blob phase: both sides recompute their `BlobWant`
    /// from the post-batch workspace only after this arrives, so a
    /// capture synced in this very session gets its blob in the same
    /// session (single-session media sync).
    BatchesDone,
    /// Blob phase opening: hashes (BLAKE3 hex) the sender is missing and
    /// wants the peer to send. Sent once per session by each side.
    BlobWant { hashes: Vec<String> },
    /// Start of one blob transfer (`hash` is its BLAKE3 hex digest).
    BlobBegin { hash: String, size: u64 },
    /// One chunk; `data` is base64 (no pad), `offset` its byte offset.
    BlobChunk {
        hash: String,
        offset: u64,
        data: String,
    },
    /// Last frame of one blob; the receiver verifies and ACKs.
    BlobEnd { hash: String },
    /// Receipt for one blob; `ok = false` means hash/size verification
    /// failed (or the blob exceeded the size cap) and it was discarded.
    BlobAck { hash: String, ok: bool },
    /// This side has sent every wanted blob it offers (or had none).
    /// Sent before `Done`; after it, no more `Blob*` frames arrive.
    BlobPhaseDone,
}

/// Hard cap on a single frame; pages are 256 events, so legitimate frames are
/// far below this. A larger declared length is a hostile or corrupt pipe.
pub const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;

/// Serializes one message as `len ++ json`.
pub fn encode_frame(message: &Message) -> Result<Vec<u8>, FrameError> {
    let body = serde_json::to_vec(message).map_err(|_| FrameError::Encode)?;
    if body.len() > MAX_FRAME_BYTES {
        return Err(FrameError::TooLarge(body.len()));
    }
    let mut out = Vec::with_capacity(4 + body.len());
    out.extend_from_slice(&(body.len() as u32).to_be_bytes());
    out.extend_from_slice(&body);
    Ok(out)
}

/// Incremental frame reader; feed it whatever the pipe hands you.
#[derive(Default, Debug)]
pub struct Decoder {
    buf: Vec<u8>,
}

impl Decoder {
    /// Appends bytes and returns every complete message, keeping any partial
    /// frame for the next chunk.
    pub fn push(&mut self, bytes: &[u8]) -> Result<Vec<Message>, FrameError> {
        self.buf.extend_from_slice(bytes);
        let mut messages = Vec::new();
        loop {
            if self.buf.len() < 4 {
                break;
            }
            let len =
                u32::from_be_bytes([self.buf[0], self.buf[1], self.buf[2], self.buf[3]]) as usize;
            if len > MAX_FRAME_BYTES {
                return Err(FrameError::TooLarge(len));
            }
            if self.buf.len() < 4 + len {
                break;
            }
            let message =
                serde_json::from_slice(&self.buf[4..4 + len]).map_err(|_| FrameError::Decode)?;
            messages.push(message);
            self.buf.drain(..4 + len);
        }
        // Defensive bound on retained bytes: with the declared-
        // length cap above an incomplete frame can never exceed
        // one max frame, and this keeps it that way if the loop
        // above ever changes.
        if self.buf.len() > 4 + MAX_FRAME_BYTES {
            return Err(FrameError::TooLarge(self.buf.len() - 4));
        }
        Ok(messages)
    }

    /// Bytes currently buffered as an incomplete frame.
    pub fn pending(&self) -> usize {
        self.buf.len()
    }
}

/// Codec failures. Nothing here is secret-bearing.
#[derive(Debug, Error)]
pub enum FrameError {
    /// Message could not be serialized.
    #[error("failed to encode frame")]
    Encode,
    /// Frame body is not valid JSON or not a known message.
    #[error("failed to decode frame")]
    Decode,
    /// Declared frame length exceeds `MAX_FRAME_BYTES`.
    #[error("frame too large: {0} bytes")]
    TooLarge(usize),
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_round_trip() {
        let msg = Message::Ack {
            ack: Ack {
                acked_by: DeviceId::generate(),
                for_device: DeviceId::generate(),
                last_event_id: EntityId::new(),
            },
        };
        let bytes = encode_frame(&msg).unwrap();
        let mut decoder = Decoder::default();
        assert_eq!(decoder.push(&bytes).unwrap(), vec![msg]);
        assert_eq!(decoder.pending(), 0);
    }

    #[test]
    fn a_frame_split_into_single_bytes_still_decodes() {
        let msg = Message::Ack {
            ack: Ack {
                acked_by: DeviceId::generate(),
                for_device: DeviceId::generate(),
                last_event_id: EntityId::new(),
            },
        };
        let bytes = encode_frame(&msg).unwrap();
        let mut decoder = Decoder::default();
        let mut seen = Vec::new();
        for byte in &bytes {
            seen.extend(decoder.push(&[*byte]).unwrap());
        }
        assert_eq!(seen, vec![msg]);
    }

    #[test]
    fn two_frames_in_one_chunk_both_emerge() {
        let a = Message::Ack {
            ack: Ack {
                acked_by: DeviceId::generate(),
                for_device: DeviceId::generate(),
                last_event_id: EntityId::new(),
            },
        };
        let b = Message::Batch {
            batch: EventBatch::new(DeviceId::generate(), Vec::new()),
        };
        let mut bytes = encode_frame(&a).unwrap();
        bytes.extend(encode_frame(&b).unwrap());
        let mut decoder = Decoder::default();
        assert_eq!(decoder.push(&bytes).unwrap(), vec![a, b]);
    }

    #[test]
    fn blob_frames_round_trip() {
        let messages = vec![
            Message::BatchesDone,
            Message::BlobWant {
                hashes: vec!["a".repeat(64)],
            },
            Message::BlobBegin {
                hash: "a".repeat(64),
                size: 3,
            },
            Message::BlobChunk {
                hash: "a".repeat(64),
                offset: 0,
                data: "eHk".to_string(),
            },
            Message::BlobEnd {
                hash: "a".repeat(64),
            },
            Message::BlobAck {
                hash: "a".repeat(64),
                ok: true,
            },
            Message::BlobPhaseDone,
        ];
        let mut bytes = Vec::new();
        for message in &messages {
            bytes.extend(encode_frame(message).unwrap());
        }
        let mut decoder = Decoder::default();
        assert_eq!(decoder.push(&bytes).unwrap(), messages);
    }

    #[test]
    fn an_oversized_declared_length_is_rejected() {
        let mut decoder = Decoder::default();
        let header = (MAX_FRAME_BYTES as u32 + 1).to_be_bytes();
        assert!(matches!(
            decoder.push(&header),
            Err(FrameError::TooLarge(_))
        ));
    }

    #[test]
    fn a_garbage_body_is_a_decode_error() {
        let mut decoder = Decoder::default();
        let mut bytes = 5u32.to_be_bytes().to_vec();
        bytes.extend(b"not json");
        assert!(matches!(decoder.push(&bytes), Err(FrameError::Decode)));
    }
}
