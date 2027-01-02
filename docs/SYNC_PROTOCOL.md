# SYNC_PROTOCOL.md — v1 (implemented in `essencia-core` M0)

Status: frozen for M0. Anything that changes here changes a wire format; bump
the version, not the fields.

## 1. Identity

| Value | Size | Wire form | Where it lives |
|---|---|---|---|
| Device id | 8 random bytes | 16 lowercase hex chars | `vault_meta.device_id` |
| X25519 device key | 32 bytes | url-safe unpadded base64 | platform secure storage |
| Vault key | 32 random bytes | url-safe unpadded base64 | platform secure storage + QR |
| Entity id | UUIDv7 | canonical UUID text | primary keys |
| Content hash | BLAKE3 | 64 hex chars | `image_asset`, media blobs |

Device ids are random, not derived from the key, so a key rotation does not
renumber rows.

## 2. Pairing (one QR scan)

Payloads emitted today are `ESSA2:` + url-safe unpadded base64 of the compact binary layout in `essencia-core::pairing` (ADR-0091). The original format below is retained decode-only:

```json
{
  "v": 1,
  "label": "Pixel 8",
  "device_id": "9f2c4a1b7d0e5368",
  "x25519_public": "…32 bytes b64…",
  "vault_key": "…32 bytes b64…",
  "node_id": "…iroh EndpointId or null…",
  "server_url": "https://essencia.home.arpa or null",
  "created_at": 1799999999
}
```

The QR is the trust channel: it carries the vault key out of band, so no
key-exchange round trip and no certificate authority are needed.

Both screens display a **fingerprint** = first 8 hex chars of
`BLAKE3("essencia/pairing/v1" ‖ device_id ‖ vault_key ‖ x25519_public)`,
rendered `abcd-ef01`. The user compares them before accepting. A substituted
payload yields a different fingerprint.

Resulting state on the scanning device: vault key stored in secure storage,
peer row in `paired_devices`, `HlcClock` accepts the peer's stamps.

## 3. Event log

One row per local mutation, append-only, never updated:

```
sync_events(seq PK, event_id UNIQUE, entity_kind, entity_id, op, hlc,
            device_id, payload_json, created_at)
```

`payload_json` is a `SealedEnvelope`:

```json
{ "v": 1, "nonce": "…12 bytes b64…", "ciphertext": "…b64…" }
```

* Cipher: ChaCha20-Poly1305, key = vault key.
* AAD: `"essencia/v1/{device_id}/{event_id}"` — binds ciphertext to one author
  and one event, so a peer cannot replay a valid blob under a different id.
* Plaintext: the serialized domain record (compact JSON in v1; a binary codec is
  a v2 concern).

Entity kinds: `capture`, `task`, `event`, `collection`, `sync_prefs`, `speaker_profile`.
Ops: `upsert`, `delete` (tombstone; the record still carries `deleted=true`).
Tags travel inside the capture record, so a tag edit is a capture upsert.
To keep `0008_sync_columns.sql`'s `CHECK` constraint unchanged,
`speaker_profile` rows are stored in `sync_events` as
`("collection", "speaker_profile:<id>")` via the shared
`encode_log_kind_and_id` and `decode_log_kind_and_id` helpers (ADR-0114).

## 4. Ordering and conflicts

Every record carries `SyncStamp { hlc, device, deleted }`.

* `Hlc` = `(wall_ms: u64, counter: u32)`, encoded as `%016x%08x` so text order
  equals numeric order.
* Local emit: `max(now, last)`, counter++ on equal or backwards wall clock.
* On receive: `clock.observe(remote)` guarantees the next local event sorts
  after everything observed, even with a skewed peer clock — within the
  drift bound below.
