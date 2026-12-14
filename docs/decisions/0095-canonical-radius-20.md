# ADR-0095: Canonical radius overwritten to 20 — ADR-0094 divergence closed

Status: accepted (2026-12-14)

## Context

ADR-0094 made cards 20dp on mobile only, via a mobile-only
`EssenciaRadius.card` token, because desktop `TOKENS.toml`
capped surfaces at `medium = 8`. The maintainer liked the new
look and directed overwriting the **system tokens** to match
the new aesthetics on both platforms, ending the divergence
the same day it was recorded.

## Decision

- Desktop canonical: `design/TOKENS.toml` `[radius] medium`
  8 → 20 (comments updated); mirrored in
  `src/ui/theme/mod.rs` (`radius::MEDIUM = 20.0`, spec test
  updated) per desktop AGENTS.md rule 5. Desktop panels/cards
  and every other `MEDIUM` surface round to 20px. Desktop
  `docs/COMPONENTS.md` updated (`medium`=20).
- Mobile: `EssenciaRadius.medium` 8.dp → 20.dp; the temporary
  `card` token is deleted and `EssenciaCard`/the processing
  orbit use `medium` again. Tiles, back-header tile, banners,
  and sheet top corners now also follow the canonical 20.dp —
  that is the overwrite working as intended, not drift.
- ADR-0094 §2 (radius divergence) is superseded by this ADR;
  ADR-0094 §1 (yellow composer bar) stands. `DESIGN_SYNC.md`
  tokens row returns to **Same** (canonical 20 both sides);
  the composer row stays Different form (platform anatomy).

## Consequences

- One radius scale again, parity test green on both repos'
  terms (mobile test compares against the updated TOML).
- Desktop visual change is real and immediate for every
  `MEDIUM` surface (panels, cards, inputs styled at medium):
  the desktop agent should smoke-check widget heights where a
  20px radius meets short controls.
- Desktop edits are uncommitted in the desktop tree at ADR
  time (maintainer-directed overwrite, desktop-side commit
  left to its owner flow).
