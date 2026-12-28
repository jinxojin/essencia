//! ESSAKEY1 vault-key recovery envelope (ADR-0110).
//!
//! A user-initiated export seals the 32-byte vault key under a key that
//! Argon2id derives from a passphrase, and returns the text of one JSON file
//! (`.essencia-key`). Import parses that text, re-derives the key, and opens the
//! envelope. Nothing here reads or writes storage, talks to the network, or
//! touches `backup.json` (ADR-0110 §5 invariant 1): the caller decides where the
//! returned text goes.
//!
//! Rules this module enforces (ADR-0110 §3 and §5):
//!
//! * **One uniform failure.** A wrong passphrase, a flipped ciphertext byte, and
//!   a malformed file all return [`VaultEnvelopeError::Invalid`] with the same
//!   text. Import never tells the user which of the three happened (no oracle).
//! * **Zeroization.** The derived key and every passphrase copy are zeroized
//!   when they go out of scope; the passphrase is never logged or persisted.
//! * **Passphrase floor.** Export refuses a passphrase under 12 characters or
//!   under [`MIN_ENTROPY_BITS`] estimated bits, so a caller cannot ship an
//!   export that breaks the invariant by accident.
//! * **Bounded parameters on import.** A file names its own KDF parameters, so
//!   import checks them against the bounds below before it allocates memory.
//!   A file can never ask this build for an unbounded allocation.

use argon2::{Algorithm, Argon2, Params, Version};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::Zeroize;
// Callers hold key material in the same guarded buffer, so the module re-exports
// the type instead of naming the crate.
pub use zeroize::Zeroizing;

use crate::crypto::{KEY_LEN, VaultKey};
use crate::ids::DeviceId;

/// Magic string that identifies an ESSAKEY1 file (§3.1).
pub const FORMAT: &str = "ESSAKEY1";
/// KDF algorithm this envelope uses (§3.3).
pub const KDF_ALG: &str = "argon2id";
/// AEAD algorithm this envelope uses (§3.4).
pub const CIPHER_ALG: &str = "xchacha20poly1305";
/// Argon2id memory cost in KiB (64 MiB) (§3.3).
pub const KDF_MEMORY_KIB: u32 = 65536;
/// Argon2id iteration count (§3.3).
pub const KDF_ITERATIONS: u32 = 3;
/// Argon2id parallelism (§3.3).
pub const KDF_PARALLELISM: u32 = 1;
/// Salt length in bytes (§3.1).
pub const SALT_LEN: usize = 16;
/// XChaCha20-Poly1305 nonce length in bytes (§3.1).
pub const NONCE_LEN: usize = 24;
/// Export refuses a passphrase under this many characters (§5 invariant 2).
pub const MIN_PASSPHRASE_CHARS: usize = 12;
/// Export refuses a passphrase under this many estimated bits (§5 invariant 2).
pub const MIN_ENTROPY_BITS: u32 = 60;

/// Largest memory cost import accepts from a file (256 MiB). A file may name a
/// smaller cost, so a later ADR can weaken parameters without breaking old
/// files; it may never ask this build for more.
const MAX_MEMORY_KIB: u32 = 262_144;
/// Largest iteration count import accepts from a file.
const MAX_ITERATIONS: u32 = 16;
/// Largest parallelism import accepts from a file.
const MAX_PARALLELISM: u32 = 4;

/// Argon2id version this envelope writes (§3.3).
const ARGON2_VERSION: Version = Version::V0x13;

/// Recovery failures.
///
/// [`VaultEnvelopeError::Invalid`] is the single failure any unreadable,
/// tampered, or wrongly-passphrased envelope produces. The other variants exist
/// only on the export path, where the caller sees live feedback and there is no
/// oracle to protect.
#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum VaultEnvelopeError {
    /// The envelope text is not a readable ESSAKEY1 file. One text covers a
    /// malformed file, a tampered ciphertext, and a wrong passphrase.
    #[error("recovery file is not a valid ESSAKEY1 envelope")]
    Invalid,
    /// Argon2id refused the parameters or the output length.
    #[error("key derivation failed")]
    KeyDerivation,
    /// The OS CSPRNG failed.
    #[error("random number generator unavailable")]
    Random,
    /// The passphrase is shorter than [`MIN_PASSPHRASE_CHARS`] characters.
    #[error("passphrase needs at least {0} characters")]
    PassphraseTooShort(usize),
    /// The passphrase estimates below [`MIN_ENTROPY_BITS`] bits.
    #[error("passphrase estimates below {0} bits")]
    PassphraseTooWeak(u32),
    /// JSON encoding failed (cannot happen for these fixed shapes).
    #[error("recovery envelope could not be encoded")]
    Serialize,
}

