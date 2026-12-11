# COMPONENTS.md — Essencia Mobile Compose component catalog

Reusable Jetpack Compose primitives under
`android/app/src/main/java/dev/essencia/mobile/components/`.
Screens MUST compose these primitives rather than styling raw Material 3
widgets inline. When a new reusable UI pattern is needed, add it here and to
`components/` first, then reuse it.

## 1. Theme root (`theme/`)

- **`EssenciaTheme(palette: EssenciaPalette = Dark, content)`** — Provides
  `LocalEssenciaColors` for `Light`, `Dark`, and `ExtraDark` (OLED `#000000`);
  spacing/radii/type sizes are read from the `EssenciaSpacing` /
  `EssenciaRadius` / `EssenciaTypeSizes` objects in `Tokens.kt`. The scaffold
  resolves the palette from the persisted Setup > Appearance choice
  (System by default, following `isSystemInDarkTheme()`).
- **`Tokens.kt`** — Single Kotlin home for all hex values, verified by unit
  test against desktop `../open-essential/design/TOKENS.toml`.

## 2. Surfaces & layout (`components/Surfaces.kt`)

- **`EssenciaCard`** — Flat `surface` fill, `RoundedCornerShape(8.dp)`,
  `1.dp` `dividerSubtle` hairline, `EssenciaSpacing.md` (`16.dp`) padding,
  zero shadow/tonal elevation.
- **`EssenciaSectionLabel`** — Uppercase `1–3` plain words (`"SYNC"`,
  `"PAIRING"`, `"STORAGE"`), `MonoFont`, `11.sp`, `textMuted`, wide tracking.
- **`EssenciaDivider`** — `1.dp` `HorizontalDivider` using `dividerSubtle`.
- **`EssenciaEmptyState(title, body, action?)`** — Full-width centered column
  with `EssenciaSpacing.xl` vertical / `EssenciaSpacing.lg` horizontal padding
  and optional single action button. Never use left-aligned ad-hoc placeholder
  text.
- **`EssenciaModalSheet`** — `surfaceRaised` background, top `8.dp` corners,
  `1.dp` top hairline, zero blur/drop shadow, respects IME insets.
- **`EssenciaBottomBar(destination, onSelect)`** — Flat bottom navigation on
  `surfaceRaised` with a `dividerSubtle` top hairline, for the four
  `EssenciaDestination` tabs (For You / Library / Search / Setup; ADR-0013).
  The scaffold places the bar *outside* the side-padded content column, so
  it spans the full screen width edge-to-edge; each tab is a
  `Modifier.weight(1f)` icon + label `Column` (equal quarters, ≥48dp target,
  `Role.Tab` + selected semantics) sitting flush under the divider (no top
  padding strip; small bottom padding only). The selected tab inverts
  monochrome — `textPrimary` fill stretching its full segment, with
  `background`-colored icon/label — never an accent color.

## 3. Controls (`components/Controls.kt`)

- **`EssenciaButton(label, variant, onClick, enabled, icon?)`** — `CircleShape`,
  minimum `48.dp` touch target, `EssenciaSpacing.lg` horizontal padding:
  - `Execute` — Essential Yellow fill + `#111111` ink (**max 1 per screen/sheet**).
  - `Primary` — Monochrome high-contrast fill (`accentPrimary` / `textInverse`).
  - `Secondary` — `surfaceRaised` fill + `1.dp` `dividerStrong` hairline.
  - `Ghost` — Transparent fill + subtle press state, used for soft actions
    including "Move to Trash".
  - `Destructive` — Signal Red outline or fill ONLY for permanent delete /
    unpair confirmation.
- **`EssenciaIconButton(iconRes, contentDescription, onClick, tint?)`** —
  `48.dp × 48.dp` touch target rendering a bundled monochrome vector drawable
  (`24.dp` icon, `1.75.dp` rounded stroke).
- **`EssenciaPill(label, selected, onClick)`** — `CircleShape` filter/tag chip
  (`surfaceRaised` unselected, high-contrast selected), wrapped with `FlowRow`
  or horizontal scroll with clean bottom breathing room.
- **`EssenciaSwitch(checked, onCheckedChange, contentDescription)`** — Flat
  monochrome track + crisp thumb, `48.dp` touch target, zero Material ripple
  bleed.
- **`EssenciaTextField(value, onValueChange, placeholder, ...)`** — `6.dp`
  radius, `surface` fill, `1.dp` `dividerSubtle` (`focusRing` on focus),
  no Material filled-underline box.

## 4. Feedback & sync (`components/Feedback.kt`)

- **`EssenciaBanner(tone, title, detail, copyText?)`** — Honest status/error
  banner (`Neutral`, `Warning`, `Error`). Body wrapped in `SelectionContainer`
  with an optional one-tap Copy button so users can always copy errors or
  pairing fingerprints.
- **`EssenciaStatusChip(label, activeDotColor?)`** — Compact tabular-mono
  status pill (`"LOCAL"`, `"SYNCING"`, `"PAIRED"`). Peer-sync status stays
  visually distinct from local capture state.
- **`EssenciaFingerprintBadge(fingerprint)`** — Monospace `abcd-ef01` pairing
  verification badge (`fontFeatureSettings = "tnum"`), copyable and high
  contrast for side-by-side desktop↔phone confirmation.
- **`EssenciaProgressBar(progress)`** — Determinate 2dp hairline progress:
  `surfaceSubtle` track + monochrome fill at the real fraction, with
  `progressBarRangeInfo` semantics. Pair with a literal %/byte readout;
  never drive it with invented numbers.
