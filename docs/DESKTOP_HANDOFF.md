# DESKTOP_HANDOFF.md — asks for the Essencia Desktop team

Written by the mobile repo lead, 2026-12-10, under the coordination
protocol in `docs/PRINCIPLES.md`. The desktop repo (`essencia-desktop`) is
maintained separately; **nothing here edits it**. Each item names the
desktop touchpoint, why it matters for compatibility, and an acceptance
test. Priority order is D1 → D4 → D2 → D3 → D5…, grouped in phases.

**Desktop team verdict received 2026-12-10** (accepted items D2, D3, D5,
D6, D9, D11, D12; conditional D1/D4/D7/D8). Mobile-side resolutions:
D1 feature gates **done** (`store`/`ffi` optional; `--no-default-features`
builds a pure core with no rusqlite/UniFFI); D4 sequencing agreed and
`0008` amended pre-adoption (AI-stamp columns), with core `migrate()`
now recognizing SQLx `_sqlx_migrations` as a version floor; D7 resolved
by ADR-0005 (dual-stamp header — see below, supersedes the D7 text
here); D8 accepted with the desktop GC-quorum/unpair amendment
(ADR-0005 §5). D10 answers from desktop code — all verified mobile-side
and implemented: `created_label` local-only (recomputed on read; core
already does not sync it), task `priority` MCP-only (never persisted;
core has no such field), `capture_links` travel in the capture payload,
manual membership via `collection_ids` on the capture payload.

Mobile provides in return: `essencia-core` (domain/HLC/crypto/sync/store/
pairing/UniFFI), `essencia-transport` (framing/cursors/iroh session),
`SYNC_PROTOCOL.md`, and the convergence/compat test suites.

## Phase A — adopt the pure core (no behavior change, low risk)

### D1. Depend on `essencia-core` pure modules via `services`/`integrations`

- **Ask:** desktop ADR adopting `essencia-core` as a git dependency
  (pinned rev/tag from the mobile repo remote) and using its pure parts:
  `ids`, `hlc`, `domain`, `crypto`, `sync` (incl. `should_apply`,
  `normalize_tags`). Keep SQLx storage; keep the 5-layer graph
  (`ui`/`app` unchanged, core reached only from `services`/
  `integrations` — new ADR there should say where it sits).
- **Why:** today the same concepts exist twice (desktop
  `database::normalize_tags`, three `CaptureKind`-like enums, ad-hoc
  ordering). Any divergence is a future sync bug. Publishing is
  `publish = false` on both sides, so a pinned git dep is the pragmatic
  route until/unless the core gets its own repo.
- **Acceptance:** `cargo test` + boundary tests green; no `ui`/`app`
  imports of the crate.

### D2. Move deterministic derivations into the core

- **Ask:** relocate (or re-implement against core types in core) the
  auto-related ranker (shared-tag count, cap 3, id tie-break) and the
  smart-collection rule interpreter (`tag:`/`#`, `voice`/`audio`,
  `image`, `web`). Desktop `app` keeps calling them; mobile gets
  identical results for free.
- **Why:** related captures and smart membership are currently
  desktop-only computations over desktop-only record shapes. If the
  phone derives them differently, the two apps visibly disagree.
- **Acceptance:** shared unit fixtures (same input records → same
  related ids / membership) pass in both repos.

### D3. UUIDv7 for new local entities

- **Ask:** enable `uuid/v7` on the desktop and mint UUIDv7 for new
  local captures/tasks/events/collections going forward. (Core
  `EntityId::parse` accepts any UUID version and generation is v7, so
  existing v4 ids parse fine; seeded sample ids — `cap-…`, `evt-1`… —
  are not UUIDs and stay local-only.)
- **Why:** ids are the sync primary keys; v7's time-ordered prefix
  makes ordering agree across devices, and one minting rule avoids a
  mixed-version id space forever.
- **Acceptance:** new local entities are UUIDv7; the sync guard
  skips/logs non-UUID sample rows instead of failing silently.

## Phase B — desktop as a sync peer (dual-write + ingress)

### D4. Apply migration `0008_sync_columns.sql`; allocate numbers jointly

- **Ask:** land desktop `0005..0007` (already in the desktop tree),
  then adopt mobile's `0008_sync_columns.sql` verbatim. Future
  migrations: single shared sequence, desktop allocates numbers
  (PRINCIPLES §4). Mobile's `desktop_compat` test is the tripwire.
- **Acceptance:** fresh + upgraded desktop DBs reach `user_version = 8`
  with `sync_events`/`paired_devices`/`vault_meta` present.

### D5. Atomic dual-write in existing save transactions

- **Ask:** in `SpaceStore::save_capture` (the tx at
  `services/store.rs` — it already reconciles tags/relations/membership
  atomically) and the task/event/collection save paths, also: tick the
  persisted HLC (in `vault_meta`), seal the core-domain payload
  (ChaCha20-Poly1305 via core `crypto`), and insert into `sync_events`
  **in the same transaction**. Device id + vault key come from the
  keyring (`integrations`, beside the existing MCP token store).
- **Why:** row-without-event (or vice-versa) is silent divergence;
  mobile already enforces this via `*_logged` store methods.
- **Acceptance:** kill-mid-save test leaves neither row-only nor
  event-only state; `sync_events` count matches local mutations.

