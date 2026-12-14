//! Stable identifiers shared by every Essencia surface.
//!
//! Device ids are 16 lowercase hex characters (8 random bytes). Entity ids are
//! UUIDv7 so they sort by creation time, which keeps paging cheap on the event
//! log and on captures created offline on the phone.

use std::fmt;

use serde::{Deserialize, Serialize};
use uuid::Uuid;

/// An 8-byte random device identifier rendered as 16 lowercase hex chars.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct DeviceId(String);

impl DeviceId {
    /// Creates a fresh random device id from the OS CSPRNG.
    pub fn generate() -> Self {
        let mut bytes = [0u8; 8];
        getrandom::fill(&mut bytes).expect("OS CSPRNG unavailable");
        Self(hex(&bytes))
    }

    /// The reserved id for rows written before the sync columns existed.
    ///
    /// Deliberately not `const fn` (a `const` cannot build a `String`), and
    /// deliberately fixed: every device must agree on the same sentinel or
    /// conflict resolution differs between peers.
    pub fn legacy() -> Self {
        Self::parse("0000000000000000").expect("reserved id is valid")
    }

    /// Parses a device id, rejecting anything that is not 16 lowercase hex chars.
    pub fn parse(raw: impl Into<String>) -> Result<Self, IdError> {
        let raw = raw.into();
        let valid = raw.len() == 16
            && raw
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b));
        if valid {
            Ok(Self(raw))
        } else {
            Err(IdError::MalformedDeviceId(raw))
        }
    }

    /// Borrows the canonical hex representation.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl fmt::Display for DeviceId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

/// A monotonic, time-sortable entity id (UUIDv7 as canonical lowercase text).
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct EntityId(String);

impl EntityId {
    /// Generates a UUIDv7, so ids sort in creation order across devices.
    pub fn new() -> Self {
        Self(Uuid::now_v7().to_string())
    }

    /// Parses an existing UUID (any version) into an entity id,
    /// canonicalized to lowercase hyphenated text: the same UUID
    /// in upper-case or braced form must not become a distinct
    /// identity from the generated form.
    pub fn parse(raw: impl Into<String>) -> Result<Self, IdError> {
        let raw = raw.into();
        let parsed = Uuid::parse_str(&raw).map_err(|_| IdError::MalformedEntityId(raw.clone()))?;
        Ok(Self(parsed.to_string()))
    }

    /// Borrows the canonical lowercase UUID text.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl Default for EntityId {
    fn default() -> Self {
        Self::new()
    }
}

impl fmt::Display for EntityId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

/// Identifier parsing failures.
#[derive(Debug, thiserror::Error)]
pub enum IdError {
    /// Device ids must be exactly 16 lowercase hex characters.
    #[error("malformed device id: {0}")]
    MalformedDeviceId(String),
    /// Entity ids must parse as a UUID.
    #[error("malformed entity id: {0}")]
    MalformedEntityId(String),
}

fn hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(char::from_digit((byte >> 4) as u32, 16).expect("nibble"));
        out.push(char::from_digit((byte & 0x0f) as u32, 16).expect("nibble"));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_ids_are_16_hex_chars_and_round_trip() {
        let id = DeviceId::generate();
        assert_eq!(id.as_str().len(), 16);
        assert_eq!(DeviceId::parse(id.as_str()).unwrap(), id);
    }

    #[test]
    fn device_id_parser_rejects_short_or_uppercase() {
        assert!(DeviceId::parse("abc").is_err());
        assert!(DeviceId::parse("ABCDEF0123456789").is_err());
        assert!(DeviceId::parse("abcdef0123456789").is_ok());
    }

    #[test]
    fn entity_ids_are_time_sortable() {
        let first = EntityId::new();
        std::thread::sleep(std::time::Duration::from_millis(2));
        let second = EntityId::new();
        assert!(first < second, "{first} should sort before {second}");
        assert_eq!(EntityId::parse(first.to_string()).unwrap(), first);
    }
}
