# ADR-0083: Local AI spacing density — divider groups tighten to sm, page cards to md

Status: accepted (2026-12-12)

## Context

Settings > Local AI (the switches card plus the embedded models
content, ADR-0029) sat on the airy detail-card rhythm: cards padded
at `lg` (24dp), inter-card gaps at `lg`, and divider-separated
groups at `lg`+hairline+`lg` (49dp) — `xl`+hairline+`xl` (65dp) for
imported custom files. Even after ADR-0036's pack-box tightening
and ADR-0082's combined box, the maintainer found the
divider-separated elements still taking too much vertical space
and asked for the spacing reduced across the page, with the
design docs updated to match.

## Decision

1. **A Local-AI density rhythm, page-wide** (ModelsContent +
   SettingsLocalAiPage; modal sheets unchanged):
   - Card padding: `lg` → **`md`** (16dp) — Engine check, Active
     models, Custom models, and the Local AI switches card join
     the preset/pack cards already at `md`.
   - Inter-card gaps: `lg` → **`md`**.
   - Divider-separated groups (switch sections, Active-model
     rows, preset slots/actions, pack grid slots, imported-file
     rows, the "Manage imported files" toggle): **`sm` (8dp) +
     hairline + `sm`** — 17dp total, replacing 33dp (`md` groups),
     49dp (`lg` groups), and 65dp (`xl` groups).
   - Header→action and meta→control gaps: `md` → **`smd`** (12dp);
     control→primary-button gaps: `lg` → `md`; bench sub-panel
     padding `md` → `smd`.
   - Switch sections (shared `SettingsSwitchSection`, so Local AI,
     Capture, and Appearance together): title and description now
     stack in one column with **no spacer between them** (font
     padding only), and the switch centres vertically against the
     combined title+description block instead of the title line
     alone — the description therefore wraps within the text
     column rather than running full-width under the switch.
   - Result: no `lg`/`xl` vertical spacing remains anywhere on
     the page.
2. **Global tokens unchanged.** `EssenciaSpacing` itself is not
   rescaled — the dock/composer geometry measured against it
   (ADR-0015/0046/0047) and every other screen keep their current
   rhythm. This ADR defines the tighter rhythm as a named
   page-level system (documented in DESIGN_SYSTEM §5 and the
   mobile-ui skill) so other dense pages can adopt it explicitly
   later.
3. **Touch targets unaffected.** All spacers changed are
   non-interactive gaps; 48dp button/chevron targets and their
   separations remain ≥48dp with ≥8dp between adjacent targets.

## Consequences

- The Local AI page scrolls noticeably less; divider groups read
  as one tight cluster rather than airy stacks.
- `docs/DESIGN_SYSTEM.md` §5 and the mobile-ui skill's models
  pattern record the rhythm; `docs/COMPONENTS.md` untouched
  (primitives unchanged).
- Reversible per-page: restoring air means raising the named
  roles back a step, no token migration.
