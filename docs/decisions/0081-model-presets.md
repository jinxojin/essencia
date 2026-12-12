# ADR-0081: Named model presets replace loose per-task overrides

Status: accepted (2026-12-12)

## Context

Custom models were applied through three loose per-task override
keys set by per-file "Use for text/speech/vision" buttons. There
was no named, reusable combination; `resolvedModelPath` ignored
catalog-id overrides (only `custom:` refs were honoured, anything
else fell through to the selected pack); a missing override file
silently disabled the task; the vision slot accepted any GGUF
although the projector must match the text model; and the bench
result (threads/backend) was global, so switching models silently
reused another model's calibration.

Maintainer decisions (2026-12-12): missing slot files show a
"(missing)" label with strict no-substitution resolution; new
presets seed from **empty slots**; bench runs **automatically**
when a configuration without one becomes active (manual run stays
available in the engine-check card).

## Decision

1. **Preset = file picks only.** `ModelPreset(id, name, textRef,
   speechRef, visionRef)`; refs are `custom:<fileName>`, a catalog
   model id, or null ("Not set"). Prompts/pipeline are identical
   for every model — presets store no prompt or sampling config.
2. **One active-config pointer** in `ModelRegistry`:
   `pack:<id>` (builtin Lite/Standard) or `preset:<id>`. Pack
   selection and preset activation both write it; deleting the
   active preset falls back to `pack:<lastPackId>`. Resolution is
   uniform: preset slots resolve through the same custom/catalog
   file checks as pack slots (catalog overrides now honoured).
3. **Migration (one-time, in registry init):** if any legacy
   per-task override exists, synthesize preset **"My models"**
   (slot = override ?: selected pack's model) and activate it;
   copy legacy bench values onto that config's per-config keys;
   then delete the override and legacy bench keys. Without
   overrides, active = `pack:<selectedPackId>` and legacy bench
   copies onto that pack's keys.
4. **Strict missing semantics:** a configured slot whose file is
   absent resolves `null` (deterministic fallback downstream) and
   renders as `"<name> (missing)"` in Active models and preset
   slot rows. No silent substitution with another model.
5. **Per-config bench + auto-run:** `benchSummary`/`benchBackend`/
   `benchThreads` are keyed by active config. Activating a config
   with no bench runs the engine check automatically
   (`maybeAutoBench` in ModelsContent — on pack activation when
   installed, on pack-download completion, on preset activation,
   and after changing the active preset's text slot, which first
   clears the stale bench). The manual Run button remains.
6. **UI (Settings > Local AI):** preset cards mirror pack cards
   (collapsed, chevron, total size, full-width "Use this preset" /
   disabled "Active preset"). Expanded: three slot rows with
   **Change** opening a picker sheet (Not set + installed
   candidates: customs by kind-support, catalog models present on
   disk; vision list notes the projector must match the text
   model), plus Rename/Delete. **New preset** starts with all
   slots empty. Names are sanitized, blank rejected, duplicates
   (case-insensitive) rejected inline. The per-file "Use for …"
   buttons are removed; custom rows show a mono used-by line.
7. **Deletion:** deleting a preset confirms ("models stay
   imported"). Deleting a custom model referenced by presets
   confirms listing the affected preset/slot pairs; on confirm
   the file is deleted and those slots clear to "Not set"
   (registry-level, also covering non-UI references).

## Consequences

- One coherent way to apply custom models: import files → build
  named presets from installed files → activate. Builtin packs
  remain the download path; preset pickers list installed files
  only (no downloading into a slot in this version).
- Smart caller behaviours preserved: CaptureProcessor and the
  engine bridges only read `resolvedModelPath`/`benchThreads`,
  whose signatures are unchanged (now config-aware underneath).
- JVM tests pin preset serialization, migration synthesis, name
  validation/sanitization, and slot ref updates.
- Known limits: no per-slot download, no custom-model rename, no
  preset duplication/import-export; vision/text pairing mismatch
  is surfaced by copy + the engine check, not prevented.
