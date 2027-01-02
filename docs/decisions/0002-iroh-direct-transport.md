# ADR-0002: iroh for the direct transport; blobs deferred behind a canary flag

- **Status:** Accepted
- **Date:** 2026-12-10
- **Scope:** Essencia Mobile M3 — direct LAN/internet transport dependencies
  (`iroh`, `tokio`), gated behind an optional Cargo feature. `iroh-blobs` is
  accepted in principle but not yet added.

## Context

`essencia-transport` frames `EventBatch`/`Ack` over byte pipes with cursors
and ACKs (implemented; 13 tests). AGENTS.md rule 6 requires an ADR before any
new dependency. The protocol doc names `iroh` + `iroh-blobs` as transport #1.

Constraints that shape the choice:

- ADR-0001 kept the core runtime-free: "no Tokio runtime wanted under every
  FFI call". A QUIC stack must therefore not be part of the default build.
- Pairing already exchanges an `iroh EndpointId` (`node_id`), so identity and
  key exchange are solved; the transport needs no certificates or CA.
- Battery rule (AGENTS mobile #7): sessions are user-started; no polling.
- `iroh-blobs` is on its "canary" series (0.104/0.105): the maintainers
  explicitly label it not production-quality yet. Media transfer is not on
  the critical path for the next milestone (QR pairing UI + desktop interop).

## Decision

1. **Add `iroh 1.6` and `tokio` (runtime, `rt`, `net` features) as optional
   dependencies of `essencia-transport`, under Cargo feature `iroh`.**
   Default features of `essencia-transport` remain socket-free and
   runtime-free, so the Android FFI path and host tests never link QUIC.
   The desktop's Kotlin-less build can enable the feature; mobile enables it
   only for the foreground sync service.

2. **Role-symmetric session over one connection, three message kinds.**
   One bidirectional stream pair per side: a `Hello` frame (device id, so the
   sender-side cursor key is known), then `Batch`/`Ack` frames from the
   already-tested framing codec, then `Done` + EOF. Each side writes a batch,
   then reads what arrives and answers it — no lockstep, no polling, bounded
   by the per-page 256-event cap. `Hello`/`Done` extend *framing*, not the
   frozen v1 `EventBatch` wire format. Handshakes are bounded: stream
   accept and the peer `Hello` share one ~10 s deadline, connection setup
   waits are bounded (the plain dial has the same ~10 s deadline), and at
   most 64 frames may queue before an authenticated `Hello` (an
   unauthenticated peer cannot hold a session or force unbounded
   buffering). The listener serves connections concurrently under
   admission caps — at most 4 pre-authentication handshakes, 4
   authenticated sessions, and 2 sessions per peer endpoint. The
   listener refuses or drops excess attempts for the peer to retry and
   never queues them, so a silent or long-running peer cannot block
   other paired peers.

3. **Dial by the paired `EndpointId`; mDNS discovery is a follow-up.**
   Direct dial already works on LAN via the QR-paired node id. LAN auto-
   discovery (mDNS) will be evaluated against iroh's discovery framework in
   a later increment and needs its own dependency review if it pulls one.

4. **`iroh-blobs 0.105` accepted in principle, added only when it reaches a
   stable release** or when media transfer is scheduled. Until then, media
   blobs travel via the self-hosted Essentia node's content-addressed HTTP
   PUT (protocol §7), which needs no new Rust dependency. The BLAKE3 hash →
   blob → event-reference flow is unchanged either way.

## Consequences

- `cargo test`/`build --release` defaults stay fast and offline;
  `--features iroh` compiles QUIC and runs real in-process endpoint tests.
- Tokio exists exactly once per process, owned by the transport feature; the
  core and FFI stay synchronous (ADR-0001 intact).
- `Hello`/`Done` belong to the transport codec; a node relay (§6.2) that only
  stores opaque batches is unaffected.
- Deferring blobs keeps a not-yet-stable crate out of the shipping tree; the
  HTTP node path gives media a working route without it.

## Rejected alternatives

- **libp2p**: larger dependency tree, no BLAKE3/content-addressed story, and
  pairing would need a new identity mapping onto its peer ids.
- **Plain QUIC (quinn) without iroh**: hole punching and relay traversal are
  the whole reason for iroh; phones on cellular NATs need it.
- **HTTP/WebDAV only**: fine for the self-hosted node, but pointless for
  direct device-to-device without hole punching.
- **Add `iroh-blobs` now**: would pin a canary API the maintainers still
  reserve the right to break, for a feature no milestone needs yet.
