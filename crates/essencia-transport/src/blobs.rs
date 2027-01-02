//! Content-addressed blob transfer state machines (SYNC_PROTOCOL §6–7).
//!
//! Blobs (voice audio, screenshots) never travel inside sealed events:
//! events reference them by BLAKE3 hash, and this module moves the bytes.
//! `BlobSender` turns one blob (in memory, or streaming from a
//! reader/file — ADR-0006 slice 7) into `Begin`/`Chunk`/`End`
//! frames; `BlobReceiver` reassembles, verifies the hash, and answers
//! with `BlobAck`. Both are pure state machines over `Message` — the
//! session loop in `iroh_transport` owns the sockets, exactly like
//! batches. A hostile or buggy peer can waste bandwidth but never land
//! corrupt bytes: mismatched/oversized blobs are discarded and ACKed
//! `ok = false` at `End` (never mid-stream, so frame order is preserved).

use std::fmt;
use std::io::Read;
use std::path::PathBuf;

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
    /// Blobs this side can send if the peer wants them.
    pub offer: Vec<BlobOffer>,
    /// BLAKE3 hex digests this side is missing and wants the peer to send.
    pub wanted: Vec<String>,
    /// When set, the exchange is *dynamic*: after both sides finish
    /// batches (see `Message::BatchesDone`) the session recomputes
    /// offers (every blob file in this directory) and wants (blob
    /// hashes referenced by the post-batch workspace, filtered by
    /// the synced `SyncPrefs`, that are missing locally) from the
    /// live workspace instead of using the static lists above. This
    /// is what makes a capture synced in this session receive its
    /// blob in the same session, and a prefs flip take effect
    /// immediately.
    pub blob_dir: Option<PathBuf>,
}

impl BlobExchange {
    /// No blobs either way (plain sync-only session).
    pub fn empty() -> Self {
        Self::default()
    }

    /// A dynamic exchange over the shell's blob directory (files
    /// named by their BLAKE3 hash; recomputed post-batch).
    pub fn dynamic(blob_dir: impl Into<PathBuf>) -> Self {
        Self {
            offer: Vec::new(),
            wanted: Vec::new(),
            blob_dir: Some(blob_dir.into()),
        }
    }

    /// Whether this exchange is recomputed post-batch from a blob dir.
    pub fn is_dynamic(&self) -> bool {
        self.blob_dir.is_some()
    }
}

/// One offered blob: either already in memory, or a file to stream
/// from disk chunk by chunk (the shell's blob store — no whole-file
/// buffering for large voice recordings, ADR-0006 slice 7).
#[derive(Clone, Debug)]
pub enum BlobOffer {
    Memory {
        hash: String,
        data: Vec<u8>,
    },
    File {
        hash: String,
        path: PathBuf,
        size: u64,
    },
}

impl BlobOffer {
    pub fn memory(hash: impl Into<String>, data: Vec<u8>) -> Self {
        Self::Memory {
            hash: hash.into(),
            data,
        }
    }

    pub fn file(hash: impl Into<String>, path: impl Into<PathBuf>, size: u64) -> Self {
        Self::File {
            hash: hash.into(),
            path: path.into(),
            size,
        }
    }

    /// The BLAKE3 hex digest addressing this blob.
    pub fn hash(&self) -> &str {
        match self {
            Self::Memory { hash, .. } => hash,
            Self::File { hash, .. } => hash,
        }
    }

    /// Builds the sender for this offer (file opened lazily here, so
    /// unwanted offers cost nothing).
    pub fn sender(&self) -> Result<BlobSender, BlobError> {
        match self {
            Self::Memory { hash, data } => BlobSender::new(hash.clone(), data.clone()),
            Self::File { hash, path, size } => {
                let file = std::fs::File::open(path).map_err(|_| BlobError::Io)?;
                BlobSender::new_reader(hash.clone(), *size, file)
            }
        }
    }
}

/// Sends one blob as a frame sequence. The in-memory constructor
/// verifies the declared hash against the bytes once, up front; the
/// reader constructor cannot (it would have to read the whole blob
/// first), so it hashes incrementally while sending and the receiver
/// remains the verifier — a corrupt source is ACKed `ok = false`.
pub struct BlobSender {
    hash: String,
    size: u64,
    offset: u64,
    began: bool,
    ended: bool,
    source: SenderSource,
}

enum SenderSource {
    Memory {
        data: Vec<u8>,
    },
    Reader {
        reader: Box<dyn Read + Send>,
        // Boxed: the hasher state is ~2 KiB, inline it would bloat
        // every sender (clippy::large_enum_variant).
        hasher: Box<blake3::Hasher>,
        read_failed: bool,
    },
}

