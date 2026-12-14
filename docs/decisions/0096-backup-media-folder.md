# ADR-0096: Backup media folder — text-only export was not restorable

Status: accepted (2026-12-14)

## Context

The workspace backup (ADR-0036) exported `backup.json` plus
Markdown files only. `backup.json` carried the media *hashes*
(`image_asset`/`audio_asset`) and the device-local `audio_path`,
but no bytes: importing that backup on a fresh install restored
records whose images were blank tiles and whose voice memos were
unplayable (only transcripts/captions survived). P2P sync could
heal it from a paired peer, but a backup exists precisely for
when no peer does — and the Storage copy ("export every capture",
"lossless backup.json") claimed more than the format delivered.
The desktop exporter has the same records-only shape.

## Decision

- **Include-media switch, default on** (Settings > Storage >
  Backup). On = complete, restorable backup; off = today's
  quick text-only snapshot. The switch shows the honest cost:
  distinct referenced file count, total bytes, and how many
  referenced blobs are missing on this device.
- **Format is additive, schema unchanged:** `backup.json` stays
  v1 and byte-compatible; media files ride in a sidecar `media/`
  folder named by their BLAKE3 hash — the same names they carry
  in the blob store, so import is copy-and-verify. Base64-in-JSON
  was rejected (bloat, breaks the inspectable/hand-editable
  JSON, impractical for long voice recordings).
- **Scope:** every distinct valid hash referenced by active
  *and* trashed captures (their records travel too). Shared
  blobs are copied once. Voice memos that only have a local
  `audio_path` are first ingested into the blob store
  (`backfill_audio_blobs`), so their bytes can travel.
  Referenced-but-missing files are counted in the export
  outcome, never silently skipped.
- **Import is folder-based:** the SAF tree grant is what makes
  sibling `media/` files reachable (a single-file pick of
  `backup.json` cannot read them). Import merges records through
  the existing ADR-0075 path, then admits each `media/` file
  only after the core's streaming BLAKE3 file hash matches its
  name; failures/skips/already-present are tallied in the
  result. Folders without `media/` import records-only exactly
  as before (the result line says so).

## Parity note

Mobile-ahead divergence, recorded in `DESIGN_SYNC.md`: the
desktop exporter remains records-only, so a desktop backup
folder imported on mobile restores records without media (true
today and unchanged), and a mobile media backup read by desktop
tooling simply has an extra folder it does not know. No schema
or wire change; desktop adopting the same `media/` sidecar
later is a desktop-side decision.

## Consequences

- A mobile backup is now independently restorable: fresh
  install + folder import brings back pictures and playable
  voice memos, verified by content hash before admission.
- Export size becomes user-visible before the fact (switch
  summary); large libraries copy real bytes through SAF, which
  the existing EXPORTING busy state covers.
- Import UX changes from file pick to folder pick; users must
  pick the backup *folder* (the timestamped `essencia-backup-*`
  folder), and the error for a folder without `backup.json`
  says so plainly.
