//! Identity generation and pairing payload free functions.

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::crypto::{DeviceIdentity, VaultKey};
use crate::ids::DeviceId;
use crate::pairing::PairingPayload;

use super::CoreError;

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
            text: "device secret is not valid base64".to_string(),
        })?;
    let secret: [u8; 32] = secret.try_into().map_err(|_| CoreError::Failure {
        text: "device secret must be 32 bytes".to_string(),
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

/// BLAKE3 hex digest of a file, streamed (a long voice recording is
/// never buffered whole). The shell uses this to verify backup
/// `media/` files against their content-addressed names on import
/// before admitting them into the blob store.
#[uniffi::export]
pub fn blob_hash_file(path: String) -> Result<String, CoreError> {
    let mut file = std::fs::File::open(&path).map_err(|_| CoreError::Failure {
        text: "blob file could not be read".to_string(),
    })?;
    let mut hasher = blake3::Hasher::new();
    hasher
        .update_reader(&mut file)
        .map_err(|_| CoreError::Failure {
            text: "blob file could not be read".to_string(),
        })?;
    Ok(hasher.finalize().to_hex().to_string())
}