impl fmt::Debug for BlobSender {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("BlobSender")
            .field("hash", &self.hash)
            .field("size", &self.size)
            .field("offset", &self.offset)
            .field("began", &self.began)
            .field("ended", &self.ended)
            .finish_non_exhaustive()
    }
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
            size: data.len() as u64,
            hash,
            offset: 0,
            began: false,
            ended: false,
            source: SenderSource::Memory { data },
        })
    }

    /// Streaming sender over any reader (e.g. an open blob file).
    /// `size` is the declared blob length; reads stop there even if
    /// the reader is longer. Fails only on an oversized declaration —
    /// hash mismatches surface as a failed receiver ACK.
    pub fn new_reader(
        hash: impl Into<String>,
        size: u64,
        reader: impl Read + Send + 'static,
    ) -> Result<Self, BlobError> {
        if size > MAX_BLOB_BYTES {
            return Err(BlobError::TooLarge(size));
        }
        Ok(Self {
            hash: hash.into(),
            size,
            offset: 0,
            began: false,
            ended: false,
            source: SenderSource::Reader {
                reader: Box::new(reader),
                hasher: Box::new(blake3::Hasher::new()),
                read_failed: false,
            },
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
                size: self.size,
            });
        }
        if self.ended {
            return None;
        }
        match &mut self.source {
            SenderSource::Memory { data } => {
                let start = self.offset as usize;
                if start < data.len() {
                    let end = (start + BLOB_CHUNK_BYTES).min(data.len());
                    let message = Message::BlobChunk {
                        hash: self.hash.clone(),
                        offset: self.offset,
                        data: URL_SAFE_NO_PAD.encode(&data[start..end]),
                    };
                    self.offset = end as u64;
                    Some(message)
                } else {
                    self.ended = true;
                    Some(Message::BlobEnd {
                        hash: self.hash.clone(),
                    })
                }
            }
            SenderSource::Reader {
                reader,
                hasher,
                read_failed,
            } => {
                if *read_failed || self.offset >= self.size {
                    self.ended = true;
                    return Some(Message::BlobEnd {
                        hash: self.hash.clone(),
                    });
                }
                let want = ((self.size - self.offset) as usize).min(BLOB_CHUNK_BYTES);
                let mut buf = vec![0u8; want];
                let mut filled = 0usize;
                while filled < want {
                    match reader.read(&mut buf[filled..]) {
                        Ok(0) => break,
                        Ok(n) => filled += n,
                        Err(_) => {
                            *read_failed = true;
                            break;
                        }
                    }
                }
                if filled == 0 {
                    // EOF (or read error) before the declared size:
                    // end truncated; the receiver rejects on size/hash.
                    self.ended = true;
                    return Some(Message::BlobEnd {
                        hash: self.hash.clone(),
                    });
                }
                hasher.update(&buf[..filled]);
                let message = Message::BlobChunk {
                    hash: self.hash.clone(),
                    offset: self.offset,
                    data: URL_SAFE_NO_PAD.encode(&buf[..filled]),
                };
                self.offset += filled as u64;
                Some(message)
            }
        }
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
                // Validate state before decoding: a discarded blob
                // must never pay (or fail on) base64 decoding — its
                // documented outcome is discard + ACK false at End,
                // whatever the chunk bytes look like — and an active
                // blob rejects oversized chunks by encoded length
                // before allocating the decoded copy.
                if let Some(discarding) = &mut self.discarding {
                    if discarding.hash != *hash {
                        return Err(BlobError::Protocol("chunk for non-discarded blob"));
                    }
                    discarding.remaining = discarding
                        .remaining
                        .saturating_sub(decoded_len_estimate(data.len()));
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
                let remaining = current.size - current.buf.len() as u64;
                let decoded_len = decoded_len_estimate(data.len());
                if decoded_len > BLOB_CHUNK_BYTES as u64 {
                    return Err(BlobError::Protocol("chunk exceeds 64 KiB chunk size"));
                }
                if decoded_len > remaining {
                    return Err(BlobError::Protocol("chunks exceed declared size"));
                }
                let decoded = URL_SAFE_NO_PAD
                    .decode(data)
                    .map_err(|_| BlobError::BadChunkEncoding)?;
                if decoded.len() as u64 > remaining {
                    return Err(BlobError::Protocol("chunks exceed declared size"));
                }
                current.buf.extend_from_slice(&decoded);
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

/// Exact decoded length of a valid unpadded base64 string of
/// `encoded_len` chars (an upper bound for invalid lengths, which
/// the decoder then rejects). Lets the receiver bound a chunk
/// before allocating its decoded copy.
fn decoded_len_estimate(encoded_len: usize) -> u64 {
    let full = (encoded_len / 4) as u64 * 3;
    let tail = match encoded_len % 4 {
        0 => 0,
        2 => 1,
        _ => 2,
    };
    full + tail
}

fn is_blake3_hex(hash: &str) -> bool {
    // Lowercase only, matching `content_hash` output exactly:
    // an upper-case "hash" could never verify against real bytes.
    hash.len() == 64
        && hash
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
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
    /// The blob source (file) could not be opened/read.
    #[error("blob source read failed")]
    Io,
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
    #[test]
    fn oversized_chunk_is_rejected_before_extending_and_receiver_recovers() {
        let data = b"tiny".to_vec();
        let hash = content_hash(&data);
        let mut receiver = BlobReceiver::default();
        receiver
            .handle(&Message::BlobBegin {
                hash: hash.clone(),
                size: data.len() as u64,
            })
            .unwrap();
        // A chunk far larger than the declared blob (and than the
        // 64 KiB protocol chunk) is rejected without touching buf.
        let err = receiver.handle(&Message::BlobChunk {
            hash: hash.clone(),
            offset: 0,
            data: URL_SAFE_NO_PAD.encode(vec![7u8; BLOB_CHUNK_BYTES + 1]),
        });
        assert!(matches!(err, Err(BlobError::Protocol(_))), "{err:?}");
        // The correct chunk still completes the blob afterwards.
        receiver
            .handle(&Message::BlobChunk {
                hash: hash.clone(),
                offset: 0,
                data: URL_SAFE_NO_PAD.encode(&data),
            })
            .unwrap();
        let ack = receiver
            .handle(&Message::BlobEnd { hash: hash.clone() })
            .unwrap();
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: hash.clone(),
                ok: true
            })
        );
        assert_eq!(receiver.completed(), [(hash, data)]);
    }

    #[test]
    fn discarded_blob_never_decodes_chunk_data() {
        // Garbage base64 in discard mode is not a fatal encoding
        // error: the blob is discarded and ACKed false at End.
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
                data: "!!!not-base64!!!".to_string(),
            })
            .unwrap();
        let ack = receiver
            .handle(&Message::BlobEnd { hash: hash.clone() })
            .unwrap();
        assert_eq!(ack, Some(Message::BlobAck { hash, ok: false }));
        assert!(receiver.completed().is_empty());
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
    fn reader_round_trip_multi_chunk() {
        use std::io::Cursor;
        let data: Vec<u8> = (0u32..200_000).map(|i| (i % 251) as u8).collect();
        let hash = content_hash(&data);
        let mut sender =
            BlobSender::new_reader(hash.clone(), data.len() as u64, Cursor::new(data.clone()))
                .unwrap();
        let mut receiver = BlobReceiver::default();
        let ack = send_all(&mut sender, &mut receiver);
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: hash.clone(),
                ok: true
            })
        );
        assert_eq!(receiver.completed(), [(hash, data)]);
    }

    #[test]
    fn reader_shorter_than_declared_fails_at_receiver() {
        use std::io::Cursor;
        let data = b"short".to_vec();
        let hash = content_hash(&data);
        // Declared size lies (10 > 5 bytes available): the receiver
        // must ACK false and keep nothing.
        let mut sender = BlobSender::new_reader(hash.clone(), 10, Cursor::new(data)).unwrap();
        let mut receiver = BlobReceiver::default();
        let ack = send_all(&mut sender, &mut receiver);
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
    fn reader_corruption_fails_verification_at_receiver() {
        use std::io::Cursor;
        let data = b"voice bytes".to_vec();
        let wrong_hash = content_hash(b"different bytes");
        let mut sender =
            BlobSender::new_reader(wrong_hash.clone(), data.len() as u64, Cursor::new(data))
                .unwrap();
        let mut receiver = BlobReceiver::default();
        let ack = send_all(&mut sender, &mut receiver);
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: wrong_hash.clone(),
                ok: false
            })
        );
        assert!(receiver.completed().is_empty());
    }

    #[test]
    fn new_reader_rejects_oversized_declaration() {
        use std::io::Cursor;
        assert!(matches!(
            BlobSender::new_reader("a".repeat(64), MAX_BLOB_BYTES + 1, Cursor::new(vec![])),
            Err(BlobError::TooLarge(_))
        ));
    }

    #[test]
    fn file_offer_streams_from_disk() {
        let data: Vec<u8> = (0u32..90_000).map(|i| (i % 241) as u8).collect();
        let hash = content_hash(&data);
        let path = std::env::temp_dir().join(format!(
            "essencia-blob-offer-test-{}-{hash}",
            std::process::id()
        ));
        std::fs::write(&path, &data).unwrap();
        let offer = BlobOffer::file(hash.clone(), &path, data.len() as u64);
        let mut sender = offer.sender().unwrap();
        let mut receiver = BlobReceiver::default();
        let ack = send_all(&mut sender, &mut receiver);
        let _ = std::fs::remove_file(&path);
        assert_eq!(
            ack,
            Some(Message::BlobAck {
                hash: hash.clone(),
                ok: true
            })
        );
        assert_eq!(receiver.completed(), [(hash, data)]);
    }

    #[test]
    fn memory_offer_still_verifies_hash_up_front() {
        let offer = BlobOffer::memory("0".repeat(64), b"data".to_vec());
        assert!(matches!(offer.sender(), Err(BlobError::HashMismatch)));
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
