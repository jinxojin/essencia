//! The UniFFI boundary consumed by Kotlin (`essencia-core` → Compose shell).
//!
//! Rules for this module:
//!
//! * Only plain data crosses the boundary — no rusqlite, no generic types, no
//!   `Result<T, rusqlite::Error>`; every failure becomes [`CoreError`].
//! * Key material is returned to the caller exactly once (to be stored in
//!   Android Keystore-wrapped storage) and is never persisted by the core.
//! * Each exported call must be cheap or explicitly async; blocking SQLite work
//!   stays behind the `Database` wrapper added in the storage milestone.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::crypto::{DeviceIdentity, VaultKey};
use crate::ids::DeviceId;
use crate::pairing::PairingPayload;

/// FFI-visible error. One variant keeps Kotlin's generated exception simple.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    /// Any core failure, with a human-readable, secret-free message.
    #[error("{message}")]
    Failure {
        /// What went wrong.
        message: String,
    },
}

impl From<crate::pairing::PairingError> for CoreError {
    fn from(error: crate::pairing::PairingError) -> Self {
        Self::Failure {
            message: error.to_string(),
        }
    }
}

impl From<crate::crypto::CryptoError> for CoreError {
    fn from(error: crate::crypto::CryptoError) -> Self {
        Self::Failure {
            message: error.to_string(),
        }
    }
}

impl From<crate::ids::IdError> for CoreError {
    fn from(error: crate::ids::IdError) -> Self {
        Self::Failure {
            message: error.to_string(),
        }
    }
}

/// A freshly generated device identity.
#[derive(Clone, Debug, uniffi::Record)]
pub struct DeviceIdentityFfi {
    /// 16-hex-char device id.
    pub device_id: String,
    /// X25519 public key, URL-safe base64 (safe to show/share in a QR code).
    pub public_key_base64: String,
    /// X25519 secret key, URL-safe base64. Store in platform secure storage.
    pub secret_key_base64: String,
}

/// A decoded pairing payload plus its comparison fingerprint.
#[derive(Clone, Debug, uniffi::Record)]
pub struct PairingPayloadFfi {
    /// Emitting device label.
    pub label: String,
    /// Emitting device id.
    pub device_id: String,
    /// Emitting device's X25519 public key.
    pub public_key_base64: String,
    /// Vault key, URL-safe base64 (persist in secure storage).
    pub vault_key_base64: String,
    /// `iroh` node id when present.
    pub node_id: Option<String>,
    /// Self-hosted node base URL when present.
    pub server_url: Option<String>,
    /// Human-comparable fingerprint, `abcd-ef01`.
    pub fingerprint: String,
}

/// Returns the shared-core semver (shown in About).
#[uniffi::export]
pub fn core_version() -> String {
    crate::CORE_VERSION.to_string()
}

/// Generates a new device identity (first launch, before pairing).
#[uniffi::export]
pub fn generate_device_identity() -> DeviceIdentityFfi {
    let device_id = DeviceId::generate();
    let identity = DeviceIdentity::generate();
    DeviceIdentityFfi {
        device_id: device_id.to_string(),
        public_key_base64: identity.public_base64(),
        secret_key_base64: URL_SAFE_NO_PAD.encode(identity.secret_bytes()),
    }
}

/// Generates a new vault key (the device that creates the vault).
#[uniffi::export]
pub fn generate_vault_key() -> String {
    VaultKey::generate().to_base64()
}

/// Encodes the QR payload a second device scans.
#[uniffi::export]
pub fn encode_pairing_payload(
    label: String,
    device_id: String,
    secret_key_base64: String,
    vault_key_base64: String,
    node_id: Option<String>,
    server_url: Option<String>,
) -> Result<String, CoreError> {
    let secret = URL_SAFE_NO_PAD
        .decode(secret_key_base64)
        .map_err(|_| CoreError::Failure {
            message: "device secret is not valid base64".to_string(),
        })?;
    let secret: [u8; 32] = secret.try_into().map_err(|_| CoreError::Failure {
        message: "device secret must be 32 bytes".to_string(),
    })?;
    let identity = DeviceIdentity::from_secret(secret);
    let vault = VaultKey::from_base64(&vault_key_base64)?;
    let device_id = DeviceId::parse(device_id)?;
    let payload = PairingPayload::new(label, device_id, &identity, &vault, node_id, server_url);
    Ok(payload.encode()?)
}

/// Decodes a scanned QR payload, validating keys and version.
#[uniffi::export]
pub fn decode_pairing_payload(code: String) -> Result<PairingPayloadFfi, CoreError> {
    let payload = PairingPayload::decode(&code)?;
    let fingerprint = payload.fingerprint();
    Ok(PairingPayloadFfi {
        label: payload.label,
        device_id: payload.device_id.to_string(),
        public_key_base64: payload.x25519_public,
        vault_key_base64: payload.vault_key,
        node_id: payload.node_id,
        server_url: payload.server_url,
        fingerprint,
    })
}

/// BLAKE3 hex digest, used to address media blobs before upload.
#[uniffi::export]
pub fn blob_hash(bytes: Vec<u8>) -> String {
    crate::crypto::content_hash(&bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ffi_pairing_flow_round_trips() {
        let device = generate_device_identity();
        let vault = generate_vault_key();
        let code = encode_pairing_payload(
            "Pixel 8".to_string(),
            device.device_id.clone(),
            device.secret_key_base64.clone(),
            vault.clone(),
            Some("node-id".to_string()),
            None,
        )
        .unwrap();

        let decoded = decode_pairing_payload(code).unwrap();
        assert_eq!(decoded.label, "Pixel 8");
        assert_eq!(decoded.device_id, device.device_id);
        assert_eq!(decoded.public_key_base64, device.public_key_base64);
        assert_eq!(decoded.vault_key_base64, vault);
        assert_eq!(decoded.fingerprint.len(), 9);
    }

    #[test]
    fn ffi_rejects_bad_codes_and_secrets() {
        assert!(decode_pairing_payload("nope".to_string()).is_err());
        let device = generate_device_identity();
        assert!(
            encode_pairing_payload(
                "x".to_string(),
                device.device_id,
                URL_SAFE_NO_PAD.encode([0u8; 8]),
                generate_vault_key(),
                None,
                None,
            )
            .is_err()
        );
    }

    #[test]
    fn ffi_blob_hash_matches_core() {
        assert_eq!(
            blob_hash(b"hello".to_vec()),
            crate::crypto::content_hash(b"hello")
        );
    }
}
