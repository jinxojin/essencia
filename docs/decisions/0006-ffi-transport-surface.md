# ADR-0006: FFI transport surface — Rust-owned session behind a blocking bridge

- **Status:** Accepted (spike-gated; §Follow-ups 1 passed 2026-12-10,
  slices 2–7 remain)
- **Date:** 2026-12-10
- **Scope:** How the Android shell drives `essencia-transport` (iroh session,
  LAN discovery, blobs) over UniFFI, ahead of the QR pairing / sync UI (M3).
  The decision is the *shape* of the surface; implementation slices are
  listed at the end and each lands on its own. No wire-format change.

## Context

`essencia-transport` is a complete Rust implementation (framing, cursors,
role-symmetric iroh session with paired-endpoint authentication, blob phase,
mDNS LAN binding — ADR-0002/0003/0004), but it has **no FFI surface**: the
Android build ships only `libessencia_core.so` with the synchronous
`CoreHandle` (`crates/essencia-core/src/ffi.rs`), and Kotlin never touches
the transport (grep-verified). Pairing/sync UI therefore needs an answer to:
how does Kotlin run a multi-second async network session owned by Rust?

Constraints that shape the choice:

- **One core, thin shells** (PRINCIPLES §3, AGENTS mobile rule 1): Kotlin
  must not re-implement framing, session auth, cursor, or blob logic. A
  second implementation in Kotlin (e.g. the iroh Kotlin bindings) drifts
  from the Rust session by construction.
- **Capture is instant** (PRINCIPLES §12): saving a capture must never block
  behind a running sync session. Today `CoreHandle` is one
  `Mutex<CoreInner{db, engine}>`, and the iroh session borrows
  `&mut SyncEngine` + `&mut Database` for its whole lifetime. Naively
  holding that lock across a session would freeze every workspace call for
  minutes — unacceptable.
- **No Tokio under every FFI call** (ADR-0001): the existing `CoreHandle`
  surface is synchronous SQLite work, called from `Dispatchers.IO`. The
  transport is the only async part, and it should be quarantined there.
- **Battery honesty** (ADR-0003/0004): endpoint + mDNS discovery are bound
  per session, never as an always-on daemon. Dropping `LanDiscovery` stops
  browse (ADR-0004 §4).
- **Paired identity is an `EndpointId`** (ADR-0003 §1): dialing uses the
  QR-paired node id, and the session authenticates
  `conn.remote_id()` against `paired_devices.node_id` before applying any
  batch. A freshly bound endpoint gets a fresh random id, so the endpoint
  secret must be persisted (Keystore-wrapped, like the device secret) for
  the paired id to stay valid across rebinds and restarts.
- **Crate graph has no cycle room**: `essencia-transport` depends on
  `essencia-core` (`store` feature). `essencia-core` therefore cannot
  depend on the transport, so a UniFFI transport object cannot live inside
  the core; and a transport-side handle that re-opens the DB by path would
  create a second `Database`/`SyncEngine` on one file — two HLC clocks
  diverging on `vault_meta.hlc.last`. The session must share the one
  workspace the `CoreHandle` owns.

Verified locally while writing this ADR (crate sources in the cargo
registry, uniffi 0.33.0 / iroh 1.6.0): UniFFI 0.33 supports per-function
`#[uniffi::export(async_runtime = "tokio")]` (pulls `async-compat`), and
iroh's `Endpoint::builder().secret_key(SecretKey)` derives a stable
`EndpointId` from the secret (`SecretKey::from_bytes`/`to_bytes` are
plain 32-byte conversions).

## Decision

**1. Rust owns the whole session; Kotlin calls one blocking façade.**
A new UniFFI object, `TransportHandle`, lives in a new bridge crate
`crates/essencia-mobile-ffi` — the Android-flavoured cdylib crate that
depends on `essencia-core` (`store` + `ffi`) and `essencia-transport`
(`iroh` + `lan-discovery`) and holds the only other `setup_scaffolding!`.
The bridge adds **no new third-party dependency** (uniffi, iroh, tokio,
mdns-sd are all already declared; see `THIRD_PARTY_NOTICES.md`). Kotlin
never sees frames, socket types, or endpoint objects — only plain-data
records and secret-free `CoreError`s, exactly like `CoreHandle`.