/// KDF parameters carried in the clear (§3.1).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct RecoveryKdf {
    /// Always `argon2id`.
    pub alg: String,
    /// Memory cost in KiB.
    pub memory_kib: u32,
    /// Iteration count.
    pub iterations: u32,
    /// Lane count.
    pub parallelism: u32,
    /// Salt, URL-safe base64 of 16 bytes.
    pub salt_b64: String,
}

/// AEAD parameters carried in the clear (§3.1).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct RecoveryCipher {
    /// Always `xchacha20poly1305`.
    pub alg: String,
    /// Nonce, URL-safe base64 of 24 bytes.
    pub nonce_b64: String,
}

/// The `.essencia-key` file (§3.1). Field order here is the JSON field order.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct RecoveryEnvelope {
    /// Magic string, always [`FORMAT`].
    pub format: String,
    /// KDF parameters and salt.
    pub kdf: RecoveryKdf,
    /// AEAD parameters and nonce.
    pub cipher: RecoveryCipher,
    /// Sealed payload, URL-safe base64.
    pub ciphertext_b64: String,
}

/// The sealed payload (§3.2) — exactly three fields, no records.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RecoveryPayload {
    /// Vault key, URL-safe base64 (same encoding as the pairing payload).
    pub vault_key_b64: String,
    /// RFC 3339 UTC export timestamp.
    pub created_at: String,
    /// Exporting device public pairing id (16 lowercase hex chars).
    pub device_id: String,
}

impl std::fmt::Debug for RecoveryPayload {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RecoveryPayload")
            .field("created_at", &self.created_at)
            .field("device_id", &self.device_id)
            .field("vault_key_b64", &"<redacted>")
            .finish()
    }
}

/// A vault key read back from a recovery file, plus its metadata.
///
/// `Debug` redacts the key so a log line can never carry it.
pub struct RecoveredVault {
    /// The restored vault key.
    pub vault_key: VaultKey,
    /// RFC 3339 UTC export timestamp from the file.
    pub created_at: String,
    /// Exporting device id from the file.
    pub device_id: DeviceId,
}

impl std::fmt::Debug for RecoveredVault {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RecoveredVault")
            .field("created_at", &self.created_at)
            .field("device_id", &self.device_id)
            .field("vault_key", &"<redacted>")
            .finish()
    }
}

/// Estimates passphrase strength in bits (§5 invariant 2).
///
/// The estimate assumes uniformly random characters from the pool the passphrase
/// uses: 26 for lowercase, 26 for uppercase, 10 for digits, 33 for other ASCII
/// (punctuation and space), plus one per distinct non-ASCII character (a
/// conservative count — a reader that knows the character set pays less for
/// them). A repeated character counts half, so `aaaaaaaaaaaa` scores far below a
/// 12-character mix. This is an estimate for live UI feedback, not a proof of
/// strength; the export floor is 60 bits.
pub fn estimate_passphrase_entropy_bits(passphrase: &str) -> u32 {
    let chars: Vec<char> = passphrase.chars().collect();
    if chars.is_empty() {
        return 0;
    }
    let mut lower = false;
    let mut upper = false;
    let mut digit = false;
    let mut symbol = false;
    let mut distinct: HashSet<char> = HashSet::new();
    let mut non_ascii: HashSet<char> = HashSet::new();
    for c in &chars {
        distinct.insert(*c);
        if *c <= '\u{7f}' {
            if c.is_ascii_lowercase() {
                lower = true;
            } else if c.is_ascii_uppercase() {
                upper = true;
            } else if c.is_ascii_digit() {
                digit = true;
            } else {
                symbol = true;
            }
        } else {
            non_ascii.insert(*c);
        }
    }
    let mut pool = 0.0f64;
    if lower {
        pool += 26.0;
    }
    if upper {
        pool += 26.0;
    }
    if digit {
        pool += 10.0;
    }
    if symbol {
        pool += 33.0;
    }
    pool += non_ascii.len() as f64;
    if pool <= 1.0 {
        return 0;
    }
    let len = chars.len() as f64;
    let repeats = len - distinct.len() as f64;
    let effective_len = len - repeats / 2.0;
    let bits = effective_len * pool.log2();
    if bits <= 0.0 {
        return 0;
    }
    // Floor, not round: a floor check must never overstate strength.
    bits.floor() as u32
}

