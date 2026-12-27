//! Cooperative cancellation for one on-device processing run (Stop in the
//! Capture Inspector).
//!
//! A plain boolean flag cannot express "cancel run N" safely: the shell
//! starts run N+1 the moment Stop flips the UI, and clearing the flag for
//! N+1 would let the still-decoding run N resume. Instead every cancel
//! bumps a monotonic generation counter; a run snapshots the generation
//! when it starts and stops as soon as the counter moves past its snapshot.
//! A run that starts after the cancel snapshots the new generation and is
//! never cancelled by a Stop aimed at the previous run.
//!
//! Pure (no native feature): the shell flips it through the additive
//! `cancel_processing_engine()` FFI method, so both the linked llama.cpp
//! decode loop and the write guard in the FFI transport observe it.

use std::sync::atomic::{AtomicU64, Ordering};

/// Bumped once per cooperative cancel request; never reset.
static CANCEL_GENERATION: AtomicU64 = AtomicU64::new(0);

/// A run's cancellation viewpoint: `true` once any cancel request landed
/// after this snapshot. Cheap to copy, no allocation on the decode path.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CancelToken(u64);

impl CancelToken {
    /// Captures the current generation — call once when the run starts.
    pub fn snapshot() -> Self {
        Self(CANCEL_GENERATION.load(Ordering::Acquire))
    }

    /// `true` when a cancel request landed after [`Self::snapshot`].
    pub fn cancelled(&self) -> bool {
        CANCEL_GENERATION.load(Ordering::Acquire) != self.0
    }
}

/// Requests cancellation of the running engine work. Idempotent and safe
/// to call with nothing running: it only moves the generation forward.
pub fn request_cancel() {
    CANCEL_GENERATION.fetch_add(1, Ordering::AcqRel);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_before_request_reports_cancelled() {
        // The counter is process-global, so compare against the token's own
        // generation rather than absolute values.
        let token = CancelToken::snapshot();
        request_cancel();
        assert!(token.cancelled());
    }

    #[test]
    fn token_taken_after_request_is_not_cancelled() {
        request_cancel();
        // Stop aimed at the previous run must not cancel this re-run.
        assert!(!CancelToken::snapshot().cancelled());
    }

    #[test]
    fn fresh_token_is_not_cancelled_until_requested() {
        let token = CancelToken::snapshot();
        assert!(!token.cancelled());
        assert_eq!(token, CancelToken::snapshot());
    }
}
