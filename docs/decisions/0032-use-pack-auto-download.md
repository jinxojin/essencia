# ADR-0032: "Use this pack" selects and auto-downloads; no Download missing

Status: Accepted (2026-12-11). Amends ADR-0031 (collapsible packs).

## Decision

- **Pack descriptions removed.** The Lite/Standard description lines
  ("Same models as Essencia Desktop's Lite preset…") are gone from the
  cards, and `ModelPack.description` is dropped from the catalog — the
  header (name + total size + chevron) and buttons are enough.
- **"Download missing" removed.** Selecting a pack and fetching its
  models were two full-width buttons doing one job between them.
- **"Use this pack" is now the pack's single primary action**
  (full-width `Primary`): it selects the pack and automatically
  downloads, sequentially in one foreground queue, every ingredient
  model the app does not already detect as installed (existing
  file+size detection; checksum verification per file unchanged).
  The pack auto-expands so progress shows in place; the free-space
  guard runs before each file and a failure/cancel stops the rest of
  the queue. Fully installed packs just select, silently.
- The selected pack keeps its greyed-out disabled full-width
  "Selected pack" button in the same slot (ADR-0031). Recovering a
  deleted/failed model on an already-selected pack stays with the
  per-model Download buttons in the expanded ingredient list.

Device-verified: collapsed cards without description or Download
missing, Primary "Use this pack" on the unselected pack, disabled
"Selected pack" on the selected one.