/// Seals `vault_key` under `passphrase` and returns the ESSAKEY1 file text.
///
/// Refuses a passphrase under [`MIN_PASSPHRASE_CHARS`] characters or under
/// [`MIN_ENTROPY_BITS`] estimated bits. Every export draws a fresh 16-byte salt
/// and a fresh 24-byte nonce, so sealing the same key twice never repeats a
/// value.
pub fn seal_vault_recovery(
    vault_key: &VaultKey,
    passphrase: &str,
    device_id: &DeviceId,
) -> Result<String, VaultEnvelopeError> {
    let chars = passphrase.chars().count();
    if chars < MIN_PASSPHRASE_CHARS {
        return Err(VaultEnvelopeError::PassphraseTooShort(MIN_PASSPHRASE_CHARS));
    }
    let bits = estimate_passphrase_entropy_bits(passphrase);
    if bits < MIN_ENTROPY_BITS {
        return Err(VaultEnvelopeError::PassphraseTooWeak(MIN_ENTROPY_BITS));
    }
    let mut salt = [0u8; SALT_LEN];
    getrandom::fill(&mut salt).map_err(|_| VaultEnvelopeError::Random)?;
    let mut nonce = [0u8; NONCE_LEN];
    getrandom::fill(&mut nonce).map_err(|_| VaultEnvelopeError::Random)?;
    let created_at = utc_now_rfc3339();
    seal_with(vault_key, passphrase, device_id, &salt, &nonce, &created_at)
}

/// Opens an ESSAKEY1 file and returns the vault key it carries.
///
/// One [`VaultEnvelopeError::Invalid`] covers every unreadable outcome: bad
/// JSON, a foreign `format`, out-of-range parameters, a tampered ciphertext, and
/// a wrong passphrase.
pub fn open_vault_recovery(
    envelope: &str,
    passphrase: &str,
) -> Result<RecoveredVault, VaultEnvelopeError> {
    let envelope: RecoveryEnvelope =
        serde_json::from_str(envelope).map_err(|_| VaultEnvelopeError::Invalid)?;
    if envelope.format != FORMAT || envelope.kdf.alg != KDF_ALG || envelope.cipher.alg != CIPHER_ALG
    {
        return Err(VaultEnvelopeError::Invalid);
    }
    let params = params_for(
        envelope.kdf.memory_kib,
        envelope.kdf.iterations,
        envelope.kdf.parallelism,
    )
    .map_err(|_| VaultEnvelopeError::Invalid)?;
    let salt = decode_exact(&envelope.kdf.salt_b64, SALT_LEN)?;
    let nonce = decode_nonce(&envelope.cipher.nonce_b64)?;
    let ciphertext = URL_SAFE_NO_PAD
        .decode(&envelope.ciphertext_b64)
        .map_err(|_| VaultEnvelopeError::Invalid)?;
    // Every import failure collapses to `Invalid`, so a wrong passphrase and a
    // corrupt file are indistinguishable (no oracle).
    let key = derive_key(passphrase, &salt, &params).map_err(|_| VaultEnvelopeError::Invalid)?;
    let cipher =
        XChaCha20Poly1305::new_from_slice(key.as_ref()).map_err(|_| VaultEnvelopeError::Invalid)?;
    // No associated data: the format/algorithm checks above and the Poly1305 tag
    // over the payload cover the file. Binding the AAD to nothing keeps the wire
    // identical to the ratified format (ADR-0110 §3.4).
    // The decrypted buffer holds the vault key in cleartext, so it is wrapped in
    // a guarded buffer that zeroes itself on every exit path — including the two
    // error returns below.
    let plaintext = Zeroizing::new(
        cipher
            .decrypt(
                &XNonce::from(nonce),
                Payload {
                    msg: &ciphertext,
                    aad: &[],
                },
            )
            .map_err(|_| VaultEnvelopeError::Invalid)?,
    );
    let mut payload: RecoveryPayload =
        serde_json::from_slice(&plaintext).map_err(|_| VaultEnvelopeError::Invalid)?;
    let vault_key_res = VaultKey::from_base64(&payload.vault_key_b64);
    payload.vault_key_b64.zeroize();
    let vault_key = vault_key_res.map_err(|_| VaultEnvelopeError::Invalid)?;
    let device_id = DeviceId::parse(payload.device_id).map_err(|_| VaultEnvelopeError::Invalid)?;
    Ok(RecoveredVault {
        vault_key,
        created_at: payload.created_at,
        device_id,
    })
}

