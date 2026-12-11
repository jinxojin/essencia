# ADR-0029: Models embedded in Local AI; equal theme pills; brain glyph

Status: Accepted (2026-12-11). Follows the Settings overhaul
(ADR-0028); amends ADR-0013/0014's "Models as a scaffold sub-screen".

## Decision

- **Theme-mode pills are equal thirds.** System / Light / Dark now
  carry `Modifier.weight(1f)` inside `EssenciaPillRow` (whose content
  lambda is now `RowScope`-typed so weighting is available), filling
  the card width evenly instead of sizing to their labels.
- **Local AI's root glyph is a brain.** `ic_brain` (top-down lobed
  brain with center groove + squiggle cutouts, system-tinted fill)
  replaces the sparkle in the Settings icon tile; `ic_local_ai` is
  deleted.
- **The standalone Models screen is extracted into Settings >
  Local AI.** `ModelsScreen(onBack, …)` and the scaffold's
  `showModels` route are gone; `ModelsContent(transport)` (the same
  download/import/bench logic, minus its own scroll/back/title
  chrome) is embedded at the end of the Local AI detail page, after
  the automatic-processing card. `SettingsScreen` therefore takes the
  `transport` handle directly (deriving ready state) instead of
  `transportReady` + `onOpenModels`. The duplicate engine-check card
  that lived in Settings is removed — the embedded content owns the
  one engine check (with its runner button).
- **Embedded models UI cleaned into the Settings card language:**
  engine-check card (title, description, mono bench readout panel,
  full-width Run button); an "Active models" card (Text/Speech/Vision
  label left, resolved selection tabular-mono flush right, hairlines
  between — replacing the cryptic `TEXT → id` mono lines); one card
  per pack (title + total size, description, full-width stacked
  Use-this-pack / Download-missing actions — side-by-side halves made
  "Download missing" wrap at half card width, device-verified — then
  per-model rows inside the card separated by hairlines instead of a
  card per model: name, mono task·size·license meta, and
  Download / downloading-with-real-progress / Installed + Delete
  `Destructive`); and a Custom models card (full-width Import,
  custom rows with wrapping Use-for-* `Ghost` actions).

Device-verified: equal theme pills, brain tile in both root panels,
Local AI scrolling auto-process → engine check (bench readout +
enabled runner) → active models → Lite/Standard pack cards →
custom models, with no label wraps.
