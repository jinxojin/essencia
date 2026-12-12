# ADR-0075: Backup import (merge) + Trash retention & empty-trash

Status: Accepted (2026-12-12). Completes ADR-0036's backup pair
(export shipped; import now lands) and the Trash lifecycle noted
open in TASKS.md (30-day auto-purge).

## Context

- Export exists (ADR-0036): SAF folder with `backup.json`
  (versioned `{version: 1, data}` snapshot of shared-core domain
  types), Markdown views, no media blobs.
- Trash had restore + per-item delete-forever, but no bulk emptying
  and no expiry: trashed captures persisted until acted on.

## Decision

### Import backup (merge)

- Settings > Storage > Backup gains **Import backup**: SAF document
  picker reads a `backup.json`; the core parses the v1 envelope
  (other versions rejected whole) and merges every record through
  the existing peer-apply path (`SyncEngine::import_backup` seals
  each record with its own stamps and calls `apply`), so import
  obeys exactly the convergence rules: header stamps authority,
  dual-group capture merge, dedupe, stale-is-logged.
- **Merge, never replace:** rows absent from the backup are
  untouched; a local row newer than its backup copy wins;
  re-importing the same file is a no-op. Applied-counts result is
  reported in the card (stale/duplicate records excluded).
- Media caveat (inherent to the format): backups carry hashes, not
  blobs. Restored captures keep all text/tasks/tags; image/audio
  resolve only if the blob exists locally (same-device restore).
  The capture wire form also strips `audio_path` (sync privacy),
  so imported voice memos rely on `audio_asset` blobs.

### Trash: 30-day retention + Empty trash

- `purge_expired_trash(now_local)` (core FFI): trashed captures
  whose `trashed_at` is over 30 days before the given floating-local
  `now` are tombstone-deleted through the engine (logged for sync,
  so the purge converges to peers). Runs at workspace open (before
  the trash count is read) and again when Trash opens (before its
  list loads) — foreground, no background service or alarm.
- `empty_trash()` (core FFI): tombstone-deletes every trashed
  capture. Trash screen gains an **Empty trash** button (only when
  non-empty) behind a confirm sheet stating the count; per-item
  Delete forever is unchanged.

## Consequences

- Import onto a *different* vault works: records are sealed with
  the local vault at import time; their stamps (device + HLC) are
  preserved, so later sync conflict resolution sees true authorship.
- A backup cannot resurrect a locally-newer deletion or edit —
  merge authority is stamps, not file recency.
- Expired-trash purges are ordinary tombstone deletes: peers
  converge, and a peer still holding the capture in Trash will
  converge to deleted on next sync (trash is a USER-group field,
  so the delete stamp wins).
