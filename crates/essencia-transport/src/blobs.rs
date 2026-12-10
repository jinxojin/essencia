//! Content-addressed blob transfer state machines (SYNC_PROTOCOL §6–7).
//!
//! Blobs (voice audio, screenshots) never travel inside sealed events:
//! events reference them by BLAKE3 hash, and this module moves the bytes.
//! `BlobSender` turns one in-memory blob into `Begin`/`Chunk`/`End`
//! frames; `BlobReceiver` reassembles, verifies the hash, and answers
//! with `BlobAck`. Both are pure state machines over `Message` — the
//! session loop in `iroh_transport` owns the sockets, exactly like
//! batches. A hostile or buggy peer can waste bandwidth but never land
//! corrupt bytes: mismatched/oversized blobs are discarded and ACKed
//! `ok = false` at `End` (never mid-stream, so frame order is preserved).

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use essencia_core::crypto::content_hash;

use crate::framing::Message;

/// Raw bytes per `BlobChunk` frame.
pub const BLOB_CHUNK_BYTES: usize = 64 * 1024;
/// Hard cap on one blob (256 MiB); larger transfers are discarded whole.
pub const MAX_BLOB_BYTES: u64 = 256 * 1024 * 1024;

/// What one side brings to the blob phase of a session.
#[derive(Clone, Debug, Default)]
pub struct BlobExchange {
    /// `(blake3_hex, bytes)` this side can send if the peer wants them.
    pub offer: Vec<(String, Vec<u8>)>,
    /// BLAKE3 hex digests this side is missing and wants the peer to send.
    pub wanted: Vec<String>,
}

impl BlobExchange {
    /// No blobs either way (plain sync-only session).
    pub fn empty() -> Self {
        Self::default()
    }
}

/// Sends one blob as a frame sequence. Constructing the sender verifies
/// the declared hash against the bytes once, up front.
#[derive(Debug)]
pub struct BlobSender {
    hash: String,
    data: Vec<u8>,
    offset: usize,
    began: bool,
    ended: bool,
}

impl BlobSender {
    /// Fails if `hash` is not the BLAKE3 of `data` or the blob is oversized.
    pub fn new(hash: impl Into<String>, data: Vec<u8>) -> Result<Self, BlobError> {
        let hash = hash.into();
        if data.len() as u64 > MAX_BLOB_BYTES {
            return Err(BlobError::TooLarge(data.len() as u64));
        }
        if content_hash(&data) != hash {
            return Err(BlobError::HashMismatch);
        }
        Ok(Self {
            hash,
            data,
            offset: 0,
            began: false,
            ended: false,
        })
    }

    /// The blob's hash.
    pub fn hash(&self) -> &str {
        &self.hash
    }

    /// Next frame to send, or `None` when the `End` frame has been issued.
    pub fn next_message(&mut self) -> Option<Message> {
        if !self.began {
            self.began = true;
            return Some(Message::BlobBegin {
                hash: self.hash.clone(),
                size: self.data.len() as u64,
            });
        }
        if self.ended {
            return None;
        }
        if self.offset < self.data.len() {
            let end = (self.offset + BLOB_CHUNK_BYTES).min(self.data.len());
            let chunk = &self.data[self.offset..end];
            let message = Message::BlobChunk {
                hash: self.hash.clone(),
                offset: self.offset as u64,
                data: URL_SAFE_NO_PAD.encode(chunk),
            };
            self.offset = end;
            return Some(message);
        }
        self.ended = true;
        Some(Message::BlobEnd {
            hash: self.hash.clone(),
        })
    }
}

#[derive(Debug)]
struct InProgress {
    hash: String,
    size: u64,
    buf: Vec<u8>,
}

#[derive(Debug)]
struct Discarding {
    hash: String,
    remaining: u64,
}

/// Reassembles and verifies incoming blobs, one at a time (the session
/// sends at most one blob per direction at a time).
#[derive(Default, Debug)]
pub struct BlobReceiver {
    current: Option<InProgress>,
    discarding: Option<Discarding>,
    completed: Vec<(String, Vec<u8>)>,
    failed: Vec<String>,
}