/// Deterministic core of [`seal_vault_recovery`]: the tests and the shared
/// desktop golden vectors (ADR-0110 §5 invariant 6) fix salt, nonce, and the
/// timestamp so both repos seal byte-identical files.
fn seal_with(
    vault_key: &VaultKey,
    passphrase: &str,
    device_id: &DeviceId,
    salt: &[u8; SALT_LEN],
    nonce: &[u8; NONCE_LEN],
    created_at: &str,
) -> Result<String, VaultEnvelopeError> {
    let params = params_for(KDF_MEMORY_KIB, KDF_ITERATIONS, KDF_PARALLELISM)?;
    let key = derive_key(passphrase, salt, &params)?;
    let mut payload = RecoveryPayload {
        vault_key_b64: vault_key.to_base64(),
        created_at: created_at.to_string(),
        device_id: device_id.to_string(),
    };
    let plaintext_res = serde_json::to_vec(&payload);
    // The payload owns a cleartext copy of the key, so it is zeroized as soon as
    // the serialization is done and before the encrypt step can fail.
    payload.vault_key_b64.zeroize();
    let plaintext = Zeroizing::new(plaintext_res.map_err(|_| VaultEnvelopeError::Serialize)?);
    let cipher = XChaCha20Poly1305::new_from_slice(key.as_ref())
        .map_err(|_| VaultEnvelopeError::Serialize)?;
    let ciphertext = cipher
        .encrypt(
            &XNonce::from(*nonce),
            Payload {
                msg: plaintext.as_slice(),
                aad: &[],
            },
        )
        .map_err(|_| VaultEnvelopeError::Serialize)?;
    let envelope = RecoveryEnvelope {
        format: FORMAT.to_string(),
        kdf: RecoveryKdf {
            alg: KDF_ALG.to_string(),
            memory_kib: KDF_MEMORY_KIB,
            iterations: KDF_ITERATIONS,
            parallelism: KDF_PARALLELISM,
            salt_b64: URL_SAFE_NO_PAD.encode(salt),
        },
        cipher: RecoveryCipher {
            alg: CIPHER_ALG.to_string(),
            nonce_b64: URL_SAFE_NO_PAD.encode(nonce),
        },
        ciphertext_b64: URL_SAFE_NO_PAD.encode(ciphertext),
    };
    serde_json::to_string(&envelope).map_err(|_| VaultEnvelopeError::Serialize)
}

/// Builds Argon2id parameters from values this build chose (export) or a file
/// named (import). Import bounds are checked here, before any allocation.
fn params_for(
    memory_kib: u32,
    iterations: u32,
    parallelism: u32,
) -> Result<Params, VaultEnvelopeError> {
    if !(1..=MAX_MEMORY_KIB).contains(&memory_kib)
        || !(1..=MAX_ITERATIONS).contains(&iterations)
        || !(1..=MAX_PARALLELISM).contains(&parallelism)
    {
        return Err(VaultEnvelopeError::Invalid);
    }
    Params::new(memory_kib, iterations, parallelism, Some(KEY_LEN))
        .map_err(|_| VaultEnvelopeError::KeyDerivation)
}

/// Argon2id over `passphrase` + `salt`, into a zeroizing 32-byte output.
fn derive_key(
    passphrase: &str,
    salt: &[u8],
    params: &Params,
) -> Result<Zeroizing<[u8; KEY_LEN]>, VaultEnvelopeError> {
    let pwd = Zeroizing::new(passphrase.as_bytes().to_vec());
    let mut key = Zeroizing::new([0u8; KEY_LEN]);
    Argon2::new(Algorithm::Argon2id, ARGON2_VERSION, params.clone())
        .hash_password_into(&pwd, salt, key.as_mut())
        .map_err(|_| VaultEnvelopeError::KeyDerivation)?;
    Ok(key)
}

