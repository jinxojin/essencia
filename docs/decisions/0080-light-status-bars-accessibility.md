# ADR-0080: System-bar icon appearance follows the app palette; accessibility pass

Status: accepted (2026-12-12)

## Context

Two known loose ends from device testing:

1. **White icons on a light bar.** `enableEdgeToEdge()` derives
   status/nav bar icon appearance from the *system* night mode.
   With the app theme set to Light while the system was in Dark
   mode, the scaffold drew a light background with white system
   icons — illegible. The composer activity already sets its own
   controller appearance explicitly (black presentation); the
   main activity never did.
2. **Accessibility audit debt.** Icon-only controls were mostly
   labelled already (dock tabs, search close/clear, image-viewer
   back, voice transport/seek, switches via their section titles,
   pack chevrons), but `EssenciaPill` announced no selected state,
   and the truncation law (mobile-ui §1.6) had no automated
   large-font check — the Light highlight journey (ADR-0071–0074)
   was verified on device only, per palette.

## Decision

1. **Palette-driven bar appearance.** `MainActivity.setContent`
   applies a `SideEffect` after resolving the palette:
   `isAppearanceLightStatusBars`/`isAppearanceLightNavigationBars`
   = (palette == Light). System-following colours, fixed Light,
   and fixed Dark/ExtraDark all stay correct; the composer
   activity's explicit black-presentation controller is untouched.
2. **Pill selected semantics.** `EssenciaPill` (both forms) adds
   `selected` to its semantics block, mirroring the BottomBar
   pattern, so TalkBack announces filter/tab selection.
3. **Large-font golden.** `textCardLargeFontScale` renders the
   capture card at `fontScale = 1.3` (density preserved via
   `LocalDensity` override): title ellipsizes beside the stamp,
   summary wraps, nothing overflows the card.
4. **Light golden.** `forYouSelectedLight` pins the Light dock:
   Essential Yellow selected pill with ink glyph/label
   (ADR-0074), so palette regressions fail in CI, not on device.

## Consequences

- Light theme is legible under both system modes; theme switches
  update bar icons in the same frame as the palette.
- Audit result recorded: remaining `contentDescription = null`
  icons are decorative glyphs inside already-labelled controls
  (menu-row tiles/chevrons, back-header arrow) — no unlabeled
  interactive targets remain from this pass.
- Reduced-motion needs no app code: Compose springs/tweens run
  under the framework `MotionDurationScale` (system animator
  scale), verified in stack traces during ADR-0055–0060 work.
- Device re-verification of the Light bar under system-dark is
  row 1 of `docs/DEVICE_VERIFICATION.md` §Themes.
