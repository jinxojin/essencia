//! Vault-key recovery (ADR-0110, ESSAKEY1) — plain-data boundary.
//!
//! Export takes a passphrase and the key material and returns the text of one
//! `.essencia-key` file; import takes that text and a passphrase and returns the
//! vault key. Everything that crosses is a plain string; the core owns the
//! Argon2id/XChaCha20-Poly1305 work. Every failure is a secret-free
//! [`CoreError`] text, and import never says whether a passphrase was wrong or
//! the file was corrupt.
//!
//! Argon2id runs on the calling thread (parallelism 1, 64 MiB of memory for a
//! few hundred milliseconds), so a shell must call these off the main thread.

use zeroize::Zeroizing;

use crate::crypto::VaultKey;
use crate::ids::DeviceId;
use crate::vault_envelope;

use super::CoreError;

/// A vault key read back from a recovery file, plus its metadata.
#[derive(Clone, Debug, uniffi::Record)]
pub struct RecoveredVaultKeyFfi {
    /// Vault key, URL-safe base64. Store in platform secure storage.
    pub vault_key_base64: String,
    /// RFC 3339 UTC export timestamp from the file.
    pub created_at: String,
    /// Exporting device id (16 hex chars).
    pub device_id: String,
}

/// Seals the vault key under `passphrase` and returns the ESSAKEY1 file text.
///
/// Refuses a passphrase under 12 characters or under 60 estimated bits. The
/// passphrase copies are zeroized before this returns.
#[uniffi::export]
pub fn export_vault_recovery_envelope(
    passphrase: String,
    vault_key_base64: String,
    device_id: String,
) -> Result<String, CoreError> {
    let passphrase = Zeroizing::new(passphrase);
    let vault_key_base64 = Zeroizing::new(vault_key_base64);
    let key = VaultKey::from_base64(&vault_key_base64)?;
    let device = DeviceId::parse(device_id)?;
    vault_envelope::seal_vault_recovery(&key, &passphrase, &device).map_err(|error| {
        CoreError::Failure {
            text: error.to_string(),
        }
    })
}

/// Opens an ESSAKEY1 file and returns the vault key it carries.
///
/// One error text covers a malformed file, a tampered ciphertext, and a wrong
/// passphrase, so import never reveals which one failed.
#[uniffi::export]
pub fn import_vault_recovery_envelope(
    envelope: String,
    passphrase: String,
) -> Result<RecoveredVaultKeyFfi, CoreError> {
    let passphrase = Zeroizing::new(passphrase);
    let recovered =
        vault_envelope::open_vault_recovery(&envelope, &passphrase).map_err(|error| {
            CoreError::Failure {
                text: error.to_string(),
            }
        })?;
    Ok(RecoveredVaultKeyFfi {
        vault_key_base64: recovered.vault_key.to_base64(),
        created_at: recovered.created_at,
        device_id: recovered.device_id.to_string(),
    })
}

/// Estimates passphrase strength in bits for the export sheet's live meter.
/// The export floor is 60 bits (ADR-0110 §5 invariant 2).
#[uniffi::export]
pub fn estimate_passphrase_entropy_bits(passphrase: String) -> u32 {
    vault_envelope::estimate_passphrase_entropy_bits(&passphrase)
}