### D6. Ingress service applying peer batches

- **Ask:** new `services` ingress: open sealed batches with the vault
  key, run core `should_apply`, then upsert into SQLx **and** append
  the event in one tx, mapping core records ⇄ `CaptureRecord` etc.
  Only `source_id = "local"` rows enter/leave peer sync; `mcp:*` rows
  stay desktop-only (phone has no MCP). Keep the existing MCP
  `SyncAdapter`/`pending_changes` untouched — peer sync is a separate
  `PeerSyncService`, not a repurposing of the MCP outbox.
- **Acceptance:** hand-delivered `EventBatch` fixture converges desktop
  DB with a core rusqlite DB both ways (mirror of core `convergence.rs`).

### D7. AI enrichment ownership (no silent overwrites) — SUPERSEDED by ADR-0005

- **Resolved (ADR-0005, dual-stamp):** desktop team's counter is accepted
  in diagnosis and refined: per-group stamps (`stamp` + `ai_stamp`,
  both in the event header) implemented in `essencia-core` — no separate
  `capture_ai` entity/table needed. AI passes call
  `SyncEngine::enrich_capture` semantics (tick AI stamp only, header
  user stamp = existing). Phone user saves preserve stored AI fields.
  **Tag union-merge is dropped** (desktop team's deletion point stands):
  tags are user-group; AI tag proposals apply as user-stamped saves
  gated on an unchanged user stamp, requeue otherwise.
- **Why:** whole-record LWW otherwise lets a desktop AI pass erase a
  phone edit made while AI was thinking.
- **Acceptance:** test — phone edit lands between AI read and AI write;
  both survive.

## Compatibility fixes (domain mismatches found 2026-12-10)

### D8. Trash ≠ delete; purge must not resurrect

- **Ask:** treat desktop Trash (`deleted_at`, restore, 30-day purge) and
  sync tombstones (`deleted` + HLC stamp) as different states. Proposed
  mapping: `deleted_at` becomes a synced core field (`trashed_at`);
  restore clears it; permanent purge only after the sync tombstone is
  acked by all paired peers, and locally keeps a tombstone stub
  (id + stamp, payload/media dropped) — never hard-deletes a synced row.
- **Why:** today `permanently_delete_capture` hard-deletes; the peer's
  log would resurrect the capture on next sync.
- **Acceptance:** purge-before-peer-ack test: no resurrection; restore
  round-trips phone↔desktop.

### D9. Media references are content hashes on the wire

- **Ask:** sync `image_asset`/audio as BLAKE3 hashes, never absolute
  paths. Core `Capture.audio_path` currently would sync a desktop
  `/home/…` path verbatim to the phone — propose core adds `audio_asset`
  (mirroring `image_asset`), payloads carry hashes, each device resolves
  its local path after blob fetch/verify. Desktop media dir becomes a
  content-addressed blob store (`media/blobs/<hash>`) for synced items.
- **Status (mobile):** blob transport done (`essencia-transport::blobs` +
  gated blob phase, §6); the `audio_asset` core domain field is **not yet
  added** — payloads still carry `audio_path` verbatim, so shells must not
  treat it as transferable until D9 lands in core + migration. Tracked
  below as a pre-release core change alongside D10.
- **Acceptance:** voice memo captured on desktop plays on phone and
  vice versa; corrupt blob (hash mismatch) is rejected + surfaced.

### D10. Close the remaining field gaps in core (needs desktop migrations)

- **Ask:** via the shared sequence (desktop allocates): `created_label`
  (core store currently writes `''`), capture `links` (table or payload
  field), manual collection membership travel (payload `collection_ids`
  on capture upsert vs separate events — pick one in the desktop ADR;
  smart membership stays derived per D2). Task `priority`:
  confirm whether it persists anywhere; if MCP-only, keep it out of sync.
- **Acceptance:** field-parity table in `SYNC_PROTOCOL.md` §domain
  matches both record structs field-for-field (synced / local-only).

## Phase C — UX, backup, testing

### D11. Settings → Peer sync surface (desktop)

- **Ask:** pairing QR display + fingerprint, paired-device list,
  Sync-now, node URL/token fields, honest status via the existing
  copyable-banner patterns. Keep peer-sync status/counts separate from
  the MCP `pending_changes` UI so users never conflate the two.
- **Acceptance:** phone↔desktop pairing completes from this screen
  against the real-device gate in ADR-0003.

### D12. Backup & shared test vectors

- **Ask:** backup v2 optionally includes sealed `sync_events` export
  (restore-to-new-device bootstrap) and an encrypted vault-key recovery
  export (never plaintext inside `backup.json`). Exchange golden
  vectors: fixed-key sealed envelopes + an HLC/apply fixture set both
  repos run (desktop adds a sibling-gated test like mobile's
  `desktop_compat`, skipping cleanly when the mobile checkout is absent).
- **Acceptance:** vector suite passes on both sides; restore-from-backup
  device re-pairs and converges without the old device.

## Sequencing suggestion

A (D1–D3) → D4/D5 → D8/D9/D10 mapping decisions → D6/D7 → D11/D12.
Mobile's M1 FFI surface is sized by D8–D10 outcomes, so those three
decisions gate Android capture UI more than anything on our side.
