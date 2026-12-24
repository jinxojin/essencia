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
  resolves the palette from the persisted Settings > Appearance choice
  (System by default, following `isSystemInDarkTheme()`).
- **`Tokens.kt`** — Public token API; canonical values delegated from the
  generated `GeneratedTokens.kt` (`scripts/gen_tokens.py`), mobile-only
  tokens live here; verified by unit test against desktop
  `../essencia-desktop/design/TOKENS.toml`.

## 2. Surfaces & layout (`components/Surfaces.kt`)

- **`EssenciaCard`** — Flat `surface` fill, `RoundedCornerShape(EssenciaRadius.medium)` (20.dp),
  `1.dp` `dividerSubtle` hairline, `EssenciaSpacing.md` (`16.dp`) padding
  by default (optional `padding` parameter; Settings detail cards pass
  `lg`/24dp for airier section cards, ADR-0028), zero shadow/tonal
  elevation. Optional `borderColor` overrides the hairline — used to
  tint a processing card's border Essential Yellow at 55% alpha under
  the orbiting comet (ADR-0066).
- **`EssenciaSectionLabel`** — Uppercase `1–3` plain words (`"SYNC"`,
  `"PAIRING"`, `"STORAGE"`), `MonoFont`, `11.sp`, `textMuted`, wide tracking.
- **`EssenciaDivider`** — `1.dp` `HorizontalDivider` using `dividerSubtle`.
- **`EssenciaBackHeader(groupLabel, onBack, title = "Settings")`** — Settings
  drill-down back header (ADR-0028/0035): back arrow in a raised tile +
  title (body SemiBold) with the mono uppercase group label under it; whole
  row tappable (min 56dp). Used by Settings details, Trash, and Pairing;
  system Back is the caller's `BackHandler`.
- **`EssenciaEmptyState(title, body, action?)`** — Full-width centered column
  with `EssenciaSpacing.xl` vertical / `EssenciaSpacing.lg` horizontal padding
  and optional single action button. Never use left-aligned ad-hoc placeholder
  text.
- **`EssenciaModalSheet`** — `surfaceRaised` background, top `20.dp` corners,
  `1.dp` top hairline, zero blur/drop shadow, respects IME insets.
