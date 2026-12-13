//! Vault-authenticated pairing requests (`essencia-pair/v1`).
//!
//! Pure codec + crypto for the live mutual-pairing handshake: after
//! the out-of-band QR scan confirms both fingerprints, the requester
//! dials the peer on [`PAIR_ALPN`], sends a [`PairRequestPayload`]
//! sealed under the (already shared) vault key, and waits for the
//! peer's accept/decline. Only a device holding the vault key can
//! produce a request the peer will even open, so the sealed payload
//! is the authentication — a wrong-vault or tampered request fails
//! `open` and is never shown as a prompt. The peer additionally
//! checks that the QUIC `remote_id` equals `payload.node_id` (the
//! endpoint id claimed inside the sealed payload) before prompting,
//! so a third endpoint that somehow learned the vault cannot
//! impersonate the claimed node.
//!
//! This module is compiled unconditionally (no `store`/`iroh`
//! feature gates): desktop consumes it via `--no-default-features`
//! with zero rusqlite/uniffi baggage. It never sees entity plaintext
//! beyond the requester's own device label/id/public key/node id.

use essencia_core::crypto::{CryptoError, SealedEnvelope, VaultKey};
use essencia_core::ids::DeviceId;
use serde::{Deserialize, Serialize};
use thiserror::Error;

/// ALPN for the pairing-request protocol. Dedicated from the sync
/// ALPN (`essencia-sync/v1`) so `essencia-sync/v1` framing and its
/// golden vectors are untouched.
pub const PAIR_ALPN: &[u8] = b"essencia-pair/v1";

/// Associated data binding every sealed pair request to this
/// protocol version (a seal under any other AAD will not open here).
pub const PAIR_AAD: &[u8] = b"essencia-pair-v1";

/// Hard cap on one pair frame. A request carries a device id, a
/// label, a public key, and a node id — far below this; anything
/// larger is a hostile or corrupt pipe.
pub const MAX_PAIR_FRAME_BYTES: usize = 64 * 1024;

/// Who is asking to pair. Authenticated by the vault seal around it
/// and by the transport `remote_id` check on the serving side.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairRequestPayload {
    /// Requesting device's id.
    pub device_id: DeviceId,
    /// Human label shown in the peer's accept prompt.
    pub label: String,
    /// Requesting device's X25519 public key, URL-safe base64.
    pub public_key_b64: String,
    /// Requesting endpoint's `EndpointId` (64-char hex). The serving
    /// side requires this to equal the QUIC `remote_id`.
    pub node_id: String,
}

/// One wire message on `essencia-pair/v1`. Internally tagged with
/// `"t"` like the sync framing, so logs stay greppable.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum PairMessage {
    /// Vault-sealed [`PairRequestPayload`] (JSON inside the seal).
    Request {
        /// Sealed payload; opens only under the shared vault key
        /// with [`PAIR_AAD`].
        sealed: SealedEnvelope,
    },
    /// The peer's decision. Sent on the same QUIC connection the
    /// request arrived on, so it is bound to that endpoint.
    Response {
        /// `true` = accepted (the requester may sync immediately),
        /// `false` = declined or unauthenticatable.
        accepted: bool,
    },
}

/// Serializes `payload` as JSON and seals it under `vault` with
/// [`PAIR_AAD`].
pub fn seal_pair_request(
    payload: &PairRequestPayload,
    vault: &VaultKey,
) -> Result<SealedEnvelope, PairError> {
    let plaintext = serde_json::to_vec(payload).map_err(|_| PairError::Encode)?;
    SealedEnvelope::seal(vault, PAIR_AAD, &plaintext).map_err(PairError::from)
}

/// Opens a request sealed by [`seal_pair_request`]: wrong vault,
/// wrong AAD, or any tampering fails here and the payload is never
/// trusted (and never prompted on).
pub fn open_pair_request(
    sealed: &SealedEnvelope,
    vault: &VaultKey,
) -> Result<PairRequestPayload, PairError> {
    let plaintext = sealed.open(vault, PAIR_AAD)?;
    serde_json::from_slice(&plaintext).map_err(|_| PairError::DecodePayload)
}

/// Serializes one message as `len ++ json` (same shape as the sync
/// framing, own size cap).
pub fn encode_pair_frame(message: &PairMessage) -> Result<Vec<u8>, PairError> {
    let body = serde_json::to_vec(message).map_err(|_| PairError::Encode)?;
    if body.len() > MAX_PAIR_FRAME_BYTES {
        return Err(PairError::TooLarge(body.len()));
    }
    let mut out = Vec::with_capacity(4 + body.len());
    out.extend_from_slice(&(body.len() as u32).to_be_bytes());
    out.extend_from_slice(&body);
    Ok(out)
}

/// Incremental pair-frame reader; feed it whatever the pipe hands you.
#[derive(Default, Debug)]
pub struct PairDecoder {
    buf: Vec<u8>,
}

impl PairDecoder {
    /// Appends bytes and returns every complete message, keeping any
    /// partial frame for the next chunk.
    pub fn push(&mut self, bytes: &[u8]) -> Result<Vec<PairMessage>, PairError> {
        self.buf.extend_from_slice(bytes);
        let mut messages = Vec::new();
        loop {
            if self.buf.len() < 4 {
                break;
            }
            let len =
                u32::from_be_bytes([self.buf[0], self.buf[1], self.buf[2], self.buf[3]]) as usize;
            if len > MAX_PAIR_FRAME_BYTES {
                return Err(PairError::TooLarge(len));
            }
            if self.buf.len() < 4 + len {
                break;
            }
            let message =
                serde_json::from_slice(&self.buf[4..4 + len]).map_err(|_| PairError::Decode)?;
            messages.push(message);
            self.buf.drain(..4 + len);
        }
        Ok(messages)
    }

