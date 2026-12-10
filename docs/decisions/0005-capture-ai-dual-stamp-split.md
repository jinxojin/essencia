# ADR-0005: Capture dual-stamp split — user group vs AI group

- **Status:** Accepted
- **Date:** 2026-12-10
- **Scope:** `essencia-core` capture sync semantics. Responds to the
  desktop team's D7 counter-proposal (see `docs/DESKTOP_HANDOFF.md`):
  accepted in diagnosis, refined in mechanism.

## Context

Whole-record LWW lets a desktop AI pass overwrite a concurrent phone
edit: the AI writes the whole `Capture` record with a newer stamp,
carrying stale user fields read before the phone's edit landed.
The desktop team proposed either a separate `capture_ai` entity kind
or a separate `ai_stamp`, and correctly rejected naive tag
union-merge (a removed tag would be resurrected by every union).

## Decision

**Dual stamps on one record, dual-stamp event header** (the
`ai_stamp` variant of the desktop proposal, refined):

1. `Capture` carries `stamp` (user group) and `ai_stamp` (AI group,
   `AiStamp{hlc, device}`, legacy = (0, legacy device) when never
   enriched). `SyncEvent` headers for captures carry both:
   `hlc`/`device_id` for the user group and `ai_hlc`/`ai_device`
   for the AI group. Headers are authoritative for both stamps,
   exactly as `hlc` already was for the single stamp.
2. **Field groups.** USER: source/kind/title/body/created/media refs/
   tags/`links`/collection membership/`trashed_at`/tombstone. AI:
   `summary`, `transcript`, `image_caption`, `ai_status`,
   `ai_discarded_image`. Each group applies iff its stamp
   wins `(hlc, device)`; the merged row keeps each group's winner.
   (`audio_path` is in neither group: device-local locator, stripped
   from sealed payloads; `audio_asset` — the BLAKE3 blob hash — is a
   user-group media ref.)
   *Correction 2026-12-10 (desktop handoff): `links` moved AI → USER.
   Users paste URLs in Quick Capture and share via `ACTION_SEND`
   without AI running; AI-group links could be overwritten/dropped
   by enrichment. `SyncEngine::enrich_capture` ignores `links`.
3. **Writers.** `SyncEngine::save_capture` (user save) preserves the
   stored AI fields+stamp when the incoming copy's AI stamp is not
   newer. `SyncEngine::enrich_capture` (desktop AI) ticks only the
   AI stamp and logs a `capture_ai_upsert` event whose header user
   stamp is the capture's existing one — receivers therefore keep
   their user fields even if edited after the AI read.
4. **Tags are USER group.** AI tag proposals are applied by the
   desktop AI service as a user-stamped save gated on the user stamp
   being unchanged since the AI read (requeue otherwise, per the
   original D7). No union-merge anywhere: deletions must stick.
5. **Trash (D8 as amended by desktop):** `trashed_at` is a synced
   user-group field (desktop `deleted_at` verbatim); restore clears
   it. Permanent purge hard-deletes nothing synced: after the
   tombstone is acked by all paired devices it degrades to a stub
   (id + stamps, payload dropped). **Unpair rule:** removing a
   `paired_devices` row (user-initiated unpair) removes that device
   from the GC quorum, so a lost/wiped phone cannot deadlock pruning.

## Consequences

- Concurrent user edit + AI enrichment converge with **both** effects
  kept, in either delivery order (engine test:
  `user_and_ai_edits_both_survive_sync_in_either_order`).
- No new entity kind, table, or orphan-apply problem: AI events
  reference the same capture row; group stamps live on the row
  (`ai_hlc`/`ai_origin_device` in migration `0008`, amended
  pre-adoption per the D4 sequencing agreement).
- Costs: capture events grow two optional header fields (serde
  defaults keep legacy events decodable); every capture writer must
  respect group discipline (enforced in `SyncEngine`, the only
  write path); legacy (0, author) AI stamps are normalized to the
  reserved legacy stamp so never-enriched copies compare equal.
- **Rejected:** `capture_ai` entity kind + side table (orphan AI
  events for not-yet-arrived captures, second apply path, join at
  read); tag union-merge (breaks deletion — desktop team's point);
  whole-record LWW + requeue only (still loses the AI pass's work
  whenever stamps interleave unfavorably).

## Desktop follow-ups

- D5 dual-write: set `ai_stamp` from the enriching device's HLC
  clock via `enrich_capture` semantics (desktop AI service), and
  gate AI tag proposals on unchanged user stamp (HANDOFF D7).
- D8 purge: replace hard delete for synced captures with
  tombstone-stub pruning under the quorum + unpair rule above.
