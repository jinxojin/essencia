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
   metric is present), max 3 sizes, max 2 weights. Sole exception: the
   For You home hero screen (display-size count + its label tier + body +
   meta tiers, ADR-0030) — no other screen may exceed 3 sizes.
5. **4.dp spacing grid & 48.dp touch targets.** All gaps/padding come from
   `EssenciaSpacing` (`xs 4, sm 8, smd 12, md 16, mlg 20, lg 24, xl 32,
   xxl 48, xxxl 64.dp`). No odd spacing literals
   (`2.dp`, `6.dp`, `10.dp`, `14.dp`). `1.dp` hairlines and `2.dp` focus rings
   are strokes, not spacing. Every interactive target is `>= 48.dp × 48.dp`
   with a TalkBack `contentDescription`.
   - **Spacing grouping rhythm (ADR-0083 → generalized ADR-0093).**
     Related things sit close, unrelated things sit apart — one
     rhythm everywhere, not per page: title↔description `xs`,
     within-cluster gaps (summary→player→body, control→hint)
     `sm`, divider-separated groups `sm` + hairline + `sm` (17dp),
     header/description→first control `smd`, card padding and
     between-card gaps `md`. `lg`/`xl` vertical spacing does not
     appear inside cards/pages (screen-level dock clearance,
     measured composer/dock geometry, and the stacked full-width
     updater button pairs in Settings → About are the recorded
     exceptions, ADR-0015/0019/0046; updater `lg` per maintainer
     feedback 2026-12-14, where `md` read as glued). Origin: Settings > Local AI density
     (ADR-0083); generalized to all settings pages, the inspector,
     and About in the 2026-12-14 rework (ADR-0093) after an audit
     found `lg` used uniformly regardless of relatedness. The
     global token scale is unchanged.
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

| Role (token field name) | Light | Dark | Extra Dark (OLED) | Use |
|---|---|---|---|---|
| `background` | `#F2F2F2` | `#111111` | `#000000` | Root scaffold background |
| `surface` | `#FFFFFF` | `#1A1A1A` | `#0E0E0E` | Primary cards, list rows |
| `surfaceRaised` | `#EAEAEA` | `#242424` | `#171717` | Sheets, modals, raised controls, chips/badges (no separate subtle tier exists in `TOKENS.toml`/`Tokens.kt`) |
| `textPrimary` | `#1C1C1C` | `#EDEDED` | `#EDEDED` | Primary text |
| `highlightFill` / `highlightInk` | `#F5C400` / `#111111` | `#EDEDED` / `#111111` | `#EDEDED` / `#000000` | Selected-state fill + ink on it (Primary buttons, selected pills/tabs, switch-on; ADR-0071 as amended by ADR-0074, mobile-only pending desktop `TOKENS.toml`). Light takes Essential Yellow + ink (11.5:1); grey fills (ADR-0072/0073) superseded |
| `greyStrong` | `#999999` | `#555555` | `#4D4D4D` | Strongest neutral grey fill tier — one level darker than `dividerStrong` (ADR-0072, mobile-only pending desktop `TOKENS.toml`); retained unused by highlights since ADR-0074 |
| `dividerSubtle` | `#E2E2E2` | `#2A2A2A` | `#222222` | `1.dp` card/row hairlines |
| `dividerStrong` | `#CCCCCC` | `#3D3D3D` | `#333333` | Focused inputs, active dividers, badge borders |
| `essentialYellow` | `#F5C400` | `#FFD400` | `#FFD400` | Execute CTA fill (max 1/screen); AI badge dot, processing orbit border, progress fill, seek rail/handle (ADR-0022/0066) |
| `essentialYellowInk` | `#111111` | `#111111` | `#111111` | Text/icon on Essential Yellow |
| `accent` | `#D71921` | `#D71921` | `#D71921` | Signal red: recording dot, hard-delete (text on background uses `accentText`/`error`) |

*(Exact complete token table is defined in `../open-essential/design/TOKENS.toml`;
keep `theme/Tokens.kt` verified against it via unit test.)*

## 2. Radii & motion

- **Cards / panels / bottom sheets:** `20.dp` (`EssenciaRadius.medium`, canonical since ADR-0095)
- **Inputs / code blocks:** `6.dp` (`EssenciaRadius.small`)
- **Pills / buttons / chips:** `CircleShape` (`EssenciaRadius.pill` = `9999.dp`)
- **Motion:** Crisp, short ease-out transitions (`120–180ms`); zero bouncy
  overshoot; instant snap when system reduced-motion is enabled. Recorded
  exceptions: critically-damped token springs for the capture composer's
  shrink/dock motion (ADR-0051–0064) and the processing card's 3s orbiting
  border loop (ADR-0066) — both read animation values in the draw phase
  only, never per-frame recomposition.

## 3. Mobile UX patterns

Screen anatomy, hierarchy/density laws, state matrices, keyboard/inset
handling, and the review-mode audit format live in
`.agents/skills/essencia-mobile-ui/SKILL.md` (adapted from generic mobile
guidance into the token system above; this document remains canonical for
tokens and visual rules). Load both skills before designing or reviewing
any screen.

**Bottom navigation (ADR-0013; floating layout ADR-0014).** Four
destinations mirroring the desktop IA — For You / Library / Search /
Settings — in a floating stadium-shaped dock on `surfaceRaised` with a
`1.dp` hairline border and no shadow, detached from the screen edges by
token margins (`md` sides aligned with the content margins). Each tab
owns an equal weighted quarter of the dock (≥48dp target, icon + label
always visible) and the selected tab takes the highlight fill (`highlightFill`
fill, `highlightInk` icon/label; Essential Yellow in Light per ADR-0074). The dock is a pinned overlay on top
of the scrolling content (transparent outside the stadium) and deliberately
does not rise for the keyboard — IME padding applies to content only, so
fields stay above the IME while tabs stay put (ADR-0015). Sole exception
(ADR-0016): while search is active on the Search tab, the dock transforms
into the search input (back arrow + the one shared query field + clear),
the scaffold gives it `imePadding` in that mode only, and it rises to sit
directly above the keyboard; leaving the tab or dismissing search
(back arrow / system Back) restores the pinned tab dock in place. Theme follows the system
by default; the persisted choice lives in Settings > Appearance (System /
Light / Dark, plus Extra Dark).

**For You sections (ADR-0017, amended ADR-0069/0070).** Hero (live
pending count, stated once — no label above the number) → OVERDUE
TASKS (due yesterday and earlier; only when any) → TODAY'S TASKS
(always rendered) → UPCOMING TASKS (due tomorrow and later; only
when any). Due labels derive live from the structured `due_at` at
the current time, never the stored extraction-time string. There is
no events surface and no in-app capture on this tab.

**Processing state (ADR-0066/0067).** A processing Library card has
no badge or label: its border tints Essential Yellow and a glowing
comet orbits it clockwise (slow at the top, fast falling). Completion
is silent — no banner restates the result. The scaffold banner
carries a dismiss × because notices are never auto-cleared
(ADR-0068).

**Capture composer (ADR-0039–0065).** Fullscreen black presentation:
the screenshot shrinks onto black above a floating stadium dock
(search-dock height, `surfaceRaised` fill, yellow border) and is
croppable (yellow frame/handles on the border arc). The mode toggle
(mic/keyboard) sits left, the yellow send circle right; the text
field blends borderless into the dock (no blue/grey highlight, token
selection colours). Saving is deferred to send — dismiss leaves
nothing. Held-key voice entries submit on key lift when "Hold to
talk" is on (default). Full mechanics (springs, window-alpha exit
handoff, bar hiding) live in the mobile-ui skill.
