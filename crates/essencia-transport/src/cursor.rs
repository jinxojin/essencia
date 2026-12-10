//! Per-peer resume cursors stored in `vault_meta` (`sync.cursor.<device>`).
//!
//! A cursor is the highest `seq` the peer has ACKed from *our* log, so the
//! next outbound page starts after it. Advancement is monotonic: a late or
//! out-of-order ACK is ignored rather than rewinding the cursor, which would
//! re-send already-delivered events.

use essencia_core::ids::DeviceId;
use essencia_core::store::{Database, StoreError};

/// Metadata key prefix for resume cursors.
pub const CURSOR_PREFIX: &str = "sync.cursor.";

/// `vault_meta` key holding our resume cursor for `peer`.
pub fn cursor_key(peer: &DeviceId) -> String {
    format!("{CURSOR_PREFIX}{}", peer.as_str())
}

/// Current cursor for `peer` (0 when never synced).
pub fn get_cursor(db: &Database, peer: &DeviceId) -> Result<i64, TransportError> {
    match db.meta(&cursor_key(peer))? {
        Some(raw) => raw
            .parse::<i64>()
            .map_err(|_| TransportError::CorruptCursor),
        None => Ok(0),
    }
}

/// Moves the cursor forward; returns whether it changed.
pub fn advance_cursor(
    db: &mut Database,
    peer: &DeviceId,
    to_seq: i64,
) -> Result<bool, TransportError> {
    let current = get_cursor(db, peer)?;
    if to_seq <= current {
        return Ok(false);
    }
    db.set_meta(&cursor_key(peer), &to_seq.to_string())?;
    Ok(true)
}

/// Cursor bookkeeping failures.
#[derive(Debug, thiserror::Error)]
pub enum TransportError {
    /// SQLite failure.
    #[error(transparent)]
    Store(#[from] StoreError),
    /// A stored cursor is not an integer.
    #[error("resume cursor in vault_meta is corrupt")]
    CorruptCursor,
}

#[cfg(test)]
mod tests {
    use super::*;
    use essencia_core::store::Database;

    #[test]
    fn cursor_starts_at_zero_and_only_moves_forward() {
        let mut db = Database::open_in_memory().unwrap();
        let peer = DeviceId::generate();
        assert_eq!(get_cursor(&db, &peer).unwrap(), 0);
        assert!(advance_cursor(&mut db, &peer, 5).unwrap());
        assert!(!advance_cursor(&mut db, &peer, 5).unwrap());
        assert!(!advance_cursor(&mut db, &peer, 3).unwrap(), "never rewinds");
        assert!(advance_cursor(&mut db, &peer, 6).unwrap());
        assert_eq!(get_cursor(&db, &peer).unwrap(), 6);
    }

    #[test]
    fn cursors_are_per_peer() {
        let mut db = Database::open_in_memory().unwrap();
        let a = DeviceId::generate();
        let b = DeviceId::generate();
        advance_cursor(&mut db, &a, 9).unwrap();
        assert_eq!(get_cursor(&db, &b).unwrap(), 0);
        assert_eq!(get_cursor(&db, &a).unwrap(), 9);
    }

    #[test]
    fn a_corrupt_cursor_is_reported_not_silently_zeroed() {
        let mut db = Database::open_in_memory().unwrap();
        let peer = DeviceId::generate();
        db.set_meta(&cursor_key(&peer), "not-a-number").unwrap();
        assert!(matches!(
            get_cursor(&db, &peer),
            Err(TransportError::CorruptCursor)
        ));
    }
}
