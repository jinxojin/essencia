---
name: essencia-compose-design
description: Use before writing, editing, or reviewing ANY Jetpack Compose UI, theme, or component in Essencia Mobile (android/). Enforces desktop TOKENS.toml parity, Essential Yellow Execute vs Signal Red rules, flat monochrome surfaces, and mechanical anti-Material3-drift checks.
---

# Essencia Compose Design Skill (Android)

Read `docs/DESIGN_SYSTEM.md` and `docs/COMPONENTS.md` before writing Compose UI.
For screen layout, hierarchy, states, and UX patterns (where things go, not
just token values), also load `.agents/skills/essencia-mobile-ui/SKILL.md` —
this skill owns tokens/mechanical rules, that one owns mobile UX.
The desktop repo's `../essencia-desktop/design/TOKENS.toml` is the **single source
of truth** for every color hex, spacing step, radius, and type size.

## §0 Mechanical rules — violation is a bug, never a taste choice

1. **Zero stock Material 3 look.**
   - NEVER use `MaterialTheme.colorScheme`, `dynamicDarkColorScheme`,
     `dynamicLightColorScheme`, or default Material `CardDefaults.elevatedCardElevation`.
   - ALWAYS read colors, spacing, radii, and type styles from `EssenciaTheme`
     (`theme/Tokens.kt` + `theme/EssenciaTheme.kt`).
   - Support all 3 palettes on every screen: **Light**, **Dark**, **Extra Dark
     (OLED `#000000`)**.

2. **Flat monochrome depth — zero effects.**
   - NEVER use `Modifier.shadow(...)`, `shadowElevation`, `tonalElevation`,
     `Brush.linearGradient`, `Brush.radialGradient`, `Brush.sweepGradient`, or
     `Modifier.blur(...)`.
   - Depth comes **strictly** from solid surface tiers (`canvas` → `surface` →
     `surfaceRaised` → `surfaceSubtle`) plus `1.dp` hairline `BorderStroke`
     using `EssenciaTheme.colors.borderSubtle` or `borderStrong`.
   - One recorded exception, confined to a single indicator: the processing
     orbit border (`components/ProcessingBorder.kt`, ADR-0066) layers alpha
     strokes for its glow — it uses no shadow/gradient/blur APIs, and the
     mechanical grep below still applies to it. Do not generalise it.

3. **Execute Yellow vs. Signal Red (do NOT confuse these).**
   - **`EssenciaButtonVariant.Execute`** = **Essential Yellow fill**
     (`#F5C400` light / `#FFD400` dark & extra dark, ink `#111111`):
     **MAX 1 per screen, per modal, per bottom sheet.** Reserved for primary
     capture ("Capture"), AI-proceed, or one irreversible-forward action.
   - **`EssenciaButtonVariant.Primary`** = highlight fill
     (`highlightFill` / `highlightInk`: Essential Yellow in Light,
     light fill in Dark/ExtraDark — ADR-0071/0074) for routine saves, creates, edits,
     exports, and sync-now actions.
   - **`EssenciaButtonVariant.Secondary` / `Ghost`** = alternates and secondary
     actions.
   - **`EssenciaButtonVariant.Destructive`** = **Signal Red** (`#D71921`):
     ONLY for permanent delete / unpair / active recording indicator dot /
     error alert accents. Soft delete ("Move to Trash") is **NOT** red — use
     `Ghost` or `Secondary`.

4. **Typography & Doto budget.**
   - `Doto` display font is **ONLY** for hero headlines and hero metrics at
     **`>= 28.sp`** (`xl = 28.sp`, `display = 36.sp`), max 1 per screen. NEVER
     use `Doto` for card titles, app bars, sheet headers, or body text.
   - Per-screen budget: max 2 font families (3 only when a Doto hero metric is
     present), max 3 sizes, max 2 weights.
   - All numeric counters, timers, timestamps, HLC/fingerprint codes, and sync
     badges MUST use monospace with tabular figures (`fontFeatureSettings = "tnum"`).

