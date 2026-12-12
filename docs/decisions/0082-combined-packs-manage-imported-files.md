# ADR-0082: Lite + Standard combined into one pack box; imported files behind a manage toggle

Status: accepted (2026-12-12)

## Context

Settings > Local AI carried one collapsible card per builtin pack
(ADR-0031), each with its own header, chevron, and full-width
action, and the Custom models card always listed every imported
file inline. The maintainer asked for the two packs in **one box**:
two pack buttons side by side, a single dropdown icon, and the
models shown in two columns — plus a "manage imported files"
affordance inside the Custom models box listing the imported
models.

## Decision

1. **One pack box.** Lite and Standard share a single
   `EssenciaCard` (tight `md` padding, ADR-0036) headed "Model
   packs" with **one** 48dp chevron (role Button; "Show/Hide models
   in Lite and Standard packs"). Packs start collapsed behind it,
   as before.
2. **Side-by-side pack actions.** Below the header, one `Row`
   (spacing `md`) with a `weight(1f)` button per pack. The pack
   name rides in the label because each button owns only half the
   row: `Use Lite` / `Use Standard` (Primary) when inactive,
   `Lite selected` / `Standard selected` (Secondary, disabled,
   greyed) when active — replacing the full-width "Use this pack"
   / "Selected pack" labels (ADR-0031/0032). Behaviour is unchanged:
   selecting still auto-downloads missing ingredients (ADR-0032)
   and now expands the combined box to show progress.
3. **Two-column ingredient lists as aligned grid rows.** Expanded,
   the box shows both packs' models in two `weight(1f)` columns
   (Lite left, Standard right) but composed as shared row-groups
   per model slot (both packs share the text/vision/speech task
   order): a header row (pack name + total size, mono), then per
   slot a name row (≤4 lines), two meta rows (`TASK · size`, then
   the license label; mono captions), and ONE action row — so the
   Download/Delete buttons line up across the columns instead of
   staggering with each column's text height. Actions are the same
   as before (Download / DOWNLOADING badge + real progress +
   Cancel download / Delete), full-column-width; there is **no
   "Installed" label** — presence of the Delete button is the
   installed signal. Per-model Download stays the retry path.
4. **Existence is probed, then snapshotted.** Installed state for
   the grid comes from a disk-probe snapshot (`installedIds`:
   file present at catalog size) that is re-probed at every
   existence check point — engine-check completion, download
   completion, per-model delete, pack selection, and expanding the
   box — so a file removed outside the app flips its button back
   to Download at the next check instead of lingering as Delete.
   Action-time decisions (the auto-download missing list) still
   probe the filesystem live at click time.
5. **"Manage imported files" toggle.** Inside the Custom models
   card, below Import/New preset, a divider and a toggle row
   ("Manage imported files" + mono imported-file count + the same
   48dp rotating chevron, collapsed by default) gate the existing
   imported-file list: per file, display name, `KIND · size` mono
   meta, the ADR-0081 used-by line, and Delete (with the
   referenced-file confirm unchanged). Empty state ("No custom
   models imported yet.") shows only when expanded.

## Consequences

- One combined `packsExpanded` flag replaces the per-pack expanded
  set; `usePack` expands the combined box while downloading.
- The grid reads an `installedIds` probe snapshot (decision 4)
  rather than stat-ing the filesystem mid-composition; the probe
  is six `stat` calls and runs only at check points (§4).
- The mobile-ui skill's models pattern (one card per pack, never
  side-by-side) is superseded by this ADR — buttons are halves by
  explicit maintainer request, with pack names in the labels and
  every action stacked full-column-width in the expanded area.
- No registry, catalog, or download behaviour changes.