* Drift bound (receiver-side validation, no wire change): a header stamp
  (`hlc`, or a capture's `ai_hlc`) more than
  `MAX_REMOTE_HLC_DRIFT_MS` (24 h) ahead of the receiver's wall clock is
  rejected as `invalid sync event: hlc too far in future` before the
  payload is opened, the event is logged, or the clock observes it.
  Exactly at the bound is accepted. A device whose clock is further
  ahead must correct it; its events apply on re-delivery once the
  clocks agree within the bound. Both shells must enforce the same
  bound or they diverge on a skewed peer.
* Conflict rule: **last writer wins** on `(hlc, device_id)`; ties break on the
  lexicographically greater device id so both peers reach the same verdict with
  no extra round trip.
* Deletes are tombstones. They never disappear from the log, and a newer edit
  after a delete resurrects the row by design (LWW on the whole record).

`should_apply(local, incoming)` in `sync.rs` is the single implementation of
this rule; the desktop must call the same function rather than re-deriving it.

Captures carry a second, independent stamp for the AI field group
(ADR-0005): the event header's `ai_hlc`/`ai_device` govern `summary`,
`transcript`, `image_caption`, `ai_status`, `ai_discarded_image`, and
`tape_segments` (ADR-0114);
all other capture fields (including `tags`, `links`, `collection_ids`,
`trashed_at`, `audio_asset`) follow the user stamp. `tape_segments`
uses `#[serde(default, skip_serializing_if = "Option::is_none")]`: legacy
`None` preserves existing local turns, while `Some(vec![])` clears turns
explicitly on re-transcribe. `audio_path` is a
device-local locator stripped from sealed payloads (peers fetch the
blob by `audio_asset` and resolve their own path). A header with `ai_hlc = 0` means
never-enriched (legacy stamp). Enrichment-only events carry the existing
user stamp in `hlc`, so they never disturb user fields. Field parity
with desktop (2026-12-10): `created_label` and task `priority` are
local-only and never synced; manual collection membership travels as
`collection_ids` in the capture payload; smart membership is derived
per device, never synced.

`speaker_profile` rows follow LWW on `(hlc, device_id)`. Only one active
profile holds the `is_self` slot: concurrent offline self-enrollments
resolve via `incoming_wins_self_slot`, comparing `(hlc, device_id, id)`
so both peers converge identically regardless of delivery order. Deleted
`speaker_profile` tombstones clear `embedding_b64 = ""` and
`is_self = false` before sealing and force `embedding_blob = X''` and
`is_self = 0` on receipt. If a `capture` arrives before a referenced
`speaker_profiles` row, `speaker_profile_id` falls back to `NULL` while
preserving `speaker_label`, `cluster_id`, `start_ms`, `end_ms`, and `text`.

## 5. Batches and cursors

```
EventBatch { from: device_id, events: [SyncEvent] }   // ascending HLC
```

* Sender page: `events_since_except(after_seq, exclude=peer, limit=256)` —
  events the peer authored are never paged back (its log already has them).
* Receiver ACKs the highest event id of the batch, including events that
  failed to decode: failed events are never logged and re-delivery would fail
  forever, so ACKing past them prevents a poison-pill stall; the caller shows
  `BatchOutcome::failed` to the user instead. This covers every per-event
  validation failure — wrong vault, header/payload id mismatch, malformed
  ids, and an HLC beyond the drift bound: the rest of the batch still
  applies, the failed event's stamp is never observed, and only store
  failures abort a batch.
* Resume cursor is per peer, stored in `vault_meta` as `sync.cursor.<device>`,
  and only ever moves forward.

### Engine contract (`src/engine.rs`)

`SyncEngine::apply` is a pure function of (event, local stamp, store) and runs
in this order, which is what makes hand-delivered batches a valid test:

1. unknown `event_id` only — a known id returns `Duplicate` before anything else;
2. validate the header — canonical ids, the sync-prefs singleton target, and
   the 24 h drift bound on `hlc`/`ai_hlc`; a failure writes nothing and does
   not advance the clock;
3. open the payload and validate it (header/payload id match, stamp device
   ids, capture blob hashes) — for **every** entity kind, stale events
   included, so a tampered or wrong-vault event is never logged under an
   `event_id` the genuine event still needs;
4. compare `(hlc, device)` against the local row; stale but authentic
   events are still logged;
5. write the record with the **header** stamp, discarding any stamp the payload
   claims for itself;
6. observe the remote HLC and persist the clock to `vault_meta.hlc.last`
   in the same transaction as the row and log writes.

Local writes go through `save_capture` / `delete_capture` / `save_task` /
`save_space_event` / `save_collection` / `save_speaker_profile` /
`rename_speaker_profile` / `delete_speaker_profile` /
`remember_speaker_voice` / `replace_tape_segments_synced` /
`rename_tape_speaker` / `merge_tape_speakers`, which tick the clock,
write the row, and append the log entry in one step — a UI can never
write a row without an event.

## 6. Transports (M2) — ADR-0003 hierarchy

All transports are byte pipes with the same contract: deliver
`EventBatch` JSON frames, at-least-once, in order per sender; the log dedupes.
Attempts run only in user-visible sessions (no polling/push). In order:

1. **Direct P2P on LAN — `iroh` (default, zero third parties).** mDNS
   discovery via `bind_endpoint_lan` (`_essencia-sync._tcp.local.`, TXT =
   device/node/addrs only, ADR-0004), node id exchanged at pairing, and
   the connection's remote `EndpointId` authenticated against
   `paired_devices` before applying. Same-host discovery is tested, and the
   real phone↔desktop LAN gate passed on 2026-12-13 (see `TASKS.md` §M3).
2. **Internet direct via iroh relay — explicit opt-in only** (n0 or a
   user/self-hosted relay URL). Blobs are addressed by BLAKE3 and verified
   after transfer, so a relay can withhold but never corrupt. `iroh-blobs`
   is deferred (ADR-0002); the framed blob phase below ships first.
   Implemented in `essencia-transport::blobs`: `BlobWant` exchange, then
   `BlobBegin`/`BlobChunk` (64 KiB, base64) /`BlobEnd` per blob, one blob
   in flight per direction with `BlobAck` gating, `BlobPhaseDone` before
   `Done`. Hash/size mismatches and >256 MiB blobs are discarded and
   ACKed `ok=false`; wanted hashes the peer never offers fail visibly in
   session stats instead of hanging the session.
3. **Self-hosted `essencia-node` mailbox (not built).** A minimal daemon
   that stores opaque event batches and blobs per `vault_id`, authenticated
   with a **node-scoped** bearer secret (node stores only its hash; clients
   keep it in secure storage — supersedes the earlier "vault-derived token"
   wording). The node never has the vault key, never merges, and is
   non-authoritative: devices keep their own logs and heal any node loss
   on the next direct session. HTTPS required for non-loopback URLs.
4. **Inbox semantics.** Desktop asleep → phone pushes batches to the node
   (or holds them); desktop drains on next launch. No push notifications,
   no FCM, no Google dependency. Pairing gains a public `vault_id` routing
   id pre-release (ADR-0003 follow-up; not yet in the pairing payload).

## 7. Media

Large payloads (audio WAV, screenshots) are **not** inlined in events:

1. Hash the file: `blake3`.
2. Upload as a content-addressed blob (`iroh-blobs` or node HTTP PUT).
3. Emit the capture event referencing `image_asset = <hash>` / `audio_asset = <hash>`
   last-writer-wins metadata only.
4. Receiver fetches by hash, verifies, then rewrites the local path.

Deleting a capture never deletes a blob still referenced by another capture;
garbage collection is a periodic, user-visible "reclaim space" action.