- **`EssenciaBottomBar(destination, onSelect, modifier, searchActive, searchQuery, onSearchQueryChange, onCloseSearch, onActivateSearch, searchFocusRequester, searchFieldCanFocus)`** — Floating bottom
  navigation for the four `EssenciaDestination` tabs (For You / Library /
  Search / Settings; ADR-0013, layout per ADR-0014): a stadium-shaped
  `CircleShape` dock on `surfaceRaised` with a `1.dp` `dividerSubtle`
  hairline border (no shadow), detached from the screen edges by token
  margins (`md` sides aligned with the content margins, `sm` top/bottom).
  Each tab is a `Modifier.weight(1f)` icon + label `Column` (equal quarters
  of the dock, ≥48dp target, `Role.Tab` + selected semantics); the selected
  tab takes the highlight fill — `highlightFill` `CircleShape` fill
  stretching its full segment, with `highlightInk` icon/label — never an
  accent color (ADR-0071). Selection works by tap or by pressing and dragging across the
  dock — finger X position scrubs across the equal quarters, selecting
  live (`detectHorizontalDragGestures` keyed on `Unit` + updated state so
  the gesture survives mid-drag selection changes). The scaffold overlays
  the dock pinned to the bottom on top of the
  content (transparent outside the stadium, so content scrolls behind it;
  scroll surfaces carry 80dp bottom clearance — ADR-0015). In tab mode the dock
  deliberately ignores IME insets: it does not rise when the keyboard is
  shown (the IME covers it while typing; fields stay visible via the
  content column's `imePadding`).
  **Search-input mode (ADR-0016):** while `searchActive` is true the same
  stadium dock replaces the tab row with back-arrow (`onCloseSearch`) +
  the shared `searchQuery` field (`EssenciaTextField`, `singleLine`,
  height capped at its natural `56.dp`) + a clear-X (`ic_close`) that
  appears only while the query is non-empty — the field keeps its full
  trailing width otherwise. The back arrow always concludes search in
  both modes (2026-12-24: mode switching moved to `SearchModeSwitcher`).
  The scaffold groups the dock with `SearchModeSwitcher` in one
  bottom-aligned Column and adds `imePadding()` to that Column in this
  mode only, so the switcher + dock rise with the keyboard as one locked
  unit. Activation is tap on Search or a drag that *ends* on Search
  (never scrub-through); both reset `askMode` to Search. Concluding
  (leave tab / back arrow / system Back) restores tab mode and
  clears the query — submitting does not conclude. Both modes occupy
  identical stadium bounds (ADR-0019: search row padding `xs` + the
  field's internal 56dp ≈ the tab row's 48dp content + `sm` padding), so
  the dock does not resize when search activates with the keyboard
  hidden. The scaffold owns the
  query + `FocusRequester` (the dock never requests focus itself;
  `searchFieldCanFocus=false` exists only for deterministic Paparazzi
  goldens). `SearchScreen` takes the query as a parameter and renders no
  field of its own.
  **Ask mode (ADR-0109 §5):** the dock swaps to the question field plus
  one Send/Stop slot — Send is Essential Yellow fill + `essentialYellowInk`
  while the question is actionable (non-blank, not generating; 2026-12-22
  maintainer rule), Stop keeps the quiet `highlightFill`, blank/idle stays
  muted chrome. The Ask Vault view carries no header buttons (2026-12-22:
  New/Find removed). The floating switcher owns mode switching
  (2026-12-24): switching keeps the typed query and never auto-submits.

- **`SearchModeSwitcher(askMode, onSelectAskMode, modifier)`** — Floating
  two-pill capsule (`Search` | `Ask Vault`) above the dock on the Search
  tab (2026-12-24 switcher handout). The scaffold groups it with
  `EssenciaBottomBar` in one bottom-aligned Column: the dock's `sm` top
  padding floats the capsule above the dock, and one `imePadding()` on
  the Column rises both together when the typing dock opens. Same
  stadium chrome as the dock: `surfaceRaised` fill, `1.dp`
  `dividerSubtle` hairline, zero shadow. Each pill is a `40.dp`
  `CircleShape` target (≈48dp capsule with the `xs` padding) with the
  dock's settle spring; the selected pill takes `highlightFill` +
  `highlightInk` (ADR-0071 semantics, `Role.Tab` + selected semantics).
  Pure mode switch: the typed query survives, and the user submits with
  Send / IME Send. `SearchDockInput` no longer embeds the `ic_ask`
  bubble — the asset is deleted.

- **Floating bottom CTA (onboarding, 2026-12-22):** the first-install tour
  (ADR-0108) renders exactly one primary action as a full-width button
  pinned above the nav bar (`OnboardingScreen` bottom overlay; toast pills
  float above it) — Continue on steps 1–3, the tour's single yellow Execute
  **Finish** on the last step. Steps publish their install-aware spec
  through an `OnboardingCta` callback instead of rendering inline buttons;
  a step with no advance gate (unpaired first-launch sync) publishes none
  and relies on the top-right Skip. Never duplicate a step CTA inline
  alongside the floating one.

- **`SettingsMonoPanel(text, onCopy?, copyDescription?)`**
  (`setup/SettingsParts.kt`) — copyable mono readout on a `surfaceRaised`
  sub-panel: tabular mono, never plain body text. The corner copy glyph
  (24dp, `EssenciaSpacing.lg`) replaces a Copy button row; the readout
  centers **vertically only** (2026-12-22 field request — horizontal
  stays left-aligned), and the text fills the panel width.

## 3. Controls (`components/Controls.kt`)

- **`EssenciaButton(label, variant, onClick, enabled, icon?)`** — `CircleShape`,
  minimum `48.dp` touch target, `EssenciaSpacing.lg` horizontal padding:
  - `Execute` — Essential Yellow fill + `#111111` ink (**max 1 per screen/sheet**).
  - `Primary` — Highlight fill (`highlightFill` / `highlightInk`, ADR-0071):
    Essential Yellow in Light, light fill in Dark/ExtraDark (ADR-0074).
  - `Secondary` — `surfaceRaised` fill + `1.dp` `dividerStrong` hairline.
  - `Ghost` — Transparent fill + subtle press state, used for soft actions
    including "Move to Trash".
  - `Destructive` — Signal Red outline or fill ONLY for permanent delete /
    unpair confirmation.
  - **Button-pair spacing (root rule):** adjacent buttons are never
    butt-joined. Side-by-side rows use `Arrangement.spacedBy(md)` (equal
    `weight(1f)` per button when they should share the width — e.g. the
    inspector's Share/Edit/Trash `Secondary` row). **Sweep
    (2026-12-15): every action pair/modal row is equal-weight
    full-width (Cancel/Close + confirming action, Copy/Close,
    Rename/Delete), and standalone block buttons are `fillMaxWidth`
    (Reset to defaults, Load more, banner Copy) — hug-width
    end-aligned pairs are a visual mismatch and banned. Exceptions
    are inline trailing row actions (Stop-with-timer, slot Change,
    imported-file Delete, Unpair, App info) and the platform
    AlertDialog slots in pairing, which hug by convention. One
    unequal-pair exception (maintainer spec 2026-12-15): the
    floating clipboard card's **Capture & Process** (Execute
    yellow, weight 1.5) vs **Close** (Ghost, weight 1.0).** Labels
    never wrap (`maxLines = 1` + ellipsis in the primitive).
    Vertically stacked
    full-width buttons are separated by `EssenciaSpacing.lg` (Settings →
    About updater stack: Check → Allow installs → Download-and-install
    (the same button turns yellow Execute "Install" once the installer
    session is ready — no separate Confirm button, 2026-12-14);
    maintainer feedback 2026-12-14 — `md` read as glued). Multiple
    children inside `AnimatedVisibility` must be wrapped in a `Column`:
    bare children overlap and any `Spacer` between them measures nothing
    (updater bug, 2026-12-14).
- **`EssenciaIconButton(iconRes, contentDescription, onClick, tint?)`** —
  `48.dp × 48.dp` touch target rendering a bundled monochrome vector drawable
  (`24.dp` icon, `1.75.dp` rounded stroke).
- **`EssenciaPill(label, selected, onClick, compact = false)`** — `CircleShape`
  filter/tag chip (`surfaceRaised` unselected, `highlightFill` selected; min
  48.dp tall), wrapped with `FlowRow` or horizontal scroll with clean bottom
  breathing room. `EssenciaPillRow`'s content is `RowScope`-typed, so pills
  can take `Modifier.weight(1f)` for equal widths (Settings theme modes,
  ADR-0029). `compact` renders the slimmer filter form (36.dp visual
  pill centered in a transparent 48.dp hit area, tighter padding, small
  text) — used by the Library filter row (ADR-0018).
- **Swipe-to-act rows (Library collections list)** — manual collection
  rows swipe right = Rename, left = Delete via `SwipeToDismissBox`
  (`positionalThreshold` 35%): the reveal chrome is ours (Rename =
  `highlightFill`/`highlightInk`, Delete = `error` fill, `medium` clip,
  SemiBold label at the revealed edge) and `confirmValueChange` always
  returns false so rows **snap back** and open their rename/edit or
  delete-confirm sheets — a swipe never deletes directly. Smart
  collections are not swipeable (derived membership). The New sheet is
  create-only; no Manage toggle exists for row actions (maintainer
  call, 2026-12-14 — the floating-Manage/inline-buttons step was
  superseded same-day).
- **`EssenciaSwitch(checked, onCheckedChange, contentDescription)`** — Flat
  monochrome track + crisp thumb, `48.dp` touch target, zero Material ripple
  bleed.
- **`EssenciaChevronToggle(expanded, contentDescription, onToggle, raised)`**
  (`components/EssenciaChevronToggle.kt`, post-v0.6.2 dedup) — shared
  expand/collapse chevron: `48.dp` touch target, `24.dp`
  `ic_chevron_down` tinted `textMuted`, `graphicsLayer` 180° rotation when
  expanded, `Role.Button` semantics. `raised = true` paints the
  `EssenciaRadius.medium` `surfaceRaised` square used inside the onboarding
  tier cards; Settings rows (Local Models Details, Imported files) keep it
  flat. Consumes its own taps so an enclosing card's selection tap never
  fires from it.
- **`EssenciaCollapsingSection(fraction, content)`** +
  **`rememberScrollCollapseState(firstVisibleItemIndex, firstVisibleItemScrollOffset, range = 120.dp)`**
  — pinned pill/filter headers (Library, For You) that collapse *scroll-linked*:
  the fraction accumulates scroll deltas (120.dp of travel = full
  collapse/expand), so the header tracks the finger 1:1 at any depth and
  scroll-up anywhere starts re-expanding immediately for quick filtering
  (2026-12-23 smoothness rework: the state is a `FloatState` read only
  in layout/draw — the section measures its content fresh each layout
  pass, clips the height, and fades it through a placement layer, so a
  collapsing header triggers zero recompositions per scroll frame).
- **`EssenciaTextField(value, onValueChange, placeholder, ...)`** — `6.dp`
  radius, `surface` fill, `1.dp` `dividerSubtle` (`focusRing` on focus),
  no Material filled-underline box. Optional `containerColor` /
  `focusedBorderColor` / `unfocusedBorderColor` overrides (default: the
  tokens above) let a field blend borderless into a container that
  provides its own chrome — used by the search dock input and the
  capture composer field, which pass the dock's `surfaceRaised` for all
  three (no blue/grey focus outline in any state, ADR-0062/0063).
  Selection colours are tokenised for every field — `textPrimary`
  handle, `essentialYellowSurface` background (ADR-0054); never the
  Material purple/blue defaults. The placeholder's text style trims
  font padding/line-height so its baseline matches typed text
  (ADR-0063). Single-line fields ellipsize the placeholder (never
  wrap-grow).

## 4. Feedback & sync (`components/Feedback.kt`)

- **`EssenciaBanner(message, tone = Neutral, copyText?, onDismiss?, action?)`** —
  Honest status/error banner (`Neutral`, `Warning`, `Error`). Since
  2026-12-15 all feedback floats via `AppToasts` below; this inline
  banner survives only for the startup/loading placeholder (a
  blocking full-screen state, not a toast). Body wrapped
  in `SelectionContainer` with an optional one-tap Copy button so users can
  always copy errors or pairing fingerprints. When `onDismiss` is set, a
  muted close × (48dp hit area, "Close" semantics) renders at the
  message row's right end — wired only on the scaffold banner, whose
  notices are never auto-cleared (ADR-0068); in-screen banners omit it
  and leave with their screen. `action` (2026-12-22) renders a
  caller-supplied control row between the message and Copy — the
  floating engine-fallback banner keeps side-by-side text actions
  inside the same banner ("Use llama.cpp (Stable)" Primary at
  weight 1.5 + "Close" Ghost at 1.0, the documented unequal-pair
  exception) and omits the × in favour of the text Close.
  Processing completion never uses this
  banner (silent, ADR-0067).
- **`AppToasts` / `AppToastHost()`** — Global floating toast
  (2026-12-15): one card just above the dock in the scaffold —
  message (selectable) over equal full-width **Copy**/**Close**
  buttons, no close icon. `show()` pins until `hide()`;
  `notify()` is the one-shot form (~3 s auto-hide) and falls back
  to a system Toast when no app UI is composed (service/receiver
  contexts). The single entry point for every toast in the app
  (engine-check running state, gesture feedback, fallbacks).
  Close hides the pill only — it never cancels running work.
  **Copy confirmations never offer Copy** (2026-12-22 maintainer rule):
  `showCopy = false` hides the Copy half for confirmations like
  "Token copied" / "Endpoint URL copied" — the confirmation text is
  never the thing worth copying; Close stays.
- **`EssenciaStatusChip(label, activeDotColor?)`** — Compact tabular-mono
  status pill (`"LOCAL"`, `"SYNCING"`, `"PAIRED"`). Peer-sync status stays
  visually distinct from local capture state.
- **`EssenciaFingerprintBadge(fingerprint)`** — Monospace `abcd-ef01` pairing
  verification badge (`fontFeatureSettings = "tnum"`), copyable and high
  contrast for side-by-side desktop↔phone confirmation.
- **No yellow busy pill (2026-12-15, maintainer call superseding
  ADR-0022/0066's retention):** the former `EssenciaAiBadge`
  ("DOWNLOADING"/"EXPORTING") is removed. Busy states are a plain
  secondary status line ("Downloading… 42%", "Exporting…") plus
  progress hairline and disabled controls — one signal, no yellow
  label competing with it. Essential Yellow stays reserved for
  Execute fills, the progress hairline, the processing orbit
  border, and the composer bar.
- **`Modifier.processingOrbitBorder(active, fixedPhase?)`** —
  (`components/ProcessingBorder.kt`, ADR-0066) Glowing Essential Yellow
  comet orbiting a card's border clockwise over 3s/rev, speed-warped by
  position (`1 − k·cos` over the cycle: slow along the top, fast falling
  down the right flank). Pure arc-length rounded-rect perimeter math
  (`roundedRectPerimeterPoint`) and the sine warp are unit-tested; the
  phase is read in the draw phase only (no per-frame recomposition).
  `fixedPhase` exists solely for deterministic Paparazzi goldens. The
  layered-alpha glow is the one recorded exception to the flat-effects
  rule (no shadow/gradient/blur APIs; see the compose-design skill).
- **`EssenciaProgressBar(progress)`** — Determinate 2dp hairline progress:
  `surfaceRaised` track + Essential Yellow fill (desktop
  `download_progress_fill_style`) at the real fraction, with
  `progressBarRangeInfo` semantics. Pair with a literal %/byte readout;
  never drive it with invented numbers.
- **Voice memo player (`library/VoiceMemoPlayer.kt`)** — Desktop
  `voice_memo_player` in the inspector, below SUMMARY (ADR-0026):
  grey (`textMuted`) play/pause icon button (`ic_play`/`ic_pause`,
  48dp) flush at the left corner + mono `MM:SS / MM:SS` readout at
  the right corner, full-width seek bar in desktop geometry
  (yellow passed rail + round yellow handle, ink outline; tap/drag
  seeks, EOF pauses at the end). No duration/status cue line
  (ADR-0025). Rendered only when a file resolves locally
  (`audio_path`, else the `audio_asset` blob).
