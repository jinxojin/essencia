//! Dumb sync framing over byte pipes (`docs/SYNC_PROTOCOL.md` §5–6).
//!
//! A transport here is *only* a message codec plus cursor bookkeeping: it
//! frames `EventBatch` / `Ack` messages as length-prefixed JSON and tracks the
//! per-peer resume cursor in `vault_meta` (`sync.cursor.<device>`). It never
//! opens a socket, never sees plaintext entity data, and never needs the vault
//! key — the log dedupes, so at-least-once delivery in sender order is the
//! entire contract a real socket (or a hand-delivered `Vec<u8>` in a test) has
//! to satisfy.
//!
//! ACK policy: the receiver ACKs the **last event id of the batch**, even if
//! some events failed to decode. Failed events are never logged, and
//! re-delivering them would fail forever, so ACKing past them is deliberate:
//! the caller surfaces `BatchOutcome::failed` to the user instead of spinning.
//! The sender advances its cursor monotonically and ignores ACKs addressed to
//! another device.
//!
//! Adding `iroh`/`iroh-blobs` (M3) is a new external dependency and therefore
//! needs an ADR in `docs/decisions/` first; this crate stays dependency-free
//! beyond `essencia-core` so framing stays testable on the host.

pub mod blobs;
#[cfg(feature = "store")]
pub mod cursor;
pub mod framing;
pub mod pairing;
#[cfg(feature = "store")]
pub mod session;

#[cfg(all(feature = "store", feature = "iroh"))]
pub mod iroh_transport;

#[cfg(all(feature = "store", feature = "lan-discovery"))]
pub mod lan_discovery;

pub use blobs::{
    BLOB_CHUNK_BYTES, BlobError, BlobExchange, BlobOffer, BlobReceiver, BlobSender, MAX_BLOB_BYTES,
};
#[cfg(feature = "store")]
pub use cursor::{advance_cursor, cursor_key, get_cursor};
pub use framing::{Ack, Decoder, Message, encode_frame};
pub use pairing::{
    MAX_PAIR_FRAME_BYTES, PAIR_AAD, PAIR_ALPN, PairDecoder, PairError, PairMessage,
    PairRequestPayload, encode_pair_frame, open_pair_request, seal_pair_request,
};
#[cfg(feature = "store")]
pub use session::{
    HandleResult, SessionError, default_limit, dynamic_blob_exchange, handle_message, next_batch,
};
