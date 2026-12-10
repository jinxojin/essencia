# DESIGN_SYSTEM.md — Essencia Mobile visual language

Native visual system for Essencia Mobile, built in Jetpack Compose.
Not a web view and not stock Material 3: zero dynamic Material You theming,
zero elevation shadows, zero gradients, zero glassmorphism. The inspiration is
Nothing OS's industrial monochrome minimalism (solid surface tiers, crisp `1.dp`
hairlines, Essential Yellow execute CTA, restrained red signal, dot-matrix
texture); it is referenced as concepts only — zero proprietary assets or
Nothing typefaces are shipped (see `THIRD_PARTY_NOTICES.md`).

**Single source of truth:** `../open-essential/design/TOKENS.toml`.
`android/app/src/main/java/dev/essencia/mobile/theme/Tokens.kt` MUST be
generated from or test-verified against `TOKENS.toml` — never hand-drift hex
values in Compose screens.

## 0. Hard rules — enforce mechanically in every UI pass

Violation of any rule below is a bug, not a taste decision. Each rule is
checkable by grep/inspection alone (see
`.agents/skills/essencia-compose-design/SKILL.md` for the exact grep gate).

1. **Execute budget (Essential Yellow).** `EssenciaButtonVariant.Execute`
   (Essential Yellow fill `#F5C400` light / `#FFD400` dark & extra dark, ink
   `#111111`) is the single strongest action on a screen: **max 1 per screen,
   per modal, per bottom sheet**. Reserved for primary capture ("Capture"),
   one-tap confirm of a primary capture/pairing step, or a single primary
   forward action. Use monochrome `Primary` for routine saves/creates/syncs,
   and `Secondary`/`Ghost` for alternates.
2. **Signal Red discipline.** Red (`#D71921`) is strictly a signal — live
   recording indicator dot, error alert accent, or permanent destructive
   confirmation ("Delete forever", "Unpair"). Soft delete ("Move to Trash") is
   **not** red (`Ghost` or `Secondary`).
3. **Doto budget.** `Doto` display font is for hero headlines and hero metrics
   at **`>= 28.sp` only** (`xl = 28.sp`, `display = 36.sp`), weight 400–500,
   max 1 per screen. Never render `Doto` at `16–22.sp`; screen/card/sheet
   titles use `UiFont` SemiBold.
4. **Per-screen font budget.** Max 2 font families (3 only when a Doto hero
   metric is present), max 3 sizes, max 2 weights.
5. **4.dp spacing grid & 48.dp touch targets.** All gaps/padding come from
   `EssenciaSpacing` (`4, 8, 12, 16, 24, 32, 48.dp`). No odd spacing literals
   (`2.dp`, `6.dp`, `10.dp`, `14.dp`). `1.dp` hairlines and `2.dp` focus rings
   are strokes, not spacing. Every interactive target is `>= 48.dp × 48.dp`
   with a TalkBack `contentDescription`.
6. **Zero inline hex colors & zero stock Material3 styling.** No `Color(0x...)`
   outside `theme/Tokens.kt`; no `MaterialTheme.colorScheme` or
   `dynamicDarkColorScheme`; no `.shadow(`, `shadowElevation`,
   `tonalElevation`, `Brush.*Gradient`, or `.blur(`.
7. **Section labels & copy honesty.** Section labels are 1–3 plain uppercase
   words (`"SYNC"`, `"PAIRING"`, `"STORAGE"`). Never leak internal jargon
   (`"SQLITE"`, `"HLC"`, `"UNIFFI"`) into section headers. Error and status
   banners MUST be copyable (`SelectionContainer` or explicit Copy button).
8. **Empty states & narrow-screen stacking.** Empty screens use the shared
   centered `EssenciaEmptyState` primitive. On phone widths, stack title +
   metadata vertically rather than cramping 3-item horizontal rows; wrap chip
   rows cleanly with `FlowRow` at `EssenciaSpacing.xs`.
9. **Icon discipline.** All UI icons are monochrome Android vector drawables
   (`res/drawable/ic_*.xml`, `24dp` viewport, `1.75dp` rounded stroke) tinted
   from `EssenciaTheme.colors` — never unverified Unicode emoji/symbols.
10. **Accessibility & reduced motion.** WCAG 2.1 AA contrast across all 3
    palettes, full font-scale support, TalkBack semantics on all controls, and
    respect system reduced-motion (`ANIMATOR_DURATION_SCALE == 0`).

## 1. Color — three palettes, solid surface tiers

Every screen must render cleanly in **Light**, **Dark**, and **Extra Dark
(OLED `#000000`)**. Depth comes from solid surface tiers + `1.dp` hairlines:

| Role | Light | Dark | Extra Dark (OLED) | Use |
|---|---|---|---|---|
| `canvas` | `#F5F5F5` | `#0F0F10` | `#000000` | Root scaffold background |
| `surface` | `#FFFFFF` | `#161618` | `#0A0A0B` | Primary cards, list rows |
| `surfaceRaised` | `#FAFAFA` | `#1E1E21` | `#121214` | Sheets, modals, raised controls |
| `surfaceSubtle` | `#EFEFEF` | `#242428` | `#18181B` | Chips, subtle pills, code blocks |
| `borderSubtle` | `#E4E4E7` | `#27272A` | `#1F1F23` | `1.dp` card/row hairlines |
| `borderStrong` | `#D4D4D8` | `#3F3F46` | `#323238` | Focused inputs, active dividers |
| `essentialYellow` | `#F5C400` | `#FFD400` | `#FFD400` | Execute CTA fill (max 1/screen) |
| `essentialYellowInk` | `#111111` | `#111111` | `#111111` | Text/icon on Essential Yellow |
| `signalRed` | `#D71921` | `#E62B33` | `#E62B33` | Recording dot, error, hard-delete |

*(Exact complete token table is defined in `../open-essential/design/TOKENS.toml`;
keep `theme/Tokens.kt` verified against it via unit test.)*

## 2. Radii & motion

- **Cards / panels / bottom sheets:** `8.dp` (`EssenciaRadius.card`)
- **Inputs / code blocks:** `6.dp` (`EssenciaRadius.input`)
- **Pills / buttons / chips:** `CircleShape` (`999.dp`)
- **Motion:** Crisp, short ease-out transitions (`120–180ms`); zero bouncy
  overshoot; instant snap when system reduced-motion is enabled.
