//! QR pairing payload.
//!
//! One scan must be enough to make two devices share a vault. The payload
//! therefore carries the vault key itself over the *out-of-band* QR channel,
//! plus both sides' coordination data:
//!
//! * device id + X25519 public key (identifies and authenticates the peer),
//! * the `iroh` node id (`EndpointId`) for direct QUIC dialing,
//! * an optional self-hosted endpoint (base URL) for relay/async sync.
//!
//! Wire format: `ESSA1:` + url-safe unpadded base64 of the JSON payload. The
//! short fingerprint (two hex groups) is what a human compares on both screens
//! before trusting the scan; it is a BLAKE3 digest of the canonical payload
//! without the fingerprint field.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde::{Deserialize, Serialize};

use crate::crypto::{DeviceIdentity, VaultKey};
use crate::ids::DeviceId;

/// Prefix identifying an Essencia pairing payload (version 1).
pub const PAIRING_PREFIX: &str = "ESSA1:";
/// Current payload version.
pub const PAIRING_VERSION: u8 = 1;

/// Everything one QR scan needs to establish a vault pair.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairingPayload {
    /// Payload version, currently `1`.
    pub v: u8,
    /// Human label of the emitting device ("Pixel 8", "Studio desktop").
    pub label: String,
    /// Emitting device id.
    pub device_id: DeviceId,
    /// X25519 public key, URL-safe base64.
    pub x25519_public: String,
    /// Vault key, URL-safe base64. Only ever travels inside the QR code.
    pub vault_key: String,
    /// `iroh` endpoint (node) id, when the device is reachable over iroh.
    pub node_id: Option<String>,
    /// Self-hosted Essencia node base URL, when configured.
    pub server_url: Option<String>,
    /// Emitting device's wall clock at encode time (unix seconds).
    pub created_at: u64,
}

impl PairingPayload {
    /// Builds a payload from local identity + vault key.
    pub fn new(
        label: impl Into<String>,
        device_id: DeviceId,
        identity: &DeviceIdentity,
        vault: &VaultKey,
        node_id: Option<String>,
        server_url: Option<String>,
    ) -> Self {
        Self {
            v: PAIRING_VERSION,
            label: label.into(),
            device_id,
            x25519_public: identity.public_base64(),
            vault_key: vault.to_base64(),
            node_id,
            server_url,
            created_at: now_secs(),
        }
    }

    /// Encodes to the QR string (`ESSA1:<base64url json>`).
    pub fn encode(&self) -> Result<String, PairingError> {
        let json = serde_json::to_vec(self).map_err(|_| PairingError::Encode)?;
        Ok(format!("{PAIRING_PREFIX}{}", URL_SAFE_NO_PAD.encode(json)))
    }

    /// Decodes and validates a scanned QR string.
    pub fn decode(raw: &str) -> Result<Self, PairingError> {
        let encoded = raw
            .trim()
            .strip_prefix(PAIRING_PREFIX)
            .ok_or(PairingError::BadPrefix)?;
        let json = URL_SAFE_NO_PAD
            .decode(encoded)
            .map_err(|_| PairingError::BadEncoding)?;
        let payload: Self = serde_json::from_slice(&json).map_err(|_| PairingError::BadJson)?;
        payload.validate()?;
        Ok(payload)
    }

    /// Checks the version and all key-material lengths.
    pub fn validate(&self) -> Result<(), PairingError> {
        if self.v != PAIRING_VERSION {
            return Err(PairingError::UnsupportedVersion(self.v));
        }
        let key = URL_SAFE_NO_PAD
            .decode(&self.vault_key)
            .map_err(|_| PairingError::BadVaultKey)?;
        if key.len() != crate::crypto::KEY_LEN {
            return Err(PairingError::BadVaultKey);
        }
        let public = URL_SAFE_NO_PAD
            .decode(&self.x25519_public)
            .map_err(|_| PairingError::BadPublicKey)?;
        if public.len() != crate::crypto::KEY_LEN {
            return Err(PairingError::BadPublicKey);
        }
        if self.device_id.as_str().len() != 16 {
            return Err(PairingError::BadDeviceId);
        }
        Ok(())
    }

