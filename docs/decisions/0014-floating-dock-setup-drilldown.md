# ADR-0014: Floating bottom dock + Setup drill-down refinements

- **Status:** Accepted (2026-12-11, maintainer direction, same day as
  ADR-0013)
- **Supersedes:** the "Bottom-bar layout law" section of ADR-0013 only.
  The desktop-IA tab structure, groups, and theme decisions there stand.

## Decision

1. **The bottom bar floats.** Instead of a flush edge-to-edge bar, the tab
   bar is a stadium-shaped dock (`CircleShape` clip/background) on
   `surfaceRaised` with a `1.dp` `dividerSubtle` hairline border and zero
   shadow (depth remains surface tier + border, per the token rules). It is
   detached from the screen edges by token margins — `md` on the sides
   (aligned with the content margins) and `sm` top/bottom — replacing the
   flush top divider. Each tab keeps an equal `weight(1f)` quarter of the
   dock, and the selected monochrome-inversion pill is fully rounded
   (`CircleShape`) to match.
2. **The dock rises with the keyboard.** The scaffold root already applies
   `imePadding()` + system-bar insets, so when the IME is shown the whole
   shell — dock included — lifts above the keyboard, the dock hovering on
   its bottom margin. Tabs are never covered by the keyboard and never
   leave a dead strip at the screen bottom (the earlier keyboard-covering
   bug class stays fixed by construction).
3. **Setup is a drill-down, desktop-style.** The Setup tab's single long
   scroll becomes the desktop settings anatomy: a root grouped menu panel
   (`SETTINGS` label; hairline-divided rows of semibold title + muted
   subtitle + trailing chevron — Appearance / Local AI / Capture / Storage
   / Sync / About), and selecting a row swaps the panel for a back header
   (arrow + "Settings" + mono uppercase group label) above that group's
   card(s). Android system-back returns to the menu (`BackHandler`). All
   prefs and live state stay hoisted above the rendering, so drilling in
   or out loses nothing; Trash / Models / Pairing remain scaffold-level
   sub-screens opened from the Storage / Local AI / Sync detail pages.

## Consequences

- `components/BottomBar.kt` is the only layout change for the dock (the bar
  stays in the scaffold flow below the content column, so content is never
  obscured behind it); new bundled drawables `ic_chevron_right` and
  `ic_arrow_back` serve the menu rows and back header.
- Paparazzi goldens re-recorded for the bottom bar (ADR-0009).
- Living docs synced: `docs/COMPONENTS.md` (bottom-bar entry),
  `docs/DESIGN_SYSTEM.md` §3 (navigation), `AGENTS.md` shell map,
  `TASKS.md` M1 note, and the `essencia-mobile-ui` skill (§1.3, §2 scaffold
  + Setup patterns).
- The earlier anti-patterns this resolves remain resolved: no black band
  between content and bar (the gap is now the dock's intentional floating
  margin over the app background), and no keyboard coverage.
