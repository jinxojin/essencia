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
//! Wire formats: v1 `ESSA1:` + url-safe unpadded base64 of the JSON
//! payload (legacy, decode-only), and v2 `ESSA2:` + url-safe unpadded
//! base64 of a compact binary packing (ADR-0091) — about half the
//! characters, so the QR has far larger modules and scans reliably
//! off another screen (v1's ~410 chars forced a ~version-27 code
//! that moiré/focus made unreadable in practice). The short
//! fingerprint (two hex groups) is what a human compares on both
//! screens before trusting the scan; it is a BLAKE3 digest of the
//! canonical payload without the fingerprint field, and is
//! identical across versions for the same device/vault/key.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde::{Deserialize, Serialize};

use crate::crypto::{DeviceIdentity, VaultKey};
use crate::ids::DeviceId;

/// Prefix identifying an Essencia pairing payload (version 1, legacy JSON).
pub const PAIRING_PREFIX: &str = "ESSA1:";
/// Prefix for the compact binary payload (version 2, ADR-0091).
pub const PAIRING_PREFIX_V2: &str = "ESSA2:";
/// Current payload version (encoded by [`PairingPayload::new`]/`encode`).
pub const PAIRING_VERSION: u8 = 2;
/// Oldest payload version this build can decode.
pub const PAIRING_MIN_SUPPORTED_VERSION: u8 = 1;

