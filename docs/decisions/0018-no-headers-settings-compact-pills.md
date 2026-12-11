# ADR-0018: Headers removed, Setup renamed Settings, compact Library pills

Status: Accepted (2026-12-11). Amends the tab label in ADR-0013 and the
header anatomy in ADR-0013/0014; everything else in those decisions stands.

## Context

The scaffold opened every screen with an `Essencia` wordmark plus the
mono `DEVICE <id>` line, and Library / Search / Settings each repeated
their tab name as an in-content title (`LIBRARY`, `SEARCH`, `Setup` —
plus a redundant `SETTINGS` label inside the Settings panel). The dock
already names the current tab with a selected pill, so these headers
spent vertical space restating what the navigation says. The Library
filter pills also read oversized next to the cards they filter.

## Decision

1. **No identity header.** The scaffold no longer renders the
   `Essencia` wordmark or the `DEVICE <id>` line. Content (banners,
   recording chrome, then the active destination) starts at the top.
   The device id still exists where it is functional (pairing, sync
   identities, the Settings > About/Sync state) — it is simply no
   longer a standing header.
2. **No per-tab title headers.** Library, Search, and Settings render
   no in-content title naming the tab. Section labels that carry
   information stay (`RECENT` / `RESULTS` in Search, the section labels
   inside Settings detail pages, the Settings detail back header).
3. **Setup → Settings.** The fourth dock tab is renamed Settings
   (`EssenciaDestination.Settings`, label `Settings`; the screen
   composable is `SettingsScreen`). The `setup/` package and its
   private `SetupPage` names are retained as internal organization —
   the user-visible name is Settings everywhere, including the detail
   back header, which already said "Settings".
4. **Compact filter pills.** `EssenciaPill` gains a `compact = false`
   parameter. The compact form (Library filter row only) renders a
   36.dp visual pill with tighter padding (`md` horizontal / `sm`
   vertical) and `small` text, centered inside a transparent 48.dp hit
   area so the 48.dp touch-target floor still holds. All other pill
   uses (Settings pickers) keep the default 48.dp form unchanged.

## Consequences

- Screens open directly on their working content; the selected dock
  pill is the only "you are here" signal, reinforced by each tab's own
  controls (filter row, search input, menu rows).
- The `settingsSelected` Paparazzi golden replaces `setupSelected`
  (label grew `Setup` → `Settings`).
- Living docs synced: `DESIGN_SYSTEM.md` §3, `COMPONENTS.md`
  (BottomBar tabs, `EssenciaPill` signature), `TASKS.md` M1 note,
  `AGENTS.md` shell map, and the `essencia-mobile-ui` skill
  (§1.3, §2 scaffold/Library/Settings patterns).
