# ADR-0087: Living mobile↔desktop design-sync register

Status: accepted (2026-12-13)

## Context

Parity decisions were being made ad hoc inside feature ADRs
(events discarded ADR-0070, related captures cut ADR-0086 note,
extra instructions appended ADR-0084, no in-app capture
ADR-0017), with no single place answering "must this match
desktop, may it differ, or is it platform-only?". `PRINCIPLES.md`
§8 covers tokens and the coordination protocol covers *changing*
desktop, but neither records the standing parity state — so the
same questions got re-litigated per feature and drift risked
passing for design.

## Decision

1. **`docs/DESIGN_SYNC.md` is the living parity register**: six
   sync rules, a pre-feature decision checklist, and a per-area
   table classifying each area as **Same**, **Different form**,
   **Open gap**, **Deliberate divergence** (ADR-backed), or
   **platform-only**.
2. **Data semantics and derivations are always Same** (core,
   once — HANDOFF D2); **content parity with form differences**
   is the UI default; dropping content on one platform is a
   divergence requiring an ADR. Desktop ADRs win by default
   where this register disagrees.
3. **Maintenance is part of the feature**: landing a feature
   updates its register row in the same commit; new divergences
   get an ADR first; desktop-side additions get a row (gap or
   divergence) when noticed, with a sweep at release cuts.
   Register edits alone don't need a new ADR per row — changing
   a row's *classification to a divergence* does.

## Consequences

- One glanceable answer to "what are we missing vs desktop?"
  (the register's Open-gap rows: Library smart filtering, task
  search hits, clipboard capture, web-link intake).
- Existing divergences are collected in one place with their
  ADRs (events/For You, in-app capture, related captures,
  engine-config extras, Local AI delivery form).