/// Everything one QR scan needs to establish a vault pair.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairingPayload {
    /// Payload version, currently `2` (`ESSA2:`; v1 JSON remains decode-compatible).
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

    /// Encodes to the QR string at this payload's version
    /// (`ESSA2:<base64url binary>` for v2, `ESSA1:<base64url json>`
    /// for legacy v1). New payloads are v2.
    pub fn encode(&self) -> Result<String, PairingError> {
        match self.v {
            2 => Ok(format!(
                "{PAIRING_PREFIX_V2}{}",
                URL_SAFE_NO_PAD.encode(self.encode_v2_binary()?)
            )),
            1 => {
                let json = serde_json::to_vec(self).map_err(|_| PairingError::Encode)?;
                Ok(format!("{PAIRING_PREFIX}{}", URL_SAFE_NO_PAD.encode(json)))
            }
            other => Err(PairingError::UnsupportedVersion(other)),
        }
    }

    /// Packs the payload as v2 binary:
    /// `[2][device_id 8B][x25519 32B][vault 32B][node tag][server]
    /// [label][created_at u64 LE]`, where the node tag is
    /// `0`=none, `1`+32B raw (64-char hex ids), or `2`+len+utf8;
    /// server/label are len-prefixed utf8 (0 = absent/empty).
    fn encode_v2_binary(&self) -> Result<Vec<u8>, PairingError> {
        let device_raw = hex_decode(self.device_id.as_str())
            .filter(|b| b.len() == 8)
            .ok_or(PairingError::BadDeviceId)?;
        let public_raw = URL_SAFE_NO_PAD
            .decode(&self.x25519_public)
            .map_err(|_| PairingError::BadPublicKey)?;
        if public_raw.len() != crate::crypto::KEY_LEN {
            return Err(PairingError::BadPublicKey);
        }
        let vault_raw = URL_SAFE_NO_PAD
            .decode(&self.vault_key)
            .map_err(|_| PairingError::BadVaultKey)?;
        if vault_raw.len() != crate::crypto::KEY_LEN {
            return Err(PairingError::BadVaultKey);
        }
        fn len_prefixed(out: &mut Vec<u8>, value: &str) -> Result<(), PairingError> {
            let bytes = value.as_bytes();
            let len = u8::try_from(bytes.len()).map_err(|_| PairingError::Encode)?;
            out.push(len);
            out.extend_from_slice(bytes);
            Ok(())
        }
        let mut out = Vec::with_capacity(160);
        out.push(2);
        out.extend_from_slice(&device_raw);
        out.extend_from_slice(&public_raw);
        out.extend_from_slice(&vault_raw);
        match &self.node_id {
            None => out.push(0),
            Some(id) if id.len() == 64 && hex_decode(id).is_some_and(|b| b.len() == 32) => {
                out.push(1);
                out.extend_from_slice(&hex_decode(id).expect("checked above"));
            }
            Some(id) => {
                out.push(2);
                len_prefixed(&mut out, id)?;
            }
        }
        len_prefixed(&mut out, self.server_url.as_deref().unwrap_or(""))?;
        len_prefixed(&mut out, &self.label)?;
        out.extend_from_slice(&self.created_at.to_le_bytes());
        Ok(out)
    }

    /// Decodes and validates a scanned QR string (v1 JSON or v2
    /// binary, dispatched by prefix).
    pub fn decode(raw: &str) -> Result<Self, PairingError> {
        let raw = raw.trim();
        if let Some(encoded) = raw.strip_prefix(PAIRING_PREFIX_V2) {
            let bytes = URL_SAFE_NO_PAD
                .decode(encoded)
                .map_err(|_| PairingError::BadEncoding)?;
            let payload = Self::decode_v2_binary(&bytes)?;
            payload.validate()?;
            return Ok(payload);
        }
        let encoded = raw
            .strip_prefix(PAIRING_PREFIX)
            .ok_or(PairingError::BadPrefix)?;
        let json = URL_SAFE_NO_PAD
            .decode(encoded)
            .map_err(|_| PairingError::BadEncoding)?;
        let payload: Self = serde_json::from_slice(&json).map_err(|_| PairingError::BadJson)?;
        payload.validate()?;
        Ok(payload)
    }

    fn decode_v2_binary(bytes: &[u8]) -> Result<Self, PairingError> {
        fn take<'a>(bytes: &'a [u8], pos: &mut usize, n: usize) -> Result<&'a [u8], PairingError> {
            let end = pos.checked_add(n).ok_or(PairingError::BadEncoding)?;
            let slice = bytes.get(*pos..end).ok_or(PairingError::BadEncoding)?;
            *pos = end;
            Ok(slice)
        }
        fn take_string(bytes: &[u8], pos: &mut usize) -> Result<String, PairingError> {
            let len = *bytes.get(*pos).ok_or(PairingError::BadEncoding)? as usize;
            *pos += 1;
            let raw = take(bytes, pos, len)?;
            String::from_utf8(raw.to_vec()).map_err(|_| PairingError::BadEncoding)
        }
        let mut pos = 0usize;
        let version = *take(bytes, &mut pos, 1)?
            .first()
            .ok_or(PairingError::BadEncoding)?;
        if version != 2 {
            return Err(PairingError::UnsupportedVersion(version));
        }
        let device_raw = take(bytes, &mut pos, 8)?;
        let device_hex: String = device_raw.iter().map(|b| format!("{b:02x}")).collect();
        let device_id = DeviceId::parse(&device_hex).map_err(|_| PairingError::BadDeviceId)?;
        let public_raw = take(bytes, &mut pos, crate::crypto::KEY_LEN)?;
        let vault_raw = take(bytes, &mut pos, crate::crypto::KEY_LEN)?;
        let node_tag = *take(bytes, &mut pos, 1)?
            .first()
            .ok_or(PairingError::BadEncoding)?;
        let node_id = match node_tag {
            0 => None,
            1 => {
                let raw = take(bytes, &mut pos, 32)?;
                Some(raw.iter().map(|b| format!("{b:02x}")).collect())
            }
            2 => Some(take_string(bytes, &mut pos)?),
            _ => return Err(PairingError::BadEncoding),
        };
        let server_raw = take_string(bytes, &mut pos)?;
        let label = take_string(bytes, &mut pos)?;
        let created = take(bytes, &mut pos, 8)?;
        if pos != bytes.len() {
            return Err(PairingError::BadEncoding);
        }
        let created_at = u64::from_le_bytes(created.try_into().expect("8 bytes checked"));
        Ok(Self {
            v: 2,
            label,
            device_id,
            x25519_public: URL_SAFE_NO_PAD.encode(public_raw),
            vault_key: URL_SAFE_NO_PAD.encode(vault_raw),
            node_id,
            server_url: (!server_raw.is_empty()).then_some(server_raw),
            created_at,
        })
    }

    /// Checks the version and all key-material lengths.
    pub fn validate(&self) -> Result<(), PairingError> {
        if !(PAIRING_MIN_SUPPORTED_VERSION..=PAIRING_VERSION).contains(&self.v) {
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

/// Hex-decodes an even-length hex string; `None` on any malformed input.
fn hex_decode(text: &str) -> Option<Vec<u8>> {
    if !text.len().is_multiple_of(2) {
        return None;
    }
    let mut out = Vec::with_capacity(text.len() / 2);
    let bytes = text.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let hi = (bytes[i] as char).to_digit(16)?;
        let lo = (bytes[i + 1] as char).to_digit(16)?;
        out.push(((hi << 4) | lo) as u8);
        i += 2;
    }
    Some(out)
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
        // Unknown versions cannot be encoded or decoded (v1 JSON
        // carrying v=9 exercises the legacy decode path's gate).
        let mut bad = payload();
        bad.v = 9;
        assert!(matches!(
            bad.encode(),
            Err(PairingError::UnsupportedVersion(9))
        ));
        let mut legacy_bad = bad.clone();
        legacy_bad.v = 9;
        let json = serde_json::to_vec(&legacy_bad).unwrap();
        let forged = format!("{PAIRING_PREFIX}{}", URL_SAFE_NO_PAD.encode(json));
        assert!(matches!(
            PairingPayload::decode(&forged),
            Err(PairingError::UnsupportedVersion(9))
        ));

        // Wrong-length key material is refused at encode time (v2
        // packs raw bytes and checks lengths up front).
        let mut short = payload();
        short.vault_key = URL_SAFE_NO_PAD.encode([1u8; 8]);
        assert!(matches!(short.encode(), Err(PairingError::BadVaultKey)));
    }

    #[test]
    fn v1_legacy_payload_still_decodes_with_same_fingerprint() {
        let mut legacy = payload();
        legacy.v = 1;
        let encoded_v1 = legacy.encode().unwrap();
        assert!(encoded_v1.starts_with(PAIRING_PREFIX));
        let decoded_v1 = PairingPayload::decode(&encoded_v1).unwrap();
        assert_eq!(decoded_v1, legacy);

        // The same payload in v2: identical decoded record and
        // fingerprint, ~half the QR characters (ADR-0091).
        let mut current = legacy.clone();
        current.v = 2;
        let encoded_v2 = current.encode().unwrap();
        assert!(encoded_v2.starts_with(PAIRING_PREFIX_V2));
        let decoded_v2 = PairingPayload::decode(&encoded_v2).unwrap();
        assert_eq!(decoded_v2, current);
        assert_eq!(decoded_v1.fingerprint(), decoded_v2.fingerprint());
        assert!(encoded_v2.len() * 2 < encoded_v1.len());
    }

    #[test]
    fn v2_round_trips_server_url_and_string_node_id() {
        let identity = DeviceIdentity::generate();
        let vault = VaultKey::generate();
        let original = PairingPayload::new(
            "Studio desktop",
            DeviceId::generate(),
            &identity,
            &vault,
            Some("node-relay-7".to_string()),
            Some("https://node.example.test".to_string()),
        );
        let decoded = PairingPayload::decode(&original.encode().unwrap()).unwrap();
        assert_eq!(decoded, original);
    }

    #[test]
    fn v2_truncated_payload_is_rejected() {
        let encoded = payload().encode().unwrap();
        let truncated = &encoded[..encoded.len() - 6];
        assert!(PairingPayload::decode(truncated).is_err());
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
