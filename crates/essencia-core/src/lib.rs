//! # essencia-core
//!
//! The shared, GPL-3.0-or-later core of the Essencia ecosystem: one Rust crate
//! that Essencia Desktop and Essencia Mobile both compile against, so domain
//! records, encryption, conflict resolution, and the sync wire format can never
//! drift apart.
//!
//! ```text
//! Essencia Desktop (Rust/Iced)      Essencia Mobile (Kotlin/Compose)
//!            │                                  │
//!            └────────── essencia-core ─────────┘
//!                     (uniffi bindings)
//! ```
//!
//! Layers inside the crate (one direction only):
//!
//! ```text
//! domain ──▶ hlc ──▶ crypto ──▶ sync ──▶ store
//!                                       └▶ ffi (uniffi boundary)
//! ```
//!
//! Nothing here performs I/O beyond the local SQLite file. Transports (`iroh`,
//! HTTP to a self-hosted node) live in a separate crate so the core stays
//! testable without a network.

pub mod crypto;
pub mod domain;
pub mod engine;
pub mod ffi;
pub mod hlc;
pub mod ids;
pub mod pairing;
pub mod store;
pub mod sync;

pub use crypto::{CryptoError, DeviceIdentity, SealedEnvelope, VaultKey, content_hash};
pub use domain::{
    Capture, CaptureKind, Collection, CollectionKind, SpaceEvent, SyncStamp, Task, TaskStatus,
    normalize_tags,
};
pub use hlc::{Hlc, HlcClock};
pub use ids::{DeviceId, EntityId};
pub use pairing::{PairingError, PairingPayload};
pub use store::{Database, StoreError};
pub use sync::{EntityKind, EventBatch, Op, SyncError, SyncEvent, should_apply};

uniffi::setup_scaffolding!();

/// Semver of the shared core, surfaced in both apps' About screens.
pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");

#[cfg(test)]
mod tests {
    #[test]
    fn crate_exports_are_wired() {
        assert_eq!(super::CORE_VERSION, "0.1.0");
        assert_eq!(super::domain::MAX_TAGS_PER_CAPTURE, 8);
    }
}
