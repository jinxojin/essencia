//! Android bridge library (ADR-0006).
//!
//! This crate exists so the Android shell ships **one** cdylib
//! (`libessencia_mobile.so`) whose UniFFI metadata merges the existing
//! `essencia-core` surface (`CoreHandle`, records, `CoreError`) with the
//! transport surface defined here. `essencia-transport` stays UniFFI-free
//! (desktop consumes it as plain Rust); `essencia-core` cannot host the
//! transport object (it would be a dependency cycle: transport → core).
//!
//! Slices so far: 1 (spike — packaging/bindgen merge proven end-to-end)
//! and 4 (endpoint secret helpers below). The `TransportHandle` session
//! façade is slice 5; the Android foreground service is slice 6.

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use essencia_core::ffi::CoreError;
use iroh::SecretKey;

fn failure(text: &str) -> CoreError {
    CoreError::Failure {
        text: text.to_string(),
    }
}

/// Generates a new endpoint secret (32 random bytes, URL-safe base64).
///
/// First launch only: the shell persists the result Keystore-wrapped
/// alongside the device secret (ADR-0006 §5) — never in the database,
/// logs, or backups. It fixes this device's iroh `EndpointId` (the
/// pairing `node_id`) across rebinds and restarts.
#[uniffi::export]
pub fn generate_endpoint_secret() -> String {
    URL_SAFE_NO_PAD.encode(SecretKey::generate().to_bytes())
}

/// Derives the `EndpointId` (pairing `node_id` string) for a persisted
/// endpoint secret, without binding an endpoint — the pairing screen
/// needs our stable node id before any session starts.
#[uniffi::export]
pub fn endpoint_id_from_secret(secret_base64: String) -> Result<String, CoreError> {
    Ok(parse_endpoint_secret(&secret_base64)?.public().to_string())
}

fn parse_endpoint_secret(secret_base64: &str) -> Result<SecretKey, CoreError> {
    let bytes = URL_SAFE_NO_PAD
        .decode(secret_base64.as_bytes())
        .map_err(|_| failure("endpoint secret is not valid base64"))?;
    let bytes: [u8; 32] = bytes
        .try_into()
        .map_err(|_| failure("endpoint secret must be 32 bytes"))?;
    Ok(SecretKey::from_bytes(&bytes))
}

uniffi::setup_scaffolding!();

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generated_secret_derives_a_stable_id() {
        let secret = generate_endpoint_secret();
        assert_eq!(URL_SAFE_NO_PAD.decode(secret.as_bytes()).unwrap().len(), 32);
        let id = endpoint_id_from_secret(secret.clone()).unwrap();
        assert_eq!(endpoint_id_from_secret(secret).unwrap(), id);
        // 64-char hex EndpointId, stable across derivations.
        assert_eq!(id.len(), 64);
    }

    #[test]
    fn endpoint_id_matches_secret_public_key() {
        let secret = SecretKey::from_bytes(&[7u8; 32]);
        let encoded = URL_SAFE_NO_PAD.encode(secret.to_bytes());
        assert_eq!(
            endpoint_id_from_secret(encoded).unwrap(),
            secret.public().to_string()
        );
    }

    #[tokio::test]
    async fn bound_endpoint_id_matches_derived_id() {
        // The pairing screen shows `endpoint_id_from_secret`; a session
        // binds with the same secret — the two ids must be identical.
        let secret_base64 = generate_endpoint_secret();
        let secret = parse_endpoint_secret(&secret_base64).unwrap();
        let device = essencia_core::ids::DeviceId::generate();
        let (endpoint, _disc) =
            essencia_transport::lan_discovery::bind_endpoint_lan(&device, Some(secret))
                .await
                .unwrap();
        assert_eq!(
            endpoint.id().to_string(),
            endpoint_id_from_secret(secret_base64).unwrap()
        );
    }

    #[test]
    fn rejects_malformed_secrets_without_panicking() {
        assert!(endpoint_id_from_secret("!!!".into()).is_err());
        assert!(endpoint_id_from_secret(URL_SAFE_NO_PAD.encode([0u8; 8])).is_err());
        assert!(endpoint_id_from_secret(String::new()).is_err());
    }
}