**2. Blocking methods on a caller-owned thread, not UniFFI async (v1).**
`sync_peer(...)` blocks and is called from Kotlin's IO dispatcher glued to
an Android foreground service (shell concern, §6), mirroring the existing
`CoreHandle` contract. Inside Rust, `TransportHandle` owns one Tokio
runtime (created lazily, dropped on close) and runs
`runtime.block_on(session)`. Rationale: one threading model across the
whole FFI surface; coroutine-cancellation semantics against spawned reader
tasks (ADR-0002's cancellation-loss bug) stay an internal Rust concern;
no `async-compat` dependency. The workspace refactor (§3) keeps the
session itself async-native, so a future ADR may swap in
`async_runtime = "tokio"` suspend functions without touching session code.

**3. Prerequisite core refactor: a shared, lock-per-operation `Workspace`.**
`essencia-core` gains a `Workspace` type (behind the existing `store`
feature, no new feature, pure `--no-default-features` build untouched)
owning the same `Mutex<CoreInner{db, engine}>`; `CoreHandle` becomes a
thin wrapper over `Arc<Workspace>` with a Rust-only
`workspace()` accessor (not exported). The iroh session is refactored to
take `&Workspace` (internal variants; the pure, socket-free
`next_batch`/`handle_message` helpers in `session.rs` keep their
engine/db signatures) and locks **only around synchronous apply / page /
cursor / auth steps — never across an `.await`**. Invariant: capture,
search, and list calls stay responsive while a session runs.

**4. Surface (plain data only).**

- `generate_endpoint_secret() -> String` and
  `endpoint_id_from_secret(secret_b64) -> String` — free functions so the
  pairing screen can show/encode our stable node id before any bind.
- `TransportHandle::new(core: Arc<CoreHandle>)` (bridge-internal
  construction path; Kotlin obtains the handle from the bridge factory
  function, never constructs a second workspace).
- `sync_peer(peer_node_id: String, blob_dir: String,
  wanted_hashes: Vec<String>) -> SyncOutcomeFfi` — binds endpoint +
  LAN discovery (with the persisted endpoint secret, §5), dials,
  runs the symmetric session incl. blob phase, returns aggregate
  applied/duplicate/stale/failed + blob stats (mirroring
  `SessionStats` / `BatchOutcomeFfi`). One session at a time per
  process; a concurrent call fails fast with `CoreError`. The peer
  `node_id` must match some `paired_devices` row (checked before dial;
  the session's remote-id authentication remains the authority).
  Dial-out only in v1; an accept-one entry point is a follow-up.
- `status() -> SyncStatusFfi` — cheap snapshot (phase + counters so far)
  from a progress cell the session updates per loop iteration. The
  Android foreground service polls it only *while a user-started session
  is active* to refresh its notification; no idle polling, no callbacks
  in v1 (a UniFFI callback interface may replace polling by future ADR).
- `cancel()` — sets a cancellation token the session loop selects on;
  `sync_peer` then returns normally with `outcome.cancelled = true` and
  partial counters. Cursors only advanced on Ack, so cancel/disconnect
  is always safe to retry (at-least-once + dedupe, ADR-0003).

**5. Endpoint identity is persisted.** `StoredIdentity` gains a
Keystore-wrapped `endpoint_secret_b64` field (same treatment as device
secret + vault key; never DB, logs, or backup). `bind_endpoint_lan`
gains a secret parameter (`Option<SecretKey>`; `None` = today's random
bind, for tests/desktop). Binding per session with the persisted secret
keeps the paired `EndpointId` stable across rebinds/restarts while mDNS
browse runs only during the session (ADR-0004 lifetime rule intact).
Kotlin must hold a `WifiManager.MulticastLock` for the session duration
(shell concern; mdns-sd cannot acquire it).

**6. Blobs stay file-backed at the boundary.** The bridge reads offered
blobs from and writes received blobs to `blob_dir/<blake3-hex>`; a
received blob is written **only after** hash verification (today's
`BlobReceiver` completes into memory — the bridge persists it on
completion and never writes partials). Kotlin computes `wanted_hashes`
from capture records (`audio_asset`/`image_asset`) whose files are
missing locally (presentation of local files, not sync logic — Rust
re-verifies every hash on send and receive regardless). The current
in-memory `BlobSender`/`BlobExchange` shape is a known v1 limitation for
large media; a file-backed sender is a named follow-up slice before
voice blobs ride real sessions.

**7. Android shell owns platform duties, nothing else.** Foreground
service + notification + Cancel action, MulticastLock, QR scan +
fingerprint confirm, peer list UI (existing `paired_devices` FFI).
The service owns the `TransportHandle` lifecycle (one per process);
the Activity never retains it. Trust boundaries are unchanged:
transport sees sealed bytes only; endpoint secret and vault key never
cross to Kotlin as anything but Keystore-wrapped stored strings.

## Consequences

- **Positive:** one session implementation serves desktop (direct Rust
  API) and mobile (bridge); wire format, cursors, auth, and blob rules
  cannot drift per shell; captures never block behind sync; mDNS and
  the endpoint exist exactly as long as a user-visible session plus the
  handle's lifetime; cancel/restart semantics reuse the existing
  at-least-once design.
- **Negative / accepted:** the Android build switches cargo-ndk and
  bindgen to the bridge crate (`libessencia_mobile.so`); the pure-core
  desktop adoption path is unaffected (`Workspace` is store-gated,
  mobile-ffi is not a desktop dependency), but desktop Phase B should
  target the Workspace-based session entry points (coordination note in
  `TASKS.md` §M4). Blocking façade means progress is a polled snapshot
  in v1, and a session thread is occupied for its duration (intended:
  the foreground service's executor, not the UI thread).
- **Unchanged:** `SYNC_PROTOCOL.md` (no wire change), golden vectors,
  migrations, crypto. `THIRD_PARTY_NOTICES.md` needs no entry (no new
  dependency) but the bridge crate is listed when it lands.

## Rejected alternatives

- **iroh Kotlin bindings / Kotlin framing in the shell:** second
  session implementation — framing, auth-order, and blob rules drift
  from Rust; violates PRINCIPLES §3. (iroh's own mobile bindings would
  still leave session logic to re-implement in Kotlin.)
- **UniFFI async suspend functions in v1:** viable in 0.33
  (`async_runtime = "tokio"`), rejected for v1 only — it introduces
  continuation/cancellation semantics across JNA on top of an already
  cancellation-sensitive session loop, for no behavioural gain over
  blocking-on-IO. §3 keeps this door open.
- **Byte-pipe bridge** (Rust exposes stateless frame step functions,
  Kotlin owns a TCP/TLS socket): smaller Rust surface, but Kotlin
  becomes a second transport implementation and loses iroh
  LAN/NAT/relay. Retained as the ADR-0003 §5 fallback binding if the
  real-device iroh go/no-go gate fails — not as the primary design.
- **Transport object inside `essencia-core`:** dependency cycle
  (transport → core). **Transport handle reopening the DB by path:**
  two engines/HLC clocks on one file.
- **Always-bound endpoint from app start:** stable id for free, but
  mDNS browse forever — battery rule violation (ADR-0004 §4).

## Follow-ups (implementation slices, in order)

1. **Spike (gate) — ✅ passed 2026-12-10:** bridge crate skeleton
   (`crates/essencia-mobile-ffi`, lib name `essencia_mobile`) — cdylib
   builds for arm64-v8a + x86_64 via cargo-ndk (debug + release; iroh
   and mdns-sd cross-compile and link into the one self-contained
   `libessencia_mobile.so` — `llvm-readelf` shows only system-lib
   NEEDED entries; cargo-ndk's extra dep `.so` copies are deleted by
   the Gradle tasks), `uniffi-bindgen --library` merges both
   components' metadata and generates `essencia_core.kt` +
   `essencia_mobile.kt`, and the `CoreHandle` Kotlin API is unchanged
   (the one-line generated diff is the loaded library name,
   `essencia_core` → `essencia_mobile`). Android debug+release APKs
   assemble with only `libessencia_mobile.so` per ABI; lint 0 errors
   (1 pre-existing warning), JVM tests pass. Slices 2–7 proceed on
   this foundation.
2. **Core — ✅ done 2026-12-10:** `Workspace` extracted to
   `essencia-core/src/workspace.rs` (store-gated, no UniFFI types);
   `CoreHandle` now wraps `Arc<Workspace>` with a Rust-only
   `workspace()` accessor, all FFI methods otherwise untouched. New
   tests: save/list through `Workspace::with`, 8-thread concurrent
   saves. `--no-default-features` still 0-dep (30 tests), store-only
   build compiles without `ffi`, Android bindings/API unchanged.
3. **Transport — ✅ done 2026-12-10:** session entry points
   (`sync_now`, `sync_now_with_blobs`, `serve_and_sync`, `run_session*`)
   take `&Workspace` and lock per operation via a `with_workspace`
   helper (guard never escapes the closure — no lock across `.await`);
   `SessionError` gained a `Workspace` variant. Pure
   `next_batch`/`handle_message` keep engine/db signatures. Existing
   iroh/blob/LAN tests green on the new shape, plus
   `save_completes_while_session_in_flight`: a save on the same
   workspace lands mid-session and travels on the next one.
4. **Endpoint secret — ✅ done 2026-12-10:** `bind_endpoint_lan(device,
   Option<SecretKey>)` (iroh builder `.secret_key`; `None` = random
   bind); transport test proves one secret reproduces the same
   `EndpointId` across rebinds and a different secret differs. Bridge
   free functions `generate_endpoint_secret` /
   `endpoint_id_from_secret` (secret-free `CoreError` on malformed
   input) replace the spike placeholders; bridge test binds a real
   endpoint with the secret and asserts the bound id equals the derived
   id. Kotlin persistence (`endpoint_secret_b64` in
   `DeviceIdentityStore`) lands with slice 6.
5. **Bridge façade — ✅ done 2026-12-10:** `TransportHandle`
   (`new_transport_handle(core, endpoint_secret)`; blocking
   `sync_peer` / `cancel` / `status` / `shutdown`), one-session guard,
   Rust-owned multi-thread Tokio runtime (created lazily, `Arc` so
   teardown never blocks the caller), progress cell + phase snapshot,
   paired-node check before dial, blob files read from / written to
   `blob_dir` only after hash verification, panic-guarded `block_on`.
   Transport gained `CancelToken` + `SessionControl` (progress sink),
   `sync_now_with_blobs_controlled`, a bounded mDNS-addressing dial
   retry (20s deadline, 2s per attempt — a fresh bind otherwise races
   discovery), and a protocol-complete grace: once Done+BlobPhaseDone
   flowed both ways, EOFs get 2s then the session ends regardless of
   stream FINs (a peer dropping its connection after finishing could
   otherwise stall the session to the QUIC idle timeout). Host tests:
   two-handles converge + blob exchange over real mDNS; cancel against
   an idle peer returns `cancelled=true` with cursor unmoved; transport
   pre-cancelled-token test. (LAN tests serialize on a lock — parallel
   mDNS daemons on one host starve each other's discovery.)
6. **Android — ✅ done 2026-12-10:** `endpoint_secret_b64` in
   `DeviceIdentityStore` (Keystore-wrapped like the other secrets;
   minted+persisted on first launch and migrated onto pre-slice-6
   installs without touching the vault). Foreground `SyncService`
   (`dataSync` type): owns the notification with a Cancel action,
   holds `MulticastLock` for the session, computes wanted blob hashes
   from local captures, drives one blocking `syncPeer`, polls
   `status()` only while that session runs, and reports the honest
   outcome (applied/blobs, cancelled, or the secret-free error).
   `Sync now` in the scaffold UI starts it against the first paired
   device (honest "no paired device yet" until QR pairing lands) and
   requests `POST_NOTIFICATIONS` at tap time on Android 13+.
   Manifest: INTERNET + network/multicast + FGS permissions.
   Verified: assembleDebug + lint (0 errors) + JVM tests. Real
   phone↔desktop LAN test remains the ADR-0003 §5 go/no-go gate
   (hardware-blocked, unchanged).
7. **File-backed blob sender — ✅ done 2026-12-10:** `BlobSender`
   streams from any `Read` (`new_reader`, declared size, incremental
   BLAKE3 while sending; read failures/short reads end the blob
   truncated so the receiver ACKs `ok=false` — receiver stays the
   verifier). `BlobOffer::{memory,file}` replaces the in-memory
   `(hash, bytes)` offer tuple; the session opens files lazily only
   for wanted hashes (`BlobError::Io` counts as a failed blob). The
   bridge now offers blob-store files without reading them into RAM;
   received blobs still reassemble in memory on the receiver side
   (bounded by the 256 MiB cap — a receiver-side spill-to-disk is a
   possible follow-up, not needed for voice-sized blobs).
