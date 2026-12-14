//! End-to-end cryptography for Essencia.
//!
//! Two keys exist per vault:
//!
//! * **Device identity** — an X25519 static keypair per install, used for the
//!   pairing handshake and (later) per-device key agreement.
//! * **Vault key** — one random 32-byte symmetric key per vault, distributed
//!   only inside the QR pairing payload. All synced entity payloads and media
//!   chunks are sealed with ChaCha20-Poly1305 under this key, with the
//!   `(device, event)` pair bound as associated data so a ciphertext cannot be
//!   replayed under another device's or event's identity.
//!
//! Nothing here talks to the network or to storage; the transport layer only
//! ever sees [`SealedEnvelope`] bytes.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use serde::{Deserialize, Serialize};
use x25519_dalek::{PublicKey, StaticSecret};
use zeroize::{Zeroize, ZeroizeOnDrop};

use crate::ids::DeviceId;

/// Nonce length used by ChaCha20-Poly1305.
pub const NONCE_LEN: usize = 12;
/// Vault/device key length.
pub const KEY_LEN: usize = 32;

/// An X25519 device identity.
///
/// The secret is zeroized on drop and never serialized by `Debug`.
pub struct DeviceIdentity {
    secret: [u8; KEY_LEN],
    public: [u8; KEY_LEN],
}

impl DeviceIdentity {
    /// Generates a fresh identity from the OS CSPRNG.
    pub fn generate() -> Self {
        let mut secret = [0u8; KEY_LEN];
        getrandom::fill(&mut secret).expect("OS CSPRNG unavailable");
        Self::from_secret(secret)
    }

    /// Restores an identity from its 32 secret bytes.
    pub fn from_secret(secret: [u8; KEY_LEN]) -> Self {
        let static_secret = StaticSecret::from(secret);
        let public = PublicKey::from(&static_secret).to_bytes();
        Self { secret, public }
    }

    /// The X25519 public key bytes.
    pub fn public_bytes(&self) -> [u8; KEY_LEN] {
        self.public
    }

    /// The X25519 public key as URL-safe unpadded base64 (wire form).
    pub fn public_base64(&self) -> String {
        URL_SAFE_NO_PAD.encode(self.public)
    }

    /// The raw secret bytes. Callers must persist them in platform secure
    /// storage (Android Keystore-wrapped file / desktop keyring), never in
    /// SQLite or logs.
    pub fn secret_bytes(&self) -> [u8; KEY_LEN] {
        self.secret
    }

    /// Derives the shared secret with a peer public key.
    pub fn shared_secret(&self, peer: &[u8; KEY_LEN]) -> [u8; KEY_LEN] {
        let secret = StaticSecret::from(self.secret);
        secret.diffie_hellman(&PublicKey::from(*peer)).to_bytes()
    }
}

impl std::fmt::Debug for DeviceIdentity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DeviceIdentity")
            .field("public", &URL_SAFE_NO_PAD.encode(self.public))
            .finish_non_exhaustive()
    }
}

impl Drop for DeviceIdentity {
    fn drop(&mut self) {
        self.secret.zeroize();
    }
}

/// The symmetric vault key. Zeroized on drop; never logged.
#[derive(Clone, Zeroize, ZeroizeOnDrop)]
pub struct VaultKey([u8; KEY_LEN]);

impl VaultKey {
    /// Generates a fresh random vault key (first device in a vault).
    pub fn generate() -> Self {
        let mut bytes = [0u8; KEY_LEN];
        getrandom::fill(&mut bytes).expect("OS CSPRNG unavailable");
        Self(bytes)
    }

    /// Wraps existing key bytes.
    pub const fn from_bytes(bytes: [u8; KEY_LEN]) -> Self {
        Self(bytes)
    }

    /// Borrows the raw key bytes.
    pub fn as_bytes(&self) -> &[u8; KEY_LEN] {
        &self.0
    }

    /// URL-safe unpadded base64 (used only inside the pairing payload).
    pub fn to_base64(&self) -> String {
        URL_SAFE_NO_PAD.encode(self.0)
    }

    /// Parses URL-safe unpadded base64.
    pub fn from_base64(raw: &str) -> Result<Self, CryptoError> {
        let bytes = URL_SAFE_NO_PAD
            .decode(raw)
            .map_err(|_| CryptoError::InvalidKey)?;
        let array: [u8; KEY_LEN] = bytes.try_into().map_err(|_| CryptoError::InvalidKey)?;
        Ok(Self(array))
    }

    fn cipher(&self) -> ChaCha20Poly1305 {
        ChaCha20Poly1305::new_from_slice(&self.0).expect("key length is checked at construction")
    }
}

/// A sealed (encrypted + authenticated) payload.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct SealedEnvelope {
    /// Envelope version, currently `1`.
    pub v: u8,
    /// 12-byte nonce, base64url in JSON.
    #[serde(with = "nonce_serde")]
    pub nonce: [u8; NONCE_LEN],
    /// Ciphertext (with appended Poly1305 tag), base64url in JSON.
    #[serde(with = "bytes_serde")]
    pub ciphertext: Vec<u8>,
}

impl SealedEnvelope {
    /// Seals `plaintext` with a fresh random nonce.
    pub fn seal(
        key: &VaultKey,
        associated_data: &[u8],
        plaintext: &[u8],
    ) -> Result<Self, CryptoError> {
        let mut nonce = [0u8; NONCE_LEN];
        getrandom::fill(&mut nonce).map_err(|_| CryptoError::Random)?;
        let nonce_ref = Nonce::from(nonce);
        let ciphertext = key
            .cipher()
            .encrypt(
                &nonce_ref,
                Payload {
                    msg: plaintext,
                    aad: associated_data,
                },
            )
            .map_err(|_| CryptoError::Seal)?;
        Ok(Self {
            v: 1,
            nonce,
            ciphertext,
        })
    }