impl BlobReceiver {
    /// Feeds one frame; returns the `BlobAck` to write back, if any.
    /// Non-blob frames return `Ok(None)`. Protocol violations (chunk for
    /// no active blob, wrong offset, second `Begin`) are fatal errors —
    /// both peers are paired, so this means a bug, not an attack surface.
    pub fn handle(&mut self, message: &Message) -> Result<Option<Message>, BlobError> {
        match message {
            Message::BlobBegin { hash, size } => {
                if self.current.is_some() || self.discarding.is_some() {
                    return Err(BlobError::Protocol("BlobBegin while a blob is active"));
                }
                if *size > MAX_BLOB_BYTES || !is_blake3_hex(hash) {
                    self.discarding = Some(Discarding {
                        hash: hash.clone(),
                        remaining: *size,
                    });
                } else {
                    self.current = Some(InProgress {
                        hash: hash.clone(),
                        size: *size,
                        buf: Vec::with_capacity((*size as usize).min(1024 * 1024)),
                    });
                }
                Ok(None)
            }
            Message::BlobChunk { hash, offset, data } => {
                let decoded = URL_SAFE_NO_PAD
                    .decode(data)
                    .map_err(|_| BlobError::BadChunkEncoding)?;
                if let Some(discarding) = &mut self.discarding {
                    if discarding.hash != *hash {
                        return Err(BlobError::Protocol("chunk for non-discarded blob"));
                    }
                    discarding.remaining =
                        discarding.remaining.saturating_sub(decoded.len() as u64);
                    return Ok(None);
                }
                let current = self
                    .current
                    .as_mut()
                    .ok_or(BlobError::Protocol("chunk with no active blob"))?;
                if current.hash != *hash {
                    return Err(BlobError::Protocol("chunk hash mismatch"));
                }
                if *offset != current.buf.len() as u64 {
                    return Err(BlobError::Protocol("chunk out of order"));
                }
                current.buf.extend_from_slice(&decoded);
                if current.buf.len() as u64 > current.size {
                    return Err(BlobError::Protocol("chunks exceed declared size"));
                }
                Ok(None)
            }
            Message::BlobEnd { hash } => {
                if let Some(discarding) = self.discarding.take() {
                    if discarding.hash != *hash {
                        return Err(BlobError::Protocol("end for non-discarded blob"));
                    }
                    self.failed.push(hash.clone());
                    return Ok(Some(Message::BlobAck {
                        hash: hash.clone(),
                        ok: false,
                    }));
                }
                let current = self
                    .current
                    .take()
                    .ok_or(BlobError::Protocol("end with no active blob"))?;
                if current.hash != *hash {
                    return Err(BlobError::Protocol("end hash mismatch"));
                }
                let ok =
                    current.buf.len() as u64 == current.size && content_hash(&current.buf) == *hash;
                if ok {
                    self.completed.push((current.hash.clone(), current.buf));
                } else {
                    self.failed.push(hash.clone());
                }
                Ok(Some(Message::BlobAck {
                    hash: hash.clone(),
                    ok,
                }))
            }
            _ => Ok(None),
        }
    }

    /// Marks every wanted hash that never arrived (called when the peer
    /// signals `BlobPhaseDone`) as failed. Returns how many were newly
    /// marked, so the caller can surface them.
    pub fn mark_missing(&mut self, wanted: &[String]) -> usize {
        let mut newly = 0;
        for hash in wanted {
            let known = self.completed.iter().any(|(h, _)| h == hash)
                || self.failed.iter().any(|h| h == hash);
            if !known {
                self.failed.push(hash.clone());
                newly += 1;
            }
        }
        newly
    }

    /// Completed `(hash, bytes)` pairs, in arrival order.
    pub fn completed(&self) -> &[(String, Vec<u8>)] {
        &self.completed
    }

    /// Hashes that failed verification or never arrived.
    pub fn failed(&self) -> &[String] {
        &self.failed
    }

    /// Drains the completed blobs (session teardown).
    pub fn take_completed(&mut self) -> Vec<(String, Vec<u8>)> {
        std::mem::take(&mut self.completed)
    }
}