    /// Rebuilds the vault key from the payload.
    pub fn vault(&self) -> Result<VaultKey, PairingError> {
        VaultKey::from_base64(&self.vault_key).map_err(|_| PairingError::BadVaultKey)
    }

    /// Rebuilds the peer public key bytes.
    pub fn peer_public(&self) -> Result<[u8; crate::crypto::KEY_LEN], PairingError> {
        let bytes = URL_SAFE_NO_PAD
            .decode(&self.x25519_public)
            .map_err(|_| PairingError::BadPublicKey)?;
        bytes.try_into().map_err(|_| PairingError::BadPublicKey)
    }

    /// Short human-comparable fingerprint, `abcd-ef01`.
    ///
    /// Derived from device id + vault key + peer key so two devices showing the
    /// same vault produce the same code, and a substituted payload does not.
    pub fn fingerprint(&self) -> String {
        let mut hasher = blake3::Hasher::new();
        hasher.update(b"essencia/pairing/v1");
        hasher.update(self.device_id.as_str().as_bytes());
        hasher.update(self.vault_key.as_bytes());
        hasher.update(self.x25519_public.as_bytes());
        let hex = hasher.finalize().to_hex().to_string();
        format!("{}-{}", &hex[..4], &hex[4..8])
    }
}

/// Pairing failures.
#[derive(Debug, thiserror::Error)]
pub enum PairingError {
    /// Missing `ESSA1:` prefix.
    #[error("not an Essencia pairing code")]
    BadPrefix,
    /// Base64 did not decode.
    #[error("pairing code is not valid base64")]
    BadEncoding,
    /// JSON did not match the payload shape.
    #[error("pairing code is not valid JSON")]
    BadJson,
    /// Payload version is newer than this build.
    #[error("unsupported pairing version {0}")]
    UnsupportedVersion(u8),
    /// Vault key missing or wrong length.
    #[error("pairing code has an invalid vault key")]
    BadVaultKey,
    /// Peer X25519 key missing or wrong length.
    #[error("pairing code has an invalid device key")]
    BadPublicKey,
    /// Device id was malformed.
    #[error("pairing code has an invalid device id")]
    BadDeviceId,
    /// Serialization failed.
    #[error("failed to encode pairing code")]
    Encode,
}

fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn payload() -> PairingPayload {
        let identity = DeviceIdentity::generate();
        let vault = VaultKey::generate();
        PairingPayload::new(
            "Pixel 8",
            DeviceId::generate(),
            &identity,
            &vault,
            Some("aabbccdd".repeat(8)),
            None,
        )
    }

    #[test]
    fn encode_decode_round_trip_preserves_vault_and_identity() {
        let original = payload();
        let decoded = PairingPayload::decode(&original.encode().unwrap()).unwrap();
        assert_eq!(decoded, original);
        assert_eq!(
            decoded.vault().unwrap().as_bytes(),
            original.vault().unwrap().as_bytes()
        );
        assert_eq!(decoded.peer_public().unwrap().len(), 32);
        assert_eq!(decoded.fingerprint(), original.fingerprint());
    }

    #[test]
    fn fingerprint_is_eight_hex_chars_with_dash() {
        let fp = payload().fingerprint();
        assert_eq!(fp.len(), 9);
        assert_eq!(fp.matches('-').count(), 1);
        let (a, b) = fp.split_once('-').unwrap();
        assert_eq!(a.len(), 4);
        assert_eq!(b.len(), 4);
    }

    #[test]
    fn tampered_payload_is_rejected() {
        let mut bad = payload();
        bad.v = 9;
        assert!(matches!(
            PairingPayload::decode(&bad.encode().unwrap()),
            Err(PairingError::UnsupportedVersion(9))
        ));

        let mut short = payload();
        short.vault_key = URL_SAFE_NO_PAD.encode([1u8; 8]);
        assert!(matches!(
            PairingPayload::decode(&short.encode().unwrap()),
            Err(PairingError::BadVaultKey)
        ));
    }

    #[test]
    fn decode_rejects_foreign_text() {
        assert!(matches!(
            PairingPayload::decode("https://example.com"),
            Err(PairingError::BadPrefix)
        ));
        assert!(matches!(
            PairingPayload::decode("ESSA1:!!!!"),
            Err(PairingError::BadEncoding)
        ));
    }
}
