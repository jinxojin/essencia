//! Android bridge library (ADR-0006, spike slice).
//!
//! This crate exists so the Android shell ships **one** cdylib
//! (`libessencia_mobile.so`) whose UniFFI metadata merges the existing
//! `essencia-core` surface (`CoreHandle`, records, `CoreError`) with the
//! transport surface defined here. `essencia-transport` stays UniFFI-free
//! (desktop consumes it as plain Rust); `essencia-core` cannot host the
//! transport object (it would be a dependency cycle: transport → core).
//!
//! Slice 1 (spike) proves only the packaging: this crate builds for the
//! Android ABIs, `uniffi-bindgen --library` generates bindings for both
//! components, and the pre-existing Kotlin API is unchanged. The real
//! `TransportHandle` (workspace sharing, endpoint secret, blocking
//! session façade) lands in later slices per ADR-0006.

/// Returns the sync ALPN from `essencia-transport`.
///
/// Spike-only proof that the transport crate (iroh + mDNS) links into the
/// bridge cdylib for every target; replaced by the real endpoint helpers
/// (`generate_endpoint_secret`, `endpoint_id_from_secret`) in slice 4.
#[uniffi::export]
pub fn transport_alpn() -> String {
    String::from_utf8_lossy(essencia_transport::iroh_transport::ALPN).into_owned()
}

/// Bridge crate semver (Kotlin generation smoke check, not user-facing).
#[uniffi::export]
pub fn mobile_bridge_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

uniffi::setup_scaffolding!();

#[cfg(test)]
mod tests {
    #[test]
    fn alpn_matches_transport_constant() {
        assert_eq!(super::transport_alpn(), "essencia-sync/v1");
        assert_eq!(super::mobile_bridge_version(), "0.1.0");
    }
}