    /// Bytes currently buffered as an incomplete frame.
    pub fn pending(&self) -> usize {
        self.buf.len()
    }
}

/// Pairing-protocol failures. Nothing here is secret-bearing: no
/// vault key, payload, or ciphertext detail is included.
#[derive(Debug, Error)]
pub enum PairError {
    /// Request payload could not be serialized.
    #[error("failed to encode pair payload")]
    Encode,
    /// Sealed payload opened but is not a valid request payload.
    #[error("pair payload is malformed")]
    DecodePayload,
    /// Frame body is not valid JSON or not a known pair message.
    #[error("failed to decode pair frame")]
    Decode,
    /// Declared frame length exceeds `MAX_PAIR_FRAME_BYTES`.
    #[error("pair frame too large: {0} bytes")]
    TooLarge(usize),
    /// Seal/open failure: wrong vault, wrong AAD, or tampered
    /// ciphertext (details intentionally not distinguished).
    #[error(transparent)]
    Crypto(#[from] CryptoError),
    /// The sealed payload claims a `node_id` that is not the QUIC
    /// remote endpoint that sent it.
    #[error("pair request node id does not match the remote endpoint")]
    SpoofedNodeId,
    /// No response arrived within the decision wait.
    #[error("pair response timed out")]
    Timeout,
    /// The peer sent something other than the expected pair message.
    #[error("unexpected pair message")]
    UnexpectedMessage,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn payload() -> PairRequestPayload {
        PairRequestPayload {
            device_id: DeviceId::generate(),
            label: "Essencia Mobile".to_string(),
            public_key_b64: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".to_string(),
            node_id: "a".repeat(64),
        }
    }

    #[test]
    fn constants_are_the_frozen_wire_values() {
        assert_eq!(PAIR_ALPN, b"essencia-pair/v1");
        assert_eq!(PAIR_AAD, b"essencia-pair-v1");
    }

    #[test]
    fn seal_open_round_trips_the_payload() {
        let vault = VaultKey::generate();
        let original = payload();
        let sealed = seal_pair_request(&original, &vault).unwrap();
        assert_eq!(open_pair_request(&sealed, &vault).unwrap(), original);
        // Sealed bytes must not contain the plaintext label.
        let body = serde_json::to_vec(&sealed).unwrap();
        assert!(
            !body
                .windows(b"Essencia Mobile".len())
                .any(|w| w == b"Essencia Mobile")
        );
    }

    #[test]
    fn wrong_vault_is_rejected() {
        let vault = VaultKey::generate();
        let other = VaultKey::generate();
        let sealed = seal_pair_request(&payload(), &vault).unwrap();
        assert!(matches!(
            open_pair_request(&sealed, &other),
            Err(PairError::Crypto(_))
        ));
    }

    #[test]
    fn tampered_ciphertext_is_rejected() {
        let vault = VaultKey::generate();
        let mut sealed = seal_pair_request(&payload(), &vault).unwrap();
        sealed.ciphertext[0] ^= 0xff;
        assert!(matches!(
            open_pair_request(&sealed, &vault),
            Err(PairError::Crypto(_))
        ));
        // Wrong associated data rejects too.
        let mut resealed = seal_pair_request(&payload(), &vault).unwrap();
        resealed.v = 1;
        let plaintext = serde_json::to_vec(&payload()).unwrap();
        let wrong_aad = SealedEnvelope::seal(&vault, b"essencia-sync/v1", &plaintext).unwrap();
        assert!(open_pair_request(&wrong_aad, &vault).is_err());
    }

    #[test]
    fn frames_round_trip_and_split_decodes() {
        let vault = VaultKey::generate();
        let messages = vec![
            PairMessage::Request {
                sealed: seal_pair_request(&payload(), &vault).unwrap(),
            },
            PairMessage::Response { accepted: true },
            PairMessage::Response { accepted: false },
        ];
        let mut bytes = Vec::new();
        for message in &messages {
            bytes.extend(encode_pair_frame(message).unwrap());
        }
        let mut whole = PairDecoder::default();
        assert_eq!(whole.push(&bytes).unwrap(), messages);
        assert_eq!(whole.pending(), 0);

        let mut bytewise = PairDecoder::default();
        let mut seen = Vec::new();
        for byte in &bytes {
            seen.extend(bytewise.push(&[*byte]).unwrap());
        }
        assert_eq!(seen, messages);
    }

    #[test]
    fn an_oversized_declared_length_is_rejected() {
        let mut decoder = PairDecoder::default();
        let header = (MAX_PAIR_FRAME_BYTES as u32 + 1).to_be_bytes();
        assert!(matches!(decoder.push(&header), Err(PairError::TooLarge(_))));
    }

    #[test]
    fn a_garbage_body_is_a_decode_error() {
        let mut decoder = PairDecoder::default();
        let mut bytes = 8u32.to_be_bytes().to_vec();
        bytes.extend(b"not json");
        assert!(matches!(decoder.push(&bytes), Err(PairError::Decode)));
    }

    #[test]
    fn encoding_an_oversized_message_is_rejected() {
        let huge = PairMessage::Response { accepted: true };
        let mut big_payload = payload();
        big_payload.label = "x".repeat(MAX_PAIR_FRAME_BYTES);
        let vault = VaultKey::generate();
        let sealed = seal_pair_request(&big_payload, &vault).unwrap();
        let _ = huge;
        assert!(matches!(
            encode_pair_frame(&PairMessage::Request { sealed }),
            Err(PairError::TooLarge(_))
        ));
    }
}