/// Decodes URL-safe base64 and requires exactly `len` bytes.
fn decode_exact(raw: &str, len: usize) -> Result<Vec<u8>, VaultEnvelopeError> {
    let bytes = URL_SAFE_NO_PAD
        .decode(raw)
        .map_err(|_| VaultEnvelopeError::Invalid)?;
    if bytes.len() != len {
        return Err(VaultEnvelopeError::Invalid);
    }
    Ok(bytes)
}

/// Decodes the 24-byte AEAD nonce and requires exactly that length.
fn decode_nonce(raw: &str) -> Result<[u8; NONCE_LEN], VaultEnvelopeError> {
    let bytes = decode_exact(raw, NONCE_LEN)?;
    <[u8; NONCE_LEN]>::try_from(bytes).map_err(|_| VaultEnvelopeError::Invalid)
}

/// RFC 3339 UTC timestamp for `created_at` (§3.2), without pulling the optional
/// `chrono` (which only the `store` feature enables).
fn utc_now_rfc3339() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    format_rfc3339(secs)
}

/// Renders Unix seconds as `YYYY-MM-DDTHH:MM:SSZ` (civil-from-days algorithm).
fn format_rfc3339(secs: i64) -> String {
    let days = secs.div_euclid(86_400);
    let secs_of_day = secs.rem_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    format!(
        "{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}Z",
        secs_of_day / 3600,
        (secs_of_day % 3600) / 60,
        secs_of_day % 60
    )
}

