# ADR-0085: Engine configuration becomes a collapsed advanced dropdown

Status: accepted (2026-12-13)

## Context

ADR-0084 added the Engine configuration card fully expanded in
Settings > Local AI. It is long (extra instructions, context,
reply length, temperature) and, by design, tuning almost nobody
needs — yet it pushed the models content (engine check, packs,
presets) noticeably down the page on every visit.

## Decision

Amend ADR-0084's presentation only (settings, plumbing, and
defaults unchanged):

1. **Collapsed by default.** The card becomes a header row —
   "Engine configuration" title, a mono trailing status, and the
   standard 48dp chevron toggle (the Model packs / Manage
   imported files pattern, ADR-0082) — with all controls behind it.
2. **Labelled advanced.** The trailing mono status reads
   "Advanced" at defaults and "Customised" whenever any value
   differs from `EngineConfig()`, so a tuned device stays visible
   at a glance while collapsed.
3. Expanded layout keeps the ADR-0083 density rhythm (divider
   group `sm`+hairline+`sm` under the header; reset-to-defaults
   inside). Expansion state is per-visit `remember` state, like
   the pack box — the page always re-enters collapsed.

## Consequences

- Local AI leads with processing switches, the slim advanced
  header, then models — the common path is shorter.
- No behaviour change: same persisted config, same FFI/pipeline,
  same defaults.
