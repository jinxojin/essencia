# ADR-0093: Spacing rhythm unification — tight within groups, wide between

Status: accepted (2026-12-14)

## Context

Maintainer audit (2026-12-14): spacing read as a mess — things
related in context were farther apart than unrelated things.
Code audit confirmed the mechanism: Settings > Local AI used the
tight ADR-0083 rhythm (`md` card padding, `sm`+hairline+`sm`
divider groups, `smd` header→control), while every other settings
page used `lg` (24dp) uniformly for card padding, between-card
gaps, and within-card header→control gaps alike, and the capture
inspector used uniform `md` between every block — so a capture's
own summary/player/body sat as far apart as unrelated meta groups,
and peer rows inside one card were farther apart (33dp across a
divider) than the gaps between separate cards' contents.

## Decision

Generalize the ADR-0083 rhythm app-wide as the one spacing
grammar (token *values* unchanged; measured dock/composer/search
geometry untouched — ADR-0015/0019/0046):

- `xs` (4): tight pairs — title↔description, label↔value.
- `sm` (8): within-cluster gaps (inspector summary→player→body,
  control→hint, chip rows) and divider groups (`sm`+hairline+`sm`).
- `smd` (12): header/description → first control.
- `md` (16): card padding everywhere; between-card gaps;
  group changes without a divider.
- `lg`/`xl`: not inside cards/pages (screen-level separation and
  the recorded dock-clearance exceptions only).

Applied across all six settings detail pages + settings root
(group/back-header gaps), the capture inspector (related text
cluster tightened; inner double padding removed so inspector
content sits at the standard sheet inset like every other
sheet), and About.
Local AI/Models (ADR-0083 origin) and Library/For You card
anatomy (ADR-0023/0076 measured) unchanged.

## Consequences

- Settings pages and the inspector get visibly denser and more
  grouped: related controls cluster, cards separate cleanly.
- One rhythm to review against (`essencia-mobile-ui` §1.2
  hierarchy law now has concrete tiers); new screens start from
  it instead of per-screen spacing taste.
- Recorded in `docs/DESIGN_SYSTEM.md` §5 (generalizing the
  Local AI bullet); visual goldens unaffected at rest except
  where inspector/card internals are captured (verify, don't
  blindly re-record).
