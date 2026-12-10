//! Hybrid Logical Clock (HLC).
//!
//! The HLC is the only ordering authority in Essencia's sync log. It pairs a
//! physical wall-clock reading with a Lamport counter so that:
//!
//! * events from one device are strictly increasing even when the wall clock
//!   stalls or steps backwards (NTP correction, suspend/resume), and
//! * events received from another device still sort after everything this
//!   device has already emitted.
//!
//! Encoding is fixed-width lowercase hex (`16 + 8` chars), so the database
//! text ordering is exactly the HLC ordering and `ORDER BY hlc` is correct in
//! both SQLite and Kotlin-side caching.

use std::fmt;
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

/// A hybrid logical timestamp. Field order defines the total order.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
pub struct Hlc {
    /// Physical milliseconds since the Unix epoch (borrowed or advanced).
    pub wall_ms: u64,
    /// Logical counter within `wall_ms`.
    pub counter: u32,
}

impl Hlc {
    /// The zero timestamp; sorts before every real event.
    pub const ZERO: Self = Self {
        wall_ms: 0,
        counter: 0,
    };

    /// Builds a timestamp directly. Prefer [`HlcClock::tick`].
    pub const fn new(wall_ms: u64, counter: u32) -> Self {
        Self { wall_ms, counter }
    }

    /// Renders the 24-character sortable form used on the wire and in SQLite.
    pub fn encode(&self) -> String {
        format!("{:016x}{:08x}", self.wall_ms, self.counter)
    }

    /// Parses the 24-character sortable form.
    pub fn decode(raw: &str) -> Result<Self, HlcError> {
        if raw.len() != 24 || !raw.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(HlcError::Malformed(raw.to_string()));
        }
        let wall_ms = u64::from_str_radix(&raw[..16], 16)
            .map_err(|_| HlcError::Malformed(raw.to_string()))?;
        let counter = u32::from_str_radix(&raw[16..], 16)
            .map_err(|_| HlcError::Malformed(raw.to_string()))?;
        Ok(Self { wall_ms, counter })
    }
}

impl fmt::Display for Hlc {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.encode())
    }
}

impl Default for Hlc {
    fn default() -> Self {
        Self::ZERO
    }
}

/// Local clock state for one device.
#[derive(Clone, Debug, Default)]
pub struct HlcClock {
    last: Hlc,
}

impl HlcClock {
    /// Creates a clock that has never emitted an event.
    pub fn new() -> Self {
        Self { last: Hlc::ZERO }
    }

    /// Creates a clock resuming from a persisted timestamp (on app start).
    pub fn resume_from(last: Hlc) -> Self {
        Self { last }
    }

    /// The most recent timestamp this clock produced or observed.
    pub fn last(&self) -> Hlc {
        self.last
    }

    /// Emits the next local timestamp. Guaranteed strictly greater than `last`.
    pub fn tick(&mut self) -> Hlc {
        let now = wall_ms();
        let next = if now > self.last.wall_ms {
            Hlc::new(now, 0)
        } else {
            self.last.bump()
        };
        self.last = next;
        next
    }

    /// Absorbs a remote timestamp, returning this device's next timestamp.
    ///
    /// This is what makes cross-device causality hold: after observing a remote
    /// event, any local event sorts strictly after it.
    pub fn observe(&mut self, remote: Hlc) -> Hlc {
        let now = wall_ms();
        let next = if now > self.last.wall_ms && now > remote.wall_ms {
            Hlc::new(now, 0)
        } else if remote.wall_ms > self.last.wall_ms {
            remote.bump()
        } else if remote.wall_ms == self.last.wall_ms {
            Hlc::new(
                self.last.wall_ms,
                self.last.counter.max(remote.counter).saturating_add(1),
            )
        } else {
            self.last.bump()
        };
        self.last = next;
        next
    }
}

impl Hlc {
    fn bump(&self) -> Self {
        match self.counter.checked_add(1) {
            Some(counter) => Self::new(self.wall_ms, counter),
            None => Self::new(self.wall_ms.saturating_add(1), 0),
        }
    }
}

/// Timestamp decoding failures.
#[derive(Debug, thiserror::Error)]
pub enum HlcError {
    /// Timestamps must be 24 lowercase hex characters.
    #[error("malformed HLC: {0}")]
    Malformed(String),
}

fn wall_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encoding_is_fixed_width_and_order_preserving() {
        let a = Hlc::new(1, 0);
        let b = Hlc::new(1, 1);
        let c = Hlc::new(2, 0);
        assert_eq!(a.encode().len(), 24);
        assert!(a.encode() < b.encode());
        assert!(b.encode() < c.encode());
        assert_eq!(Hlc::decode(&c.encode()).unwrap(), c);
    }

    #[test]
    fn decode_rejects_bad_input() {
        assert!(Hlc::decode("nope").is_err());
        assert!(Hlc::decode(&"z".repeat(24)).is_err());
    }

    #[test]
    fn local_ticks_are_strictly_increasing() {
        let mut clock = HlcClock::resume_from(Hlc::new(wall_ms() + 60_000, 0));
        let first = clock.tick();
        let second = clock.tick();
        assert!(second > first);
    }

    #[test]
    fn observing_a_future_device_advances_past_it() {
        let mut clock = HlcClock::new();
        let remote = Hlc::new(wall_ms() + 3_600_000, 7);
        let ticked = clock.observe(remote);
        assert!(ticked > remote, "{ticked:?} must sort after {remote:?}");
        let next = clock.tick();
        assert!(next > ticked);
    }

    #[test]
    fn observing_a_past_device_does_not_move_backwards() {
        let mut clock = HlcClock::new();
        let first = clock.tick();
        let ticked = clock.observe(Hlc::new(1, 0));
        assert!(ticked > first);
    }
}