    /// Opens the envelope, verifying associated data and tag.
    pub fn open(&self, key: &VaultKey, associated_data: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if self.v != 1 {
            return Err(CryptoError::UnsupportedVersion(self.v));
        }
        key.cipher()
            .decrypt(
                &Nonce::from(self.nonce),
                Payload {
                    msg: &self.ciphertext,
                    aad: associated_data,
                },
            )
            .map_err(|_| CryptoError::Open)
    }
}

/// Builds the associated data that binds a ciphertext to one device + event.
pub fn event_aad(device: &DeviceId, event_id: &crate::ids::EntityId) -> Vec<u8> {
    format!("essencia/v1/{device}/{event_id}").into_bytes()
}

/// BLAKE3 hex digest of a byte slice (content address for media blobs).
pub fn content_hash(bytes: &[u8]) -> String {
    blake3::hash(bytes).to_hex().to_string()
}

/// True when `raw` is a canonical blob hash: exactly 64 lowercase
/// hex characters, as produced by [`content_hash`]. Anything else
/// (upper-case, path separators, traversal tricks) must never be
/// joined onto a blob directory.
pub fn is_valid_blob_hash(raw: &str) -> bool {
    raw.len() == 64
        && raw
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Verifies a blob against its expected BLAKE3 hex digest.
pub fn verify_content(expected_hex: &str, bytes: &[u8]) -> bool {
    blake3::hash(bytes).to_hex().as_str() == expected_hex
}

/// Cryptography failures.
#[derive(Debug, thiserror::Error)]
pub enum CryptoError {
    /// The OS CSPRNG failed.
    #[error("random number generator unavailable")]
    Random,
    /// A key was not 32 bytes / not valid base64.
    #[error("invalid key material")]
    InvalidKey,
    /// Encryption failed (should not happen for valid inputs).
    #[error("failed to seal payload")]
    Seal,
    /// Authentication failed: wrong key, tampered ciphertext, or wrong AAD.
    #[error("failed to open sealed payload")]
    Open,
    /// Envelope version is newer than this build understands.
    #[error("unsupported envelope version {0}")]
    UnsupportedVersion(u8),
}

mod bytes_serde {
    use base64::Engine;
    use base64::engine::general_purpose::URL_SAFE_NO_PAD;
    use serde::{Deserialize, Deserializer, Serializer};

    pub fn serialize<S: Serializer>(bytes: &[u8], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&URL_SAFE_NO_PAD.encode(bytes))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<u8>, D::Error> {
        let raw = String::deserialize(d)?;
        URL_SAFE_NO_PAD
            .decode(raw)
            .map_err(serde::de::Error::custom)
    }
}

mod nonce_serde {
    use base64::Engine;
    use base64::engine::general_purpose::URL_SAFE_NO_PAD;
    use serde::{Deserialize, Deserializer, Serializer};

    pub fn serialize<S: Serializer>(nonce: &[u8; 12], s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&URL_SAFE_NO_PAD.encode(nonce))
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<[u8; 12], D::Error> {
        let raw = String::deserialize(d)?;
        let bytes = URL_SAFE_NO_PAD
            .decode(raw)
            .map_err(serde::de::Error::custom)?;
        bytes
            .try_into()
            .map_err(|_| serde::de::Error::custom("nonce must be 12 bytes"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ids::EntityId;

    #[test]
    fn seal_open_round_trip() {
        let key = VaultKey::generate();
        let device = DeviceId::generate();
        let event = EntityId::new();
        let aad = event_aad(&device, &event);
        let sealed = SealedEnvelope::seal(&key, &aad, b"{\"title\":\"hi\"}").unwrap();
        assert_eq!(sealed.open(&key, &aad).unwrap(), b"{\"title\":\"hi\"}");
    }

    #[test]
    fn tampered_ciphertext_is_rejected() {
        let key = VaultKey::generate();
        let mut sealed = SealedEnvelope::seal(&key, b"aad", b"payload").unwrap();
        sealed.ciphertext[0] ^= 0x01;
        assert!(sealed.open(&key, b"aad").is_err());
    }

    #[test]
    fn wrong_aad_or_key_is_rejected() {
        let key = VaultKey::generate();
        let other = VaultKey::generate();
        let sealed = SealedEnvelope::seal(&key, b"aad", b"payload").unwrap();
        assert!(sealed.open(&key, b"other-aad").is_err());
        assert!(sealed.open(&other, b"aad").is_err());
    }

    #[test]
    fn device_identity_agrees_on_shared_secret() {
        let a = DeviceIdentity::generate();
        let b = DeviceIdentity::generate();
        assert_eq!(
            a.shared_secret(&b.public_bytes()),
            b.shared_secret(&a.public_bytes())
        );
        assert_eq!(
            DeviceIdentity::from_secret(a.secret_bytes()).public_bytes(),
            a.public_bytes()
        );
    }

    #[test]
    fn vault_key_base64_round_trips_and_rejects_short_keys() {
        let key = VaultKey::generate();
        assert_eq!(
            VaultKey::from_base64(&key.to_base64()).unwrap().as_bytes(),
            key.as_bytes()
        );
        assert!(VaultKey::from_base64("AAAA").is_err());
    }

    #[test]
    fn content_hash_is_stable_and_verifiable() {
        let hash = content_hash(b"hello");
        assert_eq!(hash.len(), 64);
        assert!(verify_content(&hash, b"hello"));
        assert!(!verify_content(&hash, b"hello!"));
    }
}