5. **4.dp grid, radii, and touch targets.**
   - All padding/gaps come from `EssenciaSpacing` (`xs=4.dp`, `sm=8.dp`, `smd=12.dp`, `md=16.dp`, `mlg=20.dp`,
     `lg=24.dp`, `xl=32.dp`, `xxl=48.dp`, `xxxl=64.dp`). Never use
     odd literals (`2.dp`, `6.dp`, `10.dp`, `14.dp`) for layout spacing
     (`1.dp` hairlines and `2.dp` focus rings/dots are strokes, not spacing).
   - Card / panel / sheet corner radius: `ADW_CARD_RADIUS = 12.dp`
     (`AdwBoxedList` / boxed cards), `EssenciaModalSheet` top corners
     `16.dp` (`0.72` scrim), `AdwButton` `10.dp`, inputs `6.dp`, and
     pills/floating dock `CircleShape`.
   - Every interactive control MUST have a minimum `48.dp × 48.dp` touch target
     and a `contentDescription` for TalkBack.
   - **Button-pair gap (root rule):** adjacent `AdwButton`s are
     never butt-joined. Side-by-side rows use
     `Arrangement.spacedBy(md)` with `Modifier.weight(1f)` per button
     for equal-width modal/action pairs — hug-width `Alignment.End`
     modal button rows are banned and enforced by `ArchitectureRulesTest`.
     Vertically stacked full-width buttons use a `Spacer` of `lg`
     (Settings → About updater stack; `md` read as glued, maintainer
     feedback 2026-12-14). Multi-child content inside
     `AnimatedVisibility` MUST be wrapped in a single `Column` — bare
     children overlap and `Spacer`s between them silently measure
     nothing.
   - **Swipe-to-act rows (root rule):** swipe gestures on list rows
     (Library collections: right = Rename, left = Delete) use
     `SwipeToDismissBox` with our own reveal chrome and
     `confirmValueChange` always returning false — rows snap back
     and open confirm/edit sheets; a swipe NEVER executes directly,
     least of all delete. Threshold 35% of row width. Read-only/
     derived rows (smart collections) are not swipeable. No
     Manage-mode toggles for row actions (maintainer call,
     2026-12-14: floating Manage + inline buttons were tried and
     rejected for swipe-to-act).
   - **No blue focus (root rule):** text fields never use the
     `focusRing` token or Material defaults. `EssenciaTextField`
     defaults to the neutral `dividerStrong` border; fields inside
     filled containers pass that container's fill for every border
     state (composer/search blend, ADR-0062/0063). `focusRing` stays
     in Tokens.kt for desktop parity only — grep must show zero uses
     in `components/` outside the token definitions.

6. **Reusable primitives only — zero ad-hoc screen styling.**
   - Build screens from canonical `Adw*` and `components/` primitives
     (`AdwBoxedList`, `AdwRowContainer`, `AdwPreferencesGroup`,
     `AdwButton`, `EssenciaPill`, `AppToasts`, `EssenciaEmptyState`,
     `EssenciaSwitch`, `EssenciaTextField`, `EssenciaSectionLabel`,
     `EssenciaModalSheet`) documented in `docs/COMPONENTS.md`.
   - `EssenciaCard` is retired (enforced by `ArchitectureRulesTest`).
     `EssenciaButton` is retired outside the pill composer overlay.
     Non-modal screen errors float via `AppToasts.show(...)`; inline
     `EssenciaBanner` is allowlisted only for the startup placeholder,
     the floating engine-fallback overlay, and modal-trapped errors
     that pass `onDismiss`.
   - If a screen needs a new pattern, add it to `components/` and document it
     in `docs/COMPONENTS.md` first, then reuse it.

7. **Icons & text honesty.**
   - Use bundled monochrome vector drawables (`res/drawable/ic_*.xml`, 24dp
     viewport, `1.75dp` rounded stroke) — never unverified Unicode glyphs.
     Dual **Classic** and **Dot Matrix** icon packs live behind `EssenciaIcons`
     (`scripts/gen_icons.py --check`, 33 generated `ic_*_dot.xml` drawables
     including active/inactive dock tab pairs); empty-state animated mascots use
     `PicaMascot` (`mascot_pica_*.xml`, `scripts/gen_mascots.py --check`, 18
     drawables).
   - Error and sync status banners MUST be user-selectable (`SelectionContainer`)
     or include a one-tap Copy button.
   - Section labels are 1–3 plain uppercase words (`"SYNC"`, `"STORAGE"`,
     `"PAIRING"`) — never raw technical jargon.
   - Keep peer-sync status visually separate from any local capture state;
     empty screens use centered `EssenciaEmptyState`.

## Intentional direction — distinctive, not templated

Integrated from Anthropic's `frontend-design` skill (Apache-2.0,
restated in our terms). Essencia's direction is already pinned by
the brief — Nothing's monochrome industrial vernacular in desktop
`TOKENS.toml` — so these rules govern the axes the brief leaves
free, and never override a pinned choice:

