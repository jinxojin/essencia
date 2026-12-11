# ADR-0013: Desktop IA adoption — For You / Library / Search / Setup tabs

- **Status:** Accepted (2026-12-11, maintainer direction; desktop UI studied
  read-only — patterns and anatomy only, no code copied)
- **Extends:** ADR-0010/0011 (automatic processing + engine pre-warm are
  unchanged; only their host surface moved). ADR-0011's "Capture tab"
  wording now reads as the For You tab.

## Decision

The mobile shell adopts the desktop app's information architecture instead
of the original Capture / Trash / Settings three-tab shell:

1. **Four bottom tabs** — For You, Library, Search, Setup
   (`EssenciaDestination`), icon + label always visible, selected tab shown
   by monochrome inversion. Trash, Models, and Pairing are no longer tabs;
   they are sub-screens opened from Setup.
2. **For You** — quick capture (note + `Execute` Capture, voice record row)
   over RECENT CAPTURES desktop-style cards, in one scrolling `LazyColumn`.
3. **Library** — filter pills with live counts over a 2-column staggered
   masonry of `DesktopCaptureCard` (mono kind · date meta row derived from
   the HLC timestamp since `created_at` is usually null, 140dp image frame,
   voice cue, semibold title, summary preview, AI status badge). Tapping a
   card anywhere opens the same `CaptureInspectorSheet` (DETAIL / SUMMARY /
   BODY-TRANSCRIPT / TAGS / AI status / Process + Trash actions).
4. **Search** — autofocused field matching title/body/summary/transcript/
   tags, recent captures when empty, result rows otherwise.
5. **Setup** — grouped sections mirroring desktop settings: APPEARANCE,
   CAPTURE (accessibles + single-press wizard), LOCAL AI (auto-process
   switch, engine check, models), SYNC, STORAGE, ABOUT.
6. **Theme follows the system by default.** The persisted Appearance choice
   is System / Light / Dark plus an Extra Dark toggle for the dark
   palettes, stored in `essencia_theme` prefs and resolved at the scaffold
   root (previously the shell was hardcoded Dark).
7. **Processing state is scaffold-owned** (`home/CaptureProcessor.kt`, hoisted
   into `MainActivity`'s scaffold) so switching tabs never cancels or
   restarts automatic/manual processing (ADR-0010/0011 mechanics preserved).

## Bottom-bar layout law (estate fixes, same day)

- The bar sits **outside** the side-padded content column: screen margins
  (`EssenciaSpacing.md`) apply to content only, and the bar's
  `surfaceRaised` background and top hairline span the full screen width
  edge-to-edge.
- Each tab is a `Modifier.weight(1f)` equal quarter of that width; the
  selected pill stretches its full segment.
- No top padding strip: the pill sits flush under the divider (row top
  padding removed; small bottom padding retained above the gesture-bar
  edge), and the content column carries no bottom padding, so scrolling
  content ends flush at the divider with no background band above the bar.

## Consequences

- `home/NoteCard.kt` is replaced by `library/DesktopCaptureCard.kt` +
  `CaptureInspectorSheet.kt`; `home/HomeScreen.kt` → `ForYouScreen.kt`;
  `settings/SettingsScreen.kt` → `setup/SetupScreen.kt`; new `search/` and
  `library/` packages. The old `settings/` package no longer exists in git.
- Paparazzi goldens updated for the bottom bar (equal-quarter tabs, pill
  flush under the divider) and desktop cards (ADR-0009); goldens remain the
  regression net for further bar/layout changes.
- Living docs synced with this ADR: `docs/COMPONENTS.md` (bottom-bar
  signature/semantics, theme root), `docs/DESIGN_SYSTEM.md` §3 (navigation),
  `AGENTS.md` shell map, `TASKS.md` M1 shell item (marked superseded), and
  the `essencia-mobile-ui` skill §1.3/§2 screen patterns.
- No token values, engine behavior, core, sync, or storage changes.
