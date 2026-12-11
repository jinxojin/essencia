# ADR-0036: Settings tightening, one-line search previews, workspace backup

Status: Accepted (2026-12-11). Follows maintainer feedback on
ADR-0028/0034 spacing, and adds the desktop exporter's mobile twin.

## Decision

- **Search previews truncate to one line.** Hug-content (ADR-0034)
  capped at 2 lines; previews now cap at exactly 1 line, so every
  result row is title + one preview line, uniform by construction.
- **Settings spacing tightens.** Root menu rows lose their vertical
  padding and drop 64dp → 56dp minimum height, so the panel's
  uniform `md` card padding is the only inset — top/bottom panel
  spacing now matches left/right. Divider-adjacent spacers drop
  `xl` → `lg` (Appearance extra-dark, the three Local AI switches,
  back-header gap, between root groups). The three Local AI toggle
  descriptions are shortened to one breath each. Lite/Standard pack
  cards drop `lg` → `md` padding (and their button/divider spacers
  tighten), keeping the collapsed boxes small per ADR-0031.
- **Workspace backup (Settings > Storage > Backup card).** Mirrors
  the desktop exporter's experience and file layout: Primary
  "Export backup" (inert with an EXPORTING badge while running),
  a mono result panel (folder name + counts), copyable error banner.
  Rendering lives in the shared core (`backup.rs`: pure formatters
  over domain records, snapshot envelope `{version: 1, data}` —
  `backup.json`, `TASKS.md`, `COLLECTIONS.md`, `captures/<slug>.md`,
  same names/stamp format/slug rules as desktop), exposed through
  `CoreHandle.renderWorkspaceBackup()`; the shell writes the tree
  with the Storage Access Framework into a timestamped
  `essencia-backup-<yyyyMMdd-HHmmss>` folder under a user-picked
  tree (persisted grant, re-pick on revoke).

## Divergence recorded

Mobile `backup.json` records are the shared-core domain types
(sync stamps included), not the desktop service-layer records
(status enums, `created_label`, preferences, `related_ids`), so a
mobile backup is lossless and round-trips through the core types
but is **not** byte/schema-compatible with a desktop restore. Exact
cross-restore parity would need a mapping layer in the core; until
then this is a mobile backup in the desktop layout, honestly
labeled by its own types.
