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

pub mod backup;
pub mod crypto;
pub mod derive;
pub mod diarization;
pub mod domain;
#[cfg(feature = "store")]
pub mod engine;
#[cfg(feature = "ffi")]
pub mod ffi;
pub mod hlc;
pub mod ids;
pub mod pairing;
pub mod search_hybrid;
#[cfg(feature = "store")]
pub mod store;
#[cfg(feature = "store")]
pub mod store_embeddings;
#[cfg(feature = "store")]
pub mod store_speakers;
pub mod sync;
pub mod tape_ask;
pub mod tape_markers;
pub mod vault_envelope;
#[cfg(feature = "store")]
pub mod workspace;

pub use backup::{BackupFiles, BackupSnapshot, WorkspaceBackup};
pub use crypto::{CryptoError, DeviceIdentity, SealedEnvelope, VaultKey, content_hash};
pub use diarization::{MAX_TAPE_SEGMENTS, validate_tape_segments};
pub use domain::{
    AiStamp, Capture, CaptureKind, CaptureLink, Collection, CollectionKind, SYNC_PREFS_ENTITY_ID,
    SpaceEvent, SyncPrefs, SyncStamp, SyncedSpeakerProfile, TAPE_TAG, TAPE_TAG_LEGACY, Task,
    TaskStatus, is_tape_tag, normalize_tags,
};
pub use hlc::{Hlc, HlcClock};
pub use ids::{DeviceId, EntityId};
pub use pairing::{PairingError, PairingPayload};
#[cfg(feature = "store")]
pub use store::{Database, PairedDevice, StoreError};
pub use sync::{
    EntityKind, EventBatch, Op, SPEAKER_PROFILE_LOG_PREFIX, SyncError, SyncEvent,
    decode_log_kind_and_id, encode_log_kind_and_id, incoming_wins_self_slot, should_apply,
};
pub use vault_envelope::{
    RecoveredVault, VaultEnvelopeError, estimate_passphrase_entropy_bits, open_vault_recovery,
    seal_vault_recovery,
};
#[cfg(feature = "store")]
pub use workspace::{CoreInner, Workspace, WorkspaceError};

#[cfg(feature = "ffi")]
uniffi::setup_scaffolding!();

/// Semver of the shared core, surfaced in both apps' About screens.
pub const CORE_VERSION: &str = env!("CARGO_PKG_VERSION");

#[cfg(test)]
mod tests {
    #[test]
    fn crate_exports_are_wired() {
        // Wiring check, not a version pin: CORE_VERSION must track
        // the crate version (a hardcoded literal went stale at the
        // 1.0.0 bump and failed the suite until the 2026-12-15 sweep).
        assert_eq!(super::CORE_VERSION, env!("CARGO_PKG_VERSION"));
        assert_eq!(super::domain::MAX_TAGS_PER_CAPTURE, 8);
    }
}
