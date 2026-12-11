# ADR-0015: Overlay dock pinned to the bottom (ignores the keyboard)

- **Status:** Accepted (2026-12-11, maintainer direction, same day as
  ADR-0013/0014)
- **Supersedes:** ADR-0014's placement decisions (in-flow dock below the
  content column; dock rising above the keyboard via `imePadding`). The
  stadium shape, hairline border, token margins, equal-quarter tabs, and
  the Setup drill-down from ADR-0014 stand unchanged.

## Decision

1. **True floating overlay.** The scaffold is a `Box`: the content column
   fills it (side margins + IME padding), and the bottom dock is aligned
   bottom-center *on top* of the content. The dock's own container is
   transparent outside the stadium shape, so scrolling content shows
   behind and around the dock — no app-background band blocks the content
   behind the tabs. To keep the last items reachable instead of hidden
   behind the opaque dock, each scroll surface carries bottom clearance
   equal to the dock height plus margins (80dp from tokens:
   `EssenciaSpacing.xxxl + EssenciaSpacing.xl`): For You's `LazyColumn`,
   Library's staggered grid, Search's result list (`contentPadding`), and
   Setup's scroll column (final spacer).
2. **The dock never moves for the keyboard.** IME padding applies to the
   content column only, so text fields and lists stay above the keyboard
   as before, while the dock stays pinned at the bottom and is covered by
   the IME while it is shown. No `imePadding` on the scaffold root or the
   dock. This is deliberate (maintainer requirement): tab navigation is
   simply unavailable while typing, and reappears in place when the
   keyboard closes — no jump, no floating strip above the IME.

## Consequences

- `EssenciaBottomBar` gains a `modifier` parameter (the scaffold passes
  `Modifier.align(Alignment.BottomCenter)`); its internal layout, shape,
  and goldens are unchanged.
- Field-above-keyboard behavior is preserved (content-column `imePadding`),
  including the For You compose field and Search autofocus field.
- Living docs synced: `docs/COMPONENTS.md` (bottom-bar entry),
  `docs/DESIGN_SYSTEM.md` §3, `TASKS.md` M1 note, and the
  `essencia-mobile-ui` skill (§2 scaffold law).