- **Brief first.** Before layout, state the subject, audience, and
  the screen's one primary job in a sentence (mobile-ui §1.1).
  Distinctive choices come from the subject's own world (capture,
  dot-matrix, mono readouts), not from a template.
- **Two passes.** Plan compactly (palette/type/layout intention +
  the one memorable element), then review the plan against the
  brief: *would I produce this for any similar screen?* If yes,
  revise that axis and say why. Then build, then critique from
  screenshots (Paparazzi PNGs + device shots) — a picture is
  worth 1000 tokens. Restraint pass at the end: spend boldness
  in one place (our one-Execute rule is this, codified), remove
  one accessory.
- **Templated-default tells to refuse on free axes:** stock M3
  look/chrome; identical SaaS cards with one radius + soft shadow
  on everything; gradient washes; tracked ALL-CAPS eyebrow over
  every block; mono used as decoration rather than for data;
  `→` appended to buttons; accenting a single word in a headline
  (bold/italic/color) with no semantic reason. Where our pinned
  vernacular coincides with a tell (mono section labels,
  black+yellow), it stays — it is subject-grounded, and encoding
  real grouping/data is information, not decoration.
- **Structure is information.** Numbering only for real sequences;
  dividers/labels encode grouping or hierarchy, never decorate.
  Typography carries personality: Doto/mono budgets in §0.4 are
  the deliberate system — type as a visual element (hero metric,
  fingerprint), not a neutral delivery vehicle elsewhere.
- **Quality floor, built in not announced:** all three palettes,
  ≥48dp targets + TalkBack labels (§0.5), reduced-motion respect,
  visible focus/selection states in tokens. Copywriting rules
  (active-voice CTAs, same verb through a flow, errors as
  direction) live in `essencia-mobile-ui` §1.12.

## Frame-rate, state & gesture invariants (anti-regression)

Before finishing or accepting any animated or interactive Compose change, audit
the full `git diff` against these rules:

- **Draw-phase animations only:** never read `Animatable.value` inside
  composition-phase modifiers (e.g. `.background(color.copy(alpha = ...))` on a
  parent `Box`). Isolate fading backdrops/layers on a dedicated sibling `Box`
  using `Modifier.graphicsLayer { alpha = ... }`.
- **Isolate animated insets:** never read `WindowInsets.ime.getBottom(density)`
  at screen root when heavy siblings share the scope. Read it inside a small
  dock-only wrapper (`DockInsetColumn` pattern) and freeze it once an exit
  starts.
- **Synchronous frame-1 geometry:** never seed viewport/bounds state to `0f`
  and populate it later in `LaunchedEffect(Unit)`. Read
  `WindowManager.currentWindowMetrics.bounds` synchronously inside
  `remember(...)` (fallback to `LocalConfiguration` below API 30).
- **Stable gesture keys:** never place transient visibility flags inside
  `.pointerInput(...)` keys when `rememberUpdatedState(...)` can gate drag
  callbacks without tearing down and rebuilding the gesture detector.
- **Preserve IME focus during exits:** never set `enabled = false` on a focused
  `TextField` during save/exit (it collapses the keyboard mid-animation). Ignore
  `onValueChange` while exiting instead.
- **No dead-wait exit delays:** run staggered layer animations concurrently in
  `coroutineScope { launch { ... } }` so exit completes the instant the last
  layer lands; use `FastOutLinearInEasing` for off-screen slide-outs.
- **Main-thread Compose state:** never read or mutate `mutableStateOf` off the
  main thread; hop only blocking I/O/FFI calls to `Dispatchers.IO`.

## Pre-completion mechanical grep check

Before declaring any Compose UI task done, run this check from the repo root
and confirm **0 violations** outside `theme/Tokens.kt` / `theme/GeneratedTokens.kt`:

```sh
# 1. No hardcoded hex colors outside theme/Tokens.kt / theme/GeneratedTokens.kt
grep -rn "Color(0x" android/app/src/main/java/dev/essencia/mobile/ --exclude=Tokens.kt --exclude=GeneratedTokens.kt

# 2. No banned elevation, shadow, gradient, blur, or dynamic Material3 color calls
grep -rnE "(\.shadow\(|shadowElevation|tonalElevation|Brush\.(linear|radial|sweep)Gradient|\.blur\(|dynamic(Dark|Light)ColorScheme|MaterialTheme\.colorScheme)" android/app/src/main/java/dev/essencia/mobile/
```

Both commands MUST return empty output (exit code 1 = no matches). Also run:

```sh
cd android && ./gradlew assembleDebug lintDebug testDebugUnitTest
```
