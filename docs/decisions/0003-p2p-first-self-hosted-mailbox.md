# ADR-0003: P2P-first sync, user-hosted mailbox node, internet relay opt-in

- **Status:** Accepted
- **Date:** 2026-12-10
- **Scope:** Essencia sync connectivity — direct device-to-device transport
  (primary), the future self-hosted `essencia-node` mailbox (async fallback),
  and iroh relay/NAT traversal (explicit opt-in). Applies to mobile M3,
  the future desktop ingress (M4), and any node implementation.

## Context

`essencia-core` sync (ADR-0001) and the `iroh` session (ADR-0002) assume a
byte pipe between two online devices. Two situations that misses:

1. **The peer is asleep or on another network.** The phone captures all day;
   the desktop (the AI "brain") may be off or unreachable. Direct P2P alone
   silently degrades to "sync when you remember, on the same Wi-Fi".
2. **Discovery/NAT.** The current iroh binding (`presets::Minimal` +
   in-process `MemoryLookup`) only proves the session logic in tests.
   Reaching a real phone across a LAN or NAT needs discovery, and optionally
   relay/hole-punching — infrastructure choices with privacy trade-offs.

Project constraints that shape the choice (both repos' `AGENTS.md`):
local-first, no accounts, no cloud SDKs, no FCM/push, no telemetry,
no polling loops or background services the user did not start, GPL-3.0,
and ciphertext-only on every wire (the sealed event log of ADR-0001).

## Decision

**Hybrid, P2P-first. All three paths carry the identical sealed framing**
(`Hello`/`Batch`/`Ack`/`Done` today; blob frames per below) and the same
per-peer cursors, so convergence guarantees from `essencia-core` hold on
every path. A sync attempt runs only in a user-visible foreground session,
on app launch, or manually — never from a polling loop.

### 1. Direct peer-to-peer (default, on)

- Primary path: phone ⇄ desktop over one role-symmetric iroh connection
  (ADR-0002), dialed by the QR-paired `EndpointId`.
- On a LAN this must work with **zero third parties**: mDNS/direct-address
  discovery replaces the test-only `MemoryLookup` in production bindings.
  (If a discovery crate is needed, it gets its own ADR first, per rule 6.)
- **Peer authentication:** the connection's remote `EndpointId` must equal
  the `paired_devices.node_id` row for the device id claimed in `Hello`;
  unknown peers are rejected before any batch is applied. (`run_session`
  currently trusts the claim — closing this is part of M3.)

### 2. Self-hosted Essencia node (optional, user-configured)

- A future standalone binary (`essencia-node`, needs its own ADR before any
  dependency such as `axum` is added) that is a **dumb store-and-forward
  mailbox**: opaque sealed batches and BLAKE3-addressed blobs, partitioned
  by a public `vault_id`, delivered on next sync. It never holds the vault
  key, never merges, and is **non-authoritative** — devices keep their own
  append-only logs, so node data loss is healed by the next direct session.
- Auth: a node-scoped bearer secret, distinct from the vault key; the node
  stores only its hash, clients store it in platform secure storage.
  HTTPS is required for any non-loopback node URL (TLS termination may be
  the user's reverse proxy/Tailscale; the node itself binds loopback HTTP).
- Pairing payload gains `vault_id` (random routing id, public to the node).
  Nothing has shipped, so this amends `ESSA1` v1 pre-release; the protocol
  doc is updated in the same change set.
- The node is a mailbox, not a hub: with no node configured, direct sync
  is the whole system and nothing is lost, only delayed.

### 3. Internet direct via iroh relay (explicit opt-in)

- For phone-on-cellular ↔ desktop-at-home with no node: enable iroh's
  relay/discovery preset (n0's or a user-supplied/self-hosted relay URL).
  The relay sees EndpointIds and ciphertext only.
- **Off by default**, labeled honestly in UI as third-party infrastructure
  when the default relay is used. LAN mode never touches it.

### 4. Media blobs ride the same hierarchy

Voice/screenshots are headline captures, so blobs are not deferred behind
the mailbox existing: simple length-prefixed streaming frames on the P2P
connection first (BLAKE3-verified, idempotent re-send), node PUT/GET by
hash second. `iroh-blobs` remains deferred per ADR-0002 until stable.

### 5. Go/no-go gate

A real phone ↔ desktop test on a real Wi-Fi (and one NATted case) gates the
iroh binding. If iroh fails there, the fallback is a plain TCP/TLS byte
pipe behind the existing session API — framing, cursors, and engine are
transport-agnostic by design (ADR-0001), so this is a binding swap, not a
protocol fork.

## Consequences

- **Positive:** sync works out of the box on one Wi-Fi with no server and
  no third party; async delivery when the desktop is off, if the user runs
  a node; internet reachability without giving up the sealed-bytes property
  on any path; every leg is independently shippable.
- **Negative / accepted risks:** the node is one more piece of software for
  users to operate (mitigated: optional, single binary, disposable);
  relay/node operators learn timing, sizes, and device-graph metadata
  (mitigated: sealed payloads; the node is normally the user's own);
  iroh API churn and discovery quality are external risks (mitigated by
  the transport-agnostic core and the go/no-go gate above).
- **Rejected:** server-only hub (hosting required before first sync),
  P2P-only (asleep peer = no sync), default public relay (third party by
  default), hosted cloud accounts (identity + cost), Syncthing-style DB
  file sync (SQLite WAL corruption, no entity merge), a plaintext LAN
  protocol fork (privacy identity; sealed framing already works there).

## Follow-ups (not this ADR)

- Production iroh binding with LAN discovery + paired-endpoint check (M3).
- Real-device LAN/NAT test report recorded against this ADR.
- `essencia-node` spec + dependency ADR (storage layout, retention/TTL,
  endpoints, token provisioning) before implementation.
- Desktop ingress uses this same hierarchy (M4); desktop-side adoption of
  `essencia-core` and the renumbered sync migration need a desktop ADR.