/// Days since 1970-01-01 to a proleptic Gregorian date.
fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_097 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    (if m <= 2 { y + 1 } else { y }, m as u32, d as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Fixed test constants for the committed golden vectors. Never use these
    /// values anywhere else — they exist so mobile and desktop seal and open
    /// byte-identical files (ADR-0110 §5 invariant 6).
    const GOLDEN_PASSPHRASE: &str = "correct horse battery staple";
    const GOLDEN_DEVICE_ID: &str = "1111111111111111";
    const GOLDEN_CREATED_AT: &str = "2026-12-28T00:00:00Z";

    fn golden_vault_key() -> VaultKey {
        VaultKey::from_bytes([7u8; KEY_LEN])
    }

    fn golden_salt() -> [u8; SALT_LEN] {
        [3u8; SALT_LEN]
    }

    fn golden_nonce() -> [u8; NONCE_LEN] {
        [4u8; NONCE_LEN]
    }

    /// Sealed by this build from the constants above and committed for desktop
    /// parity; `open_vault_recovery` must return the fixed key, device id, and
    /// timestamp. Desktop runs the same vector (`DESKTOP_HANDOFF.md` D12).
    const GOLDEN_ENVELOPE: &str = r#"{"format":"ESSAKEY1","kdf":{"alg":"argon2id","memory_kib":65536,"iterations":3,"parallelism":1,"salt_b64":"AwMDAwMDAwMDAwMDAwMDAw"},"cipher":{"alg":"xchacha20poly1305","nonce_b64":"BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE"},"ciphertext_b64":"kkrqD0EJILNAlaoCaMGqeaaMgtL3AYZSHweqw9JwOqOXeyO7ZqdOjfWZY9RSzFhmjcm8VrZZS7X6vh--429MApQkMVEsRR126BmLoCOhJRE3OPocime7AiZNd54XqnCzFt9l6GCFaRjvbv8sVdTi7dg1zF3sax2HL0BfYPJpgeppks0eqn5KNxNeAeOnUiH1bZg"}"#;

    #[test]
    fn golden_vector_opens_to_the_fixed_key() {
        let recovered = open_vault_recovery(GOLDEN_ENVELOPE, GOLDEN_PASSPHRASE).unwrap();
        assert_eq!(
            recovered.vault_key.as_bytes(),
            golden_vault_key().as_bytes()
        );
        assert_eq!(recovered.device_id.as_str(), GOLDEN_DEVICE_ID);
        assert_eq!(recovered.created_at, GOLDEN_CREATED_AT);
    }

    #[test]
    fn golden_vector_is_deterministic() {
        let device_id = DeviceId::parse(GOLDEN_DEVICE_ID).unwrap();
        let sealed = seal_with(
            &golden_vault_key(),
            GOLDEN_PASSPHRASE,
            &device_id,
            &golden_salt(),
            &golden_nonce(),
            GOLDEN_CREATED_AT,
        )
        .unwrap();
        assert_eq!(sealed, GOLDEN_ENVELOPE);
    }

    #[test]
    fn seal_open_round_trip() {
        let key = VaultKey::generate();
        let device = DeviceId::generate();
        let sealed = seal_vault_recovery(&key, "Tr0ub4dor&3-morning", &device).unwrap();
        let recovered = open_vault_recovery(&sealed, "Tr0ub4dor&3-morning").unwrap();
        assert_eq!(recovered.vault_key.as_bytes(), key.as_bytes());
        assert_eq!(recovered.device_id, device);
        assert!(recovered.created_at.ends_with('Z'));
    }

    #[test]
    fn wrong_passphrase_and_tamper_share_one_error() {
        let device = DeviceId::parse(GOLDEN_DEVICE_ID).unwrap();
        let sealed =
            seal_vault_recovery(&VaultKey::generate(), "Tr0ub4dor&3-morning", &device).unwrap();
        let wrong = open_vault_recovery(&sealed, "Tr0ub4dor&3-night");
        let mut tampered: RecoveryEnvelope = serde_json::from_str(&sealed).unwrap();
        let mut bytes = URL_SAFE_NO_PAD.decode(&tampered.ciphertext_b64).unwrap();
        bytes[0] ^= 0x01;
        tampered.ciphertext_b64 = URL_SAFE_NO_PAD.encode(&bytes);
        let tamper = open_vault_recovery(
            &serde_json::to_string(&tampered).unwrap(),
            "Tr0ub4dor&3-morning",
        );
        assert_eq!(wrong.err(), Some(VaultEnvelopeError::Invalid));
        assert_eq!(tamper.err(), Some(VaultEnvelopeError::Invalid));
    }

    #[test]
    fn malformed_and_foreign_files_are_rejected() {
        assert!(open_vault_recovery("not json", GOLDEN_PASSPHRASE).is_err());
        assert!(open_vault_recovery("{}", GOLDEN_PASSPHRASE).is_err());
        let mut foreign: RecoveryEnvelope = serde_json::from_str(GOLDEN_ENVELOPE).unwrap();
        foreign.format = "ESSAKEY2".to_string();
        assert_eq!(
            open_vault_recovery(&serde_json::to_string(&foreign).unwrap(), GOLDEN_PASSPHRASE).err(),
            Some(VaultEnvelopeError::Invalid)
        );
        foreign.format = FORMAT.to_string();
        // Parameters a file names are bounded before any allocation.
        foreign.kdf.memory_kib = 1_000_000_000;
        assert_eq!(
            open_vault_recovery(&serde_json::to_string(&foreign).unwrap(), GOLDEN_PASSPHRASE).err(),
            Some(VaultEnvelopeError::Invalid)
        );
        foreign.kdf.memory_kib = KDF_MEMORY_KIB;
        foreign.kdf.salt_b64 = URL_SAFE_NO_PAD.encode([0u8; 8]);
        assert_eq!(
            open_vault_recovery(&serde_json::to_string(&foreign).unwrap(), GOLDEN_PASSPHRASE).err(),
            Some(VaultEnvelopeError::Invalid)
        );
    }

    /// Seals `plaintext` bytes under the fixed constants, so a test can build a
    /// valid envelope whose decrypted payload is not a recovery record. The KDF
    /// cost is real, so these tests cost one Argon2id derivation each.
    fn seal_raw_payload(plaintext: &[u8]) -> String {
        let params = params_for(KDF_MEMORY_KIB, KDF_ITERATIONS, KDF_PARALLELISM).unwrap();
        let key = derive_key(GOLDEN_PASSPHRASE, &golden_salt(), &params).unwrap();
        let cipher = XChaCha20Poly1305::new_from_slice(key.as_ref()).unwrap();
        let ciphertext = cipher
            .encrypt(
                &XNonce::from(golden_nonce()),
                Payload {
                    msg: plaintext,
                    aad: &[],
                },
            )
            .unwrap();
        serde_json::to_string(&RecoveryEnvelope {
            format: FORMAT.to_string(),
            kdf: RecoveryKdf {
                alg: KDF_ALG.to_string(),
                memory_kib: KDF_MEMORY_KIB,
                iterations: KDF_ITERATIONS,
                parallelism: KDF_PARALLELISM,
                salt_b64: URL_SAFE_NO_PAD.encode(golden_salt()),
            },
            cipher: RecoveryCipher {
                alg: CIPHER_ALG.to_string(),
                nonce_b64: URL_SAFE_NO_PAD.encode(golden_nonce()),
            },
            ciphertext_b64: URL_SAFE_NO_PAD.encode(ciphertext),
        })
        .unwrap()
    }

    /// A decrypt that succeeds but yields non-JSON bytes is one failure text,
    /// the same as a wrong passphrase: import has no payload-shape oracle.
    #[test]
    fn malformed_decrypted_payload_json_returns_invalid_without_panic() {
        let sealed = seal_raw_payload(b"{not valid json");
        assert_eq!(
            open_vault_recovery(&sealed, GOLDEN_PASSPHRASE).err(),
            Some(VaultEnvelopeError::Invalid)
        );
    }

    /// Well-formed payload JSON with an undecodable key is also one failure text,
    /// and the key copy in the payload is zeroized on that path.
    #[test]
    fn decrypted_payload_with_bad_vault_key_returns_invalid() {
        let payload = RecoveryPayload {
            vault_key_b64: "!!!".to_string(),
            created_at: GOLDEN_CREATED_AT.to_string(),
            device_id: GOLDEN_DEVICE_ID.to_string(),
        };
        let sealed = seal_raw_payload(&serde_json::to_vec(&payload).unwrap());
        assert_eq!(
            open_vault_recovery(&sealed, GOLDEN_PASSPHRASE).err(),
            Some(VaultEnvelopeError::Invalid)
        );
    }

    #[test]
    fn export_refuses_weak_passphrases() {
        let key = VaultKey::generate();
        let device = DeviceId::parse(GOLDEN_DEVICE_ID).unwrap();
        assert_eq!(
            seal_vault_recovery(&key, "short", &device),
            Err(VaultEnvelopeError::PassphraseTooShort(MIN_PASSPHRASE_CHARS))
        );
        // 12 characters, one letter only: above the length floor, below the bits.
        assert_eq!(
            seal_vault_recovery(&key, "aaaaaaaaaaaa", &device),
            Err(VaultEnvelopeError::PassphraseTooWeak(MIN_ENTROPY_BITS))
        );
    }

    #[test]
    fn entropy_estimates_track_the_floor() {
        assert_eq!(estimate_passphrase_entropy_bits(""), 0);
        assert!(estimate_passphrase_entropy_bits("password") < MIN_ENTROPY_BITS);
        assert!(estimate_passphrase_entropy_bits("aaaaaaaaaaaa") < MIN_ENTROPY_BITS);
        assert!(estimate_passphrase_entropy_bits("Tr0ub4dor&3") >= MIN_ENTROPY_BITS);
        assert!(
            estimate_passphrase_entropy_bits("correct horse battery staple")
                > estimate_passphrase_entropy_bits("Tr0ub4dor&3")
        );
        // One class only: 12 digits stay under the floor.
        assert!(estimate_passphrase_entropy_bits("4815162342") < MIN_ENTROPY_BITS);
    }

    #[test]
    fn export_uses_fresh_salt_and_nonce() {
        let key = VaultKey::generate();
        let device = DeviceId::parse(GOLDEN_DEVICE_ID).unwrap();
        let a: RecoveryEnvelope =
            serde_json::from_str(&seal_vault_recovery(&key, GOLDEN_PASSPHRASE, &device).unwrap())
                .unwrap();
        let b: RecoveryEnvelope =
            serde_json::from_str(&seal_vault_recovery(&key, GOLDEN_PASSPHRASE, &device).unwrap())
                .unwrap();
        assert_ne!(a.kdf.salt_b64, b.kdf.salt_b64);
        assert_ne!(a.cipher.nonce_b64, b.cipher.nonce_b64);
    }

    #[test]
    fn rfc3339_rendering_is_stable() {
        assert_eq!(format_rfc3339(0), "1970-01-01T00:00:00Z");
        assert_eq!(format_rfc3339(1_767_225_600), "2026-01-01T00:00:00Z");
        assert_eq!(format_rfc3339(-1), "1969-12-31T23:59:59Z");
        assert_eq!(utc_now_rfc3339().len(), 20);
    }
}
