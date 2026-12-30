//! The UniFFI boundary consumed by Kotlin (`essencia-core` → Compose shell).
//!
//! Rules for this module:
//!
//! * Only plain data crosses the boundary — no rusqlite, no generic types, no
//!   `Result<T, rusqlite::Error>`; every failure becomes [`CoreError`].
//! * Key material is returned to the caller exactly once (to be stored in
//!   Android Keystore-wrapped storage) and is never persisted by the core.

use crate::engine::EngineError;
use crate::store::StoreError;

/// FFI-visible error. One variant keeps Kotlin's generated exception simple.
/// The field is `text`, not `message`: UniFFI-generated Kotlin would emit a
/// `val message` hiding `Throwable.message`, which Kotlin 2.2 rejects.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    /// Any core failure, with a human-readable, secret-free message.
    #[error("{text}")]
    Failure {
        /// What went wrong.
        text: String,
    },
}

impl From<crate::pairing::PairingError> for CoreError {
    fn from(error: crate::pairing::PairingError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<crate::crypto::CryptoError> for CoreError {
    fn from(error: crate::crypto::CryptoError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<StoreError> for CoreError {
    fn from(error: StoreError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<EngineError> for CoreError {
    fn from(error: EngineError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

impl From<crate::ids::IdError> for CoreError {
    fn from(error: crate::ids::IdError) -> Self {
        Self::Failure {
            text: error.to_string(),
        }
    }
}

pub mod handle;
pub mod identity;
pub mod records;
pub mod vault;

pub use handle::CoreHandle;
pub use handle::extract_cited_timestamps_ms;
pub use identity::*;
pub use records::*;
pub use vault::*;

#[cfg(test)]
mod tests;