fn is_blake3_hex(hash: &str) -> bool {
    hash.len() == 64 && hash.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Blob failures. Secret-free; none of these ever kills a batch sync.
#[derive(Clone, Debug, PartialEq, Eq, thiserror::Error)]
pub enum BlobError {
    /// Declared hash does not match the bytes.
    #[error("blob hash mismatch")]
    HashMismatch,
    /// Blob exceeds `MAX_BLOB_BYTES`.
    #[error("blob too large: {0} bytes")]
    TooLarge(u64),
    /// Chunk payload was not valid base64.
    #[error("blob chunk is not valid base64")]
    BadChunkEncoding,
    /// Frames arrived out of protocol order.
    #[error("blob protocol violation: {0}")]
    Protocol(&'static str),
}

#[cfg(test)]
mod tests {
    use super::*;

    fn send_all(sender: &mut BlobSender, receiver: &mut BlobReceiver) -> Option<Message> {
        let mut ack = None;
        while let Some(message) = sender.next_message() {
            ack = receiver.handle(&message).unwrap();
        }
        ack
    }

    #[test]
    fn blob_round_trip_multi_chunk() {
        let data: Vec<u8> = (0u32..200_000).map(|i| (i % 251) as u8).collect();
        let hash = content_hash(&data);
        let mut sender = BlobSender::new(hash.clone(), data.clone()).unwrap();
        let mut receiver = BlobReceiver::default();
        let ack = send_all(&mut sender, &mut receiver);
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: hash.clone(),
                ok: true
            })
        );
        assert_eq!(receiver.completed().len(), 1);
        assert_eq!(receiver.completed()[0].0, hash);
        assert_eq!(receiver.completed()[0].1, data);
        assert!(receiver.failed().is_empty());
    }

    #[test]
    fn empty_blob_round_trips() {
        let hash = content_hash(b"");
        let mut sender = BlobSender::new(hash.clone(), Vec::<u8>::new()).unwrap();
        let mut receiver = BlobReceiver::default();
        let ack = send_all(&mut sender, &mut receiver);
        assert_eq!(ack, Some(Message::BlobAck { hash, ok: true }));
        assert_eq!(receiver.completed()[0].1, Vec::<u8>::new());
    }

    #[test]
    fn sender_rejects_mismatched_hash() {
        assert!(matches!(
            BlobSender::new("0".repeat(64), b"data".to_vec()),
            Err(BlobError::HashMismatch)
        ));
    }

    #[test]
    fn corrupt_chunk_fails_verification_and_leaves_no_completed_blob() {
        let data = b"voice bytes".to_vec();
        let hash = content_hash(&data);
        let mut sender = BlobSender::new(hash.clone(), data).unwrap();
        let mut receiver = BlobReceiver::default();
        let begin = sender.next_message().unwrap();
        receiver.handle(&begin).unwrap();
        // Corrupt the offset-0 chunk payload before End.
        let chunk = sender.next_message().unwrap();
        let corrupted = match &chunk {
            Message::BlobChunk { hash, offset, .. } => Message::BlobChunk {
                hash: hash.clone(),
                offset: *offset,
                data: URL_SAFE_NO_PAD.encode(b"garbage!!"),
            },
            other => panic!("expected chunk, got {other:?}"),
        };
        receiver.handle(&corrupted).unwrap();
        let end = sender.next_message().unwrap();
        let ack = receiver.handle(&end).unwrap();
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: hash.clone(),
                ok: false
            })
        );
        assert!(receiver.completed().is_empty());
        assert_eq!(receiver.failed(), [hash]);
    }

    #[test]
    fn oversized_blob_is_discarded_and_acked_false() {
        let mut receiver = BlobReceiver::default();
        let hash = "a".repeat(64);
        receiver
            .handle(&Message::BlobBegin {
                hash: hash.clone(),
                size: MAX_BLOB_BYTES + 1,
            })
            .unwrap();
        receiver
            .handle(&Message::BlobChunk {
                hash: hash.clone(),
                offset: 0,
                data: URL_SAFE_NO_PAD.encode(b"some bytes"),
            })
            .unwrap();
        let ack = receiver
            .handle(&Message::BlobEnd { hash: hash.clone() })
            .unwrap();
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: hash.clone(),
                ok: false
            })
        );
        assert!(receiver.completed().is_empty());
    }

    #[test]
    fn missing_wanted_hashes_are_marked_failed() {
        let mut receiver = BlobReceiver::default();
        let wanted = vec!["b".repeat(64), "c".repeat(64)];
        assert_eq!(receiver.mark_missing(&wanted), 2);
        assert_eq!(receiver.mark_missing(&wanted), 0);
    }

    #[test]
    fn out_of_order_chunk_is_a_protocol_error() {
        let mut receiver = BlobReceiver::default();
        let hash = content_hash(b"xy");
        receiver
            .handle(&Message::BlobBegin {
                hash: hash.clone(),
                size: 2,
            })
            .unwrap();
        assert!(matches!(
            receiver.handle(&Message::BlobChunk {
                hash,
                offset: 5,
                data: URL_SAFE_NO_PAD.encode(b"xy"),
            }),
            Err(BlobError::Protocol(_))
        ));
    }
}
