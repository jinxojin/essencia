---
name: essencia-mobile-ui
description: >-
  Essencia Mobile UX/layout skill — mobile screen patterns, hierarchy, density,
  states, thumb zone, keyboard/insets, and restraint, adapted to the Nothing-style
  design coded in desktop design/TOKENS.toml and mobile docs/DESIGN_SYSTEM.md.
  Use with essencia-compose-design (tokens/mechanical rules) for ANY screen
  design, layout, redesign, or UI review task in android/. Triggers — mobile ui,
  redesign this screen, review my UI, layout, hierarchy, empty state, settings
  screen, capture screen, pairing flow, models screen, trash, list screen,
  keyboard covers, does this look right, make it feel native/premium.
---

# Essencia Mobile UI — Nothing-style mobile UX, adapted

This skill is the **layout/UX companion** to `essencia-compose-design`
(tokens, palettes, mechanical greps — that skill wins on all token questions).
This one answers: *what goes where on a phone screen, in what order, with what
feedback, in our visual language.* Load both before designing or reviewing
any screen. Sources adapted and restated in our own terms (no code copied):
the `mobile-design` agent skill's review/screen-pattern ideas, and official
Material Design 3 foundations (see Sources). Where generic mobile advice
conflicts with Essencia's coded design, **Essencia wins** (§0).

## §0 Nothing-style invariants (from desktop `design/TOKENS.toml` + mobile `docs/DESIGN_SYSTEM.md`)

These are already coded in both repos; never re-litigate them per screen:

- **Monochrome industrial minimalism.** Solid surface tiers
  (`background → surface → surfaceRaised`; there is no separate subtle tier
  in the token palettes) + `1.dp` hairlines carry
  all depth. Zero shadows, zero gradients, zero blur/glass — on mobile this is
  a *feature*: flatness is the signature, so hierarchy must come from
  size/weight/spacing/position, never elevation.
- **One yellow, spent once.** Essential Yellow `Execute` = the single primary
  action on a screen (max 1). Everything else is monochrome `Primary`,
  outlined `Secondary`, or transparent `Ghost`. If two actions compete, demote
  one — competing CTAs are the #1 hierarchy failure. (Yellow also carries
  non-action AI/activity meaning per desktop styles — the `EssenciaAiBadge`
  dot/label, the download progress fill, and the voice seek rail/handle,
  ADR-0022; those are state indicators, not competing actions, and don't
  count against the one-Execute budget.)
- **Red is a signal, not a color.** Signal Red only for: live-recording dot,
  error banners, permanent-destructive confirmation. Routine buttons are
  never red; soft-delete ("Move to Trash") is `Ghost`.
- **Type voice.** Display font (`Doto`) only ≥28sp, max 1/screen. Body/UI font
  for everything else; **monospace + tabular figures for every number, timer,
  timestamp, HLC, fingerprint, percentage, byte count.** Per-screen budget:
  max 2 families, max 3 sizes, max 2 weights.
- **Dot-matrix is decoration, rationed.** Desktop tokens restrict it to
  decorative headers and empty-state glyphs — never body copy, controls, or
  data rows. On mobile it may appear in `EssenciaEmptyState` or a screen
  header accent only.
- **Shape language.** Boxed cards/lists `12.dp` (`ADW_CARD_RADIUS`), modal
  sheet top corners `16.dp`, buttons `10.dp` (`AdwButton`), inputs `6.dp`,
  pills and floating dock `CircleShape`. One radius family per screen.
- **Motion.** Mobile: crisp 120–180ms ease-out, no overshoot; instant snap
  under reduced-motion. (Desktop's underdamped spring presets are desktop's
  adaptation — do not import bounciness into the phone; the *shared* rule is
  "short, purposeful, reduced-motion snaps to 0".)
- **Three palettes always.** Light / Dark / Extra Dark (OLED `#000000`).
  A screen is not done until all three render correctly.

## §1 Mobile UX laws, adapted

1. **One primary job per screen.** Name it before laying out ("capture a
   note", "choose a model pack", "confirm this fingerprint"). Rank every
   element Primary / Secondary / Tertiary. At 0.5 s, exactly one thing should
   win the eye — the primary job's control or content.
2. **Hierarchy over uniformity.** AI-default screens space everything evenly
   and style everything the same; that reads as mush. Differentiate by size,
   weight, surface tier, and *uneven* spacing: tight inside a group, wide
   between groups. Whitespace is a Nothing-style tool, not waste.
3. **Thumb zone.** Primary navigation lives in the bottom bar (our 4
   destinations — For You / Library / Search / Settings, icon + label each,
   equal-width quarters inside a floating rounded dock inset by the
   content margins; ADR-0013/0014). Frequent actions sit low or next to
   their input. Destructive actions sit out of the casual-tap path and are
   visually isolated. Top of screen is for reading (title, status), not for
   the main CTA.
4. **Touch targets are floors.** ≥48×48dp hit area (visual glyph may be
   24dp inside it), ≥8dp between adjacent targets. A 48dp button whose label
   wraps vertically because a sibling ate its row is a layout bug, not a
   font bug (see Truncation law).
5. **Density fits the job.** Capture/compose screens are low-density and
   airy — few elements, generous air. Library/models/settings are
   medium-density scan surfaces — related rows grouped, consistent rhythm,
   but still hierarchical spacing. Never densify below 48dp targets.
6. **Truncation law (learned on-device, 2026-12-11).** Every `Text` inside a
   `Row` must carry `maxLines = 1` + `TextOverflow.Ellipsis` and a weight
   (`Modifier.weight(1f, fill = false)`) or a bounded width. Buttons keep
   intrinsic width; text yields. Meta + actions that cannot coexist at phone
   width go on **separate rows** (meta row, then right-aligned actions row)
   rather than fighting in one row. Test every row with the longest real
   string (24-char HLC, "VOICE 00:27", "AI FALLBACK") at largest font scale.
7. **Every data screen ships all its states.** Loading, empty, error,
   disabled, submitting/in-flight, success — not just the happy path.
   Long operations (model download, Process, engine check, sync) must show
   honest in-flight feedback: real percentage/bytes where known, never fake
   progress; the triggering button must show busy/disabled to prevent
   double-submit. Screen errors float via `AppToasts` (copyable +
   dismissible); modal-trapped errors render a dismissible
   `EssenciaBanner` inside the modal sheet. Automatic
   processing (ADR-0010) enqueues on capture completion and drains
   sequentially in the foreground — the busy state is the same per-note
   "Processing…" treatment, and a queued-but-not-started capture must
   never look finished.
8. **Keyboard & insets are layout, not afterthoughts.** The scaffold handles
   status/nav insets; any screen with a text field must apply IME padding so
   the field, its submit action, and the list scroll position stay visible
   with the keyboard open. The primary form action sits adjacent to its
   field (so it survives the keyboard), not pinned behind it.
9. **Permissions in context.** Prime → request → handle denied → graceful
   fallback, at the moment of need (voice recorder pattern). Never request
   on launch; never dead-end a denied user — capture must still work without
   the mic/camera.
10. **Feedback without decoration.** Pressed states via opacity/surface-tier
    change (no shadow bloom). State changes animate 120–180ms; every enter
    has an exit; reduced-motion snaps instantly. Processing completion
    is silent (ADR-0067): the orbiting border stops and the result
    lands on the card — never a "Processed (…, n task(s) created)"
    banner restating it. Clipboard capture (ADR-0089) and trashing
    a capture are likewise silent (maintainer request 2026-12-13):
    the suggestion/card disappearing is the confirmation, errors
    still surface. Notices are reserved for other direct user
    actions (saved/shared) and invisible degradations (CPU-gate
    fallback); the scaffold banner carries a dismiss X because its
    notices are never auto-cleared (ADR-0068).
11. **Restraint pass.** Nothing on screen that didn't earn its place: no
    decorative icons in rows that scan as text, no card-per-list-row
    inflation (a list of captures is rows in one surface or lightly separated
    cards — pick one rhythm per screen), no dot-matrix in data, no second
    accent. When in doubt, remove an element, a size, or a spacer.
12. **Copy is design content (integrated Anthropic `frontend-design`,
    Apache-2.0).** Words exist to make the screen easier to use — one job
    per text element, written with the same intentionality as spacing.
    Name things as users understand them, never by internals
    ("Sync images", not "blob phase"). CTAs use active voice and say
    exactly what happens ("Download and install", "Check for updates" —
    never "Submit"/"OK"), and an action keeps the same verb through its
    flow (the button, the busy state, and the confirmation all say the
    same word — signposting is how users learn). Errors explain what
    went wrong *and* the direction to fix it, in the interface's voice:
    no apologies, nothing vague ("Install permission missing — grant
    Allow installs above, then retry", never "Something went wrong").
    An empty screen is an invitation to act, not mood text. Sentence
    case, plain verbs, no filler; placeholder and demo strings get the
    same care as shipped copy.

## §2 Essencia screen patterns

Anatomy top→bottom. Match new screens to the nearest pattern; reuse
`components/` primitives (`AdwBoxedList`, `AdwRowContainer`, `AdwButton`,
`EssenciaPill`, `AppToasts`, `EssenciaStatusChip`, `EssenciaEmptyState`,
`EssenciaModalSheet`). Library has no `"All"` pill: unfiltered is the
default, and tapping an active kind pill toggles it off.

- **App scaffold.** No app/device header and no per-tab title headers
  (ADR-0018) — the dock tab names the screen; content starts at the top
  (banners/recording chrome appear when active) → bottom bar (For You /
  Library / Search / Settings,
  bundled vector icons + labels; selected = monochrome inversion pill —
  `textPrimary` fill stretching its full segment, `background`-colored
  icon/label — per `components/BottomBar.kt`). 4 destinations, all one tap
  away, labels always visible. Layout law (ADR-0014, superseding ADR-0013's
  flush-bar section): the bar is a floating stadium dock — detached from
  all screen edges by token margins (sides aligned with the content
  margins), `surfaceRaised` fill + `1.dp` hairline border, zero shadow —
  with each tab owning an equal weighted quarter and a fully rounded
  selected pill. Placement law (ADR-0015, superseding ADR-0014): the dock
  is a true overlay pinned to the bottom on top of the scrolling content —
  transparent outside the stadium, so content shows behind/around it (no
  background band blocking content) — and it deliberately does NOT rise
  when the keyboard is shown: IME padding goes on the content column only
  (fields stay above the IME), the dock stays put and is covered while
  typing. Every scroll surface carries 80dp bottom clearance
  (`xxxl + xl` tokens) so last items scroll clear above the dock. Tab
  selection is tap or drag-scrub: press anywhere on the dock and slide —
  finger position across the equal quarters selects live, in addition to
  per-tab taps (§1.3 thumb-zone target). **Search exception (ADR-0016):**
  while search is active on the Search tab, the dock transforms into the
  search input (back arrow + shared query field + clear-X) and the
  scaffold gives it `imePadding` in that mode only, so it rises above the
  keyboard; activation is tap-to-Search or a drag that *ends* on Search
  (never scrub-through — transforming mid-drag would kill the gesture),
  and leaving the tab / back-arrow / system Back restores the pinned tab
  dock. Every other tab and field keeps the pinned, IME-ignoring dock.
- **For You (home).** One job: the welcoming summary — hero, then
  pending tasks partitioned by due date and nothing else (ADR-0017,
  ADR-0070): pending-tasks hero (big count + "pending tasks" once —
  no duplicate label above it; overdue line when any) → **6** filter pills
  (`Overdue`, `Today`, `Tomorrow`, `Future`, `No date`, `Past`) → OVERDUE
  TASKS (due yesterday and earlier; only when any) → TODAY'S TASKS
  (open tasks due today, always rendered with its empty state) →
  UPCOMING TASKS (due tomorrow and later; only when any) → NO DATE
  (undated open tasks; only when any). EVENTS is
  discarded — no events surface on this tab. Rows: checkbox toggle +
  title → source-capture inspector + live-derived due label
  (ADR-0069).
  There is NO in-app capture on this tab — capturing is only via the
  ADR-0012 shortcut/hotkey accessibles and share intents, whose intake
  and recorder are scaffold-owned (`home/CaptureProcessor.kt`); while
  recording, the scaffold shows global dot + timer + Stop chrome on
  every tab. Derivation rules (pending + overdue/today/upcoming date
  partitions, ADR-0070) live in `home/ForYouData.kt`; due labels
  derive live from `due_at` (ADR-0069). Auto-processing (ADR-0010) still drains in the
  foreground; engine pre-warm/unload (ADR-0011) keys on processing/
  recording activity, not tab composition.
- **Library.** Compact filter pills with live counts (All / NOTE / IMAGE /
  VOICE…; `compact` pill form — 36dp visual in a 48dp hit area) over a
  2-column staggered masonry of desktop cards. Cards carry no kind
  label and no voice-memo row (form is evident from image/voice/text
  content; duration/playback live in the inspector, ADR-0024); the
  meta stamp sits at the right of the title row — capture time
  (`HH:mm`) within 24h, else date (`d MMM`), ADR-0023. Tap a card →
  inspector sheet. The `Tape` pill sits inline in the filter row
  (after the kind pills, before Collections/Trash; mutually exclusive
  with All/kind/Collections/Trash) and filters the invariant tape tag
  (canonical `tape`, legacy `meeting` read-compat, Tape Mode slice 3);
  its badge carries the workspace-wide `meetingNoteCount` (both
  spellings) and `meetingsComplete` stops pagination on the store
  count, never loaded
  pages. A floating Secondary button (BottomCenter, `xxxl + lg` bottom
  inset) reads **Open tape** while a session runs, **Record a tape**
  when idle — both open the sheet, and the idle tap arms the
  sheet's one-shot autostart so the session begins the moment the sheet
  opens (ADR-0111 Slice 5 + 2026-12-28 handout; the home stays
  capture-free per ADR-0017).
- **Search & Ask Vault.** Floating `Search | Ask Vault` segmented capsule
  above the dock; no in-content search field — the dock's search-input mode
  holds the one shared query field (ADR-0016; scaffold-owned, live filtering
  over title/body/summary/transcript/tags plus semantic/Ask Vault when the
  embedding model is installed); recent captures when the query is
  empty, result rows when querying; tap → inspector. Ask source pills add
  ` · MM:SS` when a tape excerpt anchored a seek — the tap opens the
  inspector player at that moment (ADR-0113). Rows mirror the
  Library card anatomy (ADR-0030): body SemiBold `textPrimary` title with
  the time-within-24h/date stamp mono at the title's right, no kind
  prefix (ADR-0023), preview below hugging content, truncated to
  exactly one line (ADR-0034/0036).
- **Settings (grouped menu → drill-down, desktop settings anatomy,
  visual overhaul ADR-0028).** Root = two grouped panels under mono
  section labels (`PREFERENCES`: Appearance / Local Models / Capture;
  `DEVICE & DATA`: Storage / Sync / Local API / About); each row is tall (≥64dp)
  with a 48dp `surfaceRaised` icon tile, body semibold title (same tier
  as capture card titles, ADR-0030 — Settings keeps its airy spacing but
  no longer types a tier louder than the app), one-line subtitle, a live
  trailing current value in tabular mono (theme, Auto/Manual, On/Off,
  total bytes, paired count, version) and chevron, hairlines inset past
  the tile. Selecting a row swaps to a back header (arrow in a raised
  tile + "Settings" body semibold + mono uppercase group label stacked
  under it; Android system-back returns to the root too) above that
  group's cards — one section per card, `lg` card padding/gaps, one job
  per page, no long all-groups scroll. Inside detail pages: section
  titles are body semibold, descriptions run full width under the title
  (never squeezed beside a switch — switch rows are title + switch,
  description below), actions are full-width buttons, mono readouts
  (bench, device id, ADB) sit in raised copyable sub-panels, and
  breakdowns (storage bytes) are label-left / tabular-mono-right rows
  with hairlines; Storage also carries the Backup card (desktop-style
  workspace export via SAF, ADR-0036). Root menu rows have no vertical
  padding (56dp min) so the panel's uniform `md` inset matches on all
  sides, and divider-adjacent spacers are `lg`, not `xl` (ADR-0036
  tightening). Live state only (paired devices, bench summary, byte
  sizes in tabular mono). Trash and Pairing stay scaffold-level
  sub-screens opened from the Storage / Sync detail pages; Models is
  embedded inline in the Local Models detail page (ADR-0029). The Sync
  detail page orders cards Paired devices → Sync options → Vault key →
  This device (Sync problems only when non-empty). The Paired devices
  group keeps a persistent last-sync readout (Slice 7a/F2): concise
  summary ("Synced", "Failed · …") in error color while failed, plain
  after a success, plus a monospace tabular `yyyy-MM-dd HH:mm` stamp;
  `SyncStateHolder.recordOutcome` feeds manual and silent auto sessions
  and persists across restarts. Sync options reads Sync images, Sync
  audio (subtitle "Voice notes and Tapes."), Allow relay (VPN & 5G)
  (subtitle "Encrypted relay for VPN or mobile data."), and Background
  Wi-Fi sync. The Vault key group (ADR-0110 §6.3) uses three calm
  AdwActionRows with compact trailing Secondary buttons — Export key /
  "Save an encrypted key file offline." / Export, Restore key / "Load a
  saved key file." / Restore, and Rotate key / "Create a new key and
  unpair other devices." / Rotate. Those launch the existing export
  passphrase sheet (live core entropy meter, SAF `.essencia-key` write),
  restore flow (passphrase sheet, then direct adopt on an empty vault or
  the ADR-0090 merge/erase choice), and rotate flow (two-step destructive
  confirmation carrying the invariant-3 caveat, then re-seal +
  paired-device removal + a fresh-export offer). Onboarding Step 3
  carries the same restore entry for the fresh-install path.
  The Local Models
  root glyph is the engine glyph (`ic_engine`); Appearance theme pills are equal
  weighted thirds across the card. The Local Models card carries three
  switches: "Process captures automatically", "Warm engine on
  capture" (gesture-decision pre-warm, default on, ADR-0033), and
  "Keep AI engine always on" (disables the 120 s idle unload while
  the process lives, default off, ADR-0034), followed by the
  "Engine configuration" advanced dropdown (ADR-0084/0085:
  collapsed by default behind the standard chevron header with
  mono "Advanced"/"Customized" status; expanded: extra prompt
  instructions appended to the built-in prompt, context
  Auto/8,192/16,384, reply length, temperature — all defaulting
  to the previous compiled-in values; performance stays with
  Engine check). The
  Capture detail is four ordered blocks (ADR-0084): Accessibility
  service status → "Essential Key presses" card (ADR-0037/0038) →
  one grouped "Other capture methods" card (volume shortcut,
  hold-to-talk, Clipboard suggestions (ADR-0089: foreground-only
  probe on open, scaffold CLIPBOARD DETECTED banner with
  Capture-to-library Secondary / Dismiss Ghost, never a second
  Execute), Assistant action, Default assistant app — subtitle
  points at the Digital assistant "Use screenshot" toggle so
  power-button capture grabs screenshots without Accessibility —
  capture notification, subtitle "Text, Voice, and Tape
  shortcuts." naming the shade actions) → the
  optional Nothing-only "Single press" section last (direct App
  info path first; Intelligence toolkit only as an explained
  optional alternative; ADB last under Advanced). Single /
  press and hold / double / triple each assignable to Text
  (standalone composer activity on the saved screenshot) / Voice
  (recording attached to the screenshot capture) / Open Essencia /
  None, single also "Assistant action". Selector labels omit
  "Screenshot" (Text/Voice/Open) to save space; functions still
  screenshot first. Text/Voice open the composer activity directly
  (ADR-0039) — never the full app — presented Nothing-style
  (ADR-0049): a fullscreen black window (ExtraDark token in every
  palette; the screenshot is pre-decoded before frame 1 and
  drawn ONCE into a SurfaceView that the springs transform —
  SurfaceFlinger scales the surface (the in-app equivalent of
  Nothing's shell-transition leash), crop overlay as a sibling
  layer under the same transform; never animate a full-res
  Compose Image per frame; surface translation goes through
  layout offset (graphicsLayer translation is unreliable for
  SurfaceView placement), corners clip at the 38dp display
  radius (screenshot corner-fill), and the cancel handoff fades
  via WINDOW alpha over the last 10% (layer fades only expose
  the black window bg; the surface otherwise flashes a doubled
  teardown frame) — ADR-0060. For screenshot entries the live system bars are hidden for the whole
  presentation (both — Nothing OS ignores a status-only hide;
  applied on window-focus gain, pre-attach hides are no-ops) —
  the screenshot carries its own frozen bar, so a visible live
  bar doubles it and swaps jankily at finish; transient swipe
  reveals them, system restores them on finish; composer layout
  ignores live bar insets entirely (fixed sm top, IME-only
  bottom) so the hide animation can't resize the fit rect
  mid-shrink — ADR-0058/0059). Shade-entry unification
   (2027-01-01, PR #20): the capture notification actions
   (Text / Voice / Tape) and the capture QS tile are activity
   `PendingIntent`s routed through `ShortcutTrampolineActivity`,
   so the shade collapses on tap; the old broadcast receiver is
   gone. With Accessibility on, the trampoline dismisses the
   shade, waits `SHADE_SETTLE_DELAY_MS` (420 ms), then
   screenshots the app behind with the outline wrapping from the
   top edge (`OutlineOrigin.TOP_CENTER`); with it off, the
   translucent composer opens with the same top-edge wrap.
   No-image composer entries keep the live status/navigation bars
   (bar icons follow the palette) and play the decoupled
   `NoImageOutlineOverlay` — 260 ms wrap, dock released at the
   midpoint, 260–480 ms dissolve — over the live screen; the
   fullscreen black presentation above (ADR-0049/0058) is the
   screenshot entry only. The notification body tap opens
   Essencia (request code 0); the Tape action focuses the live
   session and starts autostart only when none is active; action
   codes 10/11/12 stay pinned by `ArchitectureRulesTest` /
   `CaptureNotificationTest`. Voice mode carries a compact
  **Tape Mode** pill directly above the dock (idle composer only):
  tap disarms hold-to-talk, seeds the in-flight recording into
  `MeetingRecorderService` via `ACTION_START_SEEDED` with zero lost
  words (the `handedOff` latch protects the seed from dispose/late
  starts), deletes the temp screenshot, and opens the app's tape
  sheet with autostart off (ADR-0111 Slice 6)
  where the captured screen shrinks in (Animatable spring
  from full-coverage scale to its inset fit; the dock glides up
  only once the shrink passes its midpoint, not at t=0, and the
  yellow crop border thins to zero as the image expands back to
  the screen rect on cancel — ADR-0057;
  on send the whole presentation slides right off-screen before
  finishing — ADR-0051; on cancel the SAME spring plays the entry
  backwards — image expands with a translation correction so it
  lands pixel-aligned on the live screen (no end-of-cancel snap),
  dock glides down, then finish; Back is routed into the content
  for this and ignored while saving — ADR-0055/0056; animatables
  are read in the draw phase (graphicsLayer), never in
  composition, or entry recomposes per frame and lags — ADR-0056)
  to a croppable image on black — drag corners/inside/
  outside to crop (dim regions partition without overlap; dragged
  edges stick at image/minimum limits, ADR-0050); the capture is
  saved only on send from the service's temp file (dismiss
  discards it; blank-text send saves the image alone — ADR-0052); a touched crop is baked into that first save so AI processes just that region —
  with the floating dock (ADR-0046) underneath it: a surfaceRaised stadium
  detached by the search dock's token margins (md sides, sm below)
  with a 1.dp essential-yellow border. The field blends into the
  dock (same surfaceRaised fill and border in EVERY state — no
  grey highlight while typing, never the blue focus ring;
  ADR-0062/0063, superseding ADR-0054's focus hairline) and its
  placeholder baseline matches typed text (trimmed line-height/
  font-padding in EssenciaTextField, ADR-0063); selection
  colours are tokenised everywhere (ADR-0054). Keyboard-open and
  -closed leave the image area pixel-identical (fixed
  configuration-derived height, top-anchored overlay; the dock
  alone rides the resized window bottom up — ADR-0063). The shrunk image IS the
  preview (superseding ADR-0041's no-preview sheet over the live
  app); dismissal is Back/send (fullscreen window, no tap-outside).
  No "Screenshot saved" toast on capture (error toasts remain).
  Text/Voice sheets are the same height (ADR-0041) — and the same
  64dp height as the search dock, single centred 56dp row
  (ADR-0047). Inside, it is a message row (ADR-0042): no
  header, no Cancel — mode toggle (mic glyph / chunky-key
  keyboard glyph, ADR-0064) at the left
  switching text ↔ voice in-sheet (draft text survives the round
  trip; leaving voice discards the recording), field/timer in the
  middle, one yellow send icon button at the right (text: save;
  voice: stop + attach). Voice entries begun while a key is held
  (Essential/volume hold, power assistant) are hold-to-talk when
  Settings > Capture "Hold to talk" is on (default, ADR-0065):
  lifting that key submits through the same send path via the
  latched `PushToTalk` session; tap-entry voice (double/single,
  notification) and in-sheet text→voice switches always tap-send,
  and text entries never arm. While recording, the middle shows the
  desktop-pattern level meter (ADR-0048/0053): mono timer + 12
  yellow square segments (sharp corners, desktop-style) lit by
  normalised RMS at 3× display gain (`ceil(min(level×3,1) × 12)`,
  ADR-0064;
  recorder itself stays no-gain, ADR-0055), spring-smoothed, no hint label,
  replacing the old red dot (the scaffold's standalone-voice chrome
  keeps its red dot — recorded divergence). The window itself
  appears instantly (FLAG_ACTIVITY_NO_ANIMATION stops OEM shell
  transitions like Nothing's AppZoomOut animating the window's
  black pre-first-frame surface — ADR-0044); the shrink is an
  in-window spring, not a window transition. There is no
  plain-screenshot or
  plain-voice gesture action; single row disabled until Essential
  Space is freed. Legacy stored values normalize on read.
  Destructive/unpair actions isolated at the group's end or in a confirm
  sheet. Theme follows the system by default (persisted
  System/Light/Dark + Extra Dark choice in the Appearance detail).
- **Models (download manager, embedded in Settings > Local Models,
  ADR-0029; updated post-v0.6.4 and Pass 1.7).** The page renders the
  models inside the detail scroll (no own back/scroll chrome): the Models
  group holds **Text/Vision model** (Lite `Qwen3.5-0.8B Q6_K` on
  `llama.cpp` / Standard `Gemma 4 E2B` `.litertlm` on `LiteRT-LM` / custom
  file tiers; engine derived from file extension), **Speech recognition**
  (Whisper), **Semantic search** (`multilingual-e5-small-q8`), and
  **Speaker models** (Pyannote 3.0 + WeSpeaker ~32 MB built-in pair, or
  Custom ONNX: pure-selection picker sheet — "Select speaker model" title,
  Installed section (built-in row + one `speakerCustomSummary` custom row,
  both select-and-dismiss), Available-to-download section when the pair is
  missing (select + download + dismiss), then Ghost
  `Import segmentation/embedding model (.onnx)` footer (dismiss-then-
  hoisted-SAF) + 256-dim caption; all delete/remove chrome lives only in
  Manage model files, 2026-12-31 cleanup + Handout 1 Part 1 restructure).
  Then **Engine check &
  diagnostics** (Run check + Details +
  Engine configuration advanced dropdown, ADR-0084/0085), and **Manage
  model files** (imported and built-in files list, sizes,
  confirmation-gated delete). Real bytes and progress bars only; ADR-0083
  density rhythm (`md` pad/gaps, `sm`+hairline+`sm` dividers, `smd`
  header→control).
- **Settings > Tape (Pass 1.7; dedup 2026-12-31).** Four compact groups:
  `Speaker separation` (`Identify speakers`; when no speaker pair
  resolves, the page's only compact `Speaker models required` + Ghost
  `Local Models` jump), `Default tape type` (pills directly in the
  group), `Your voice` (owns the self profile: `displayName · N sample(s)`
  header with Rename/Forget, then stacked full-width Secondary/Ghost
  buttons `Enroll from voice notes` / `Record 10s voice sample`, or
  re-enroll / `Record 10s sample again`; missing models show quiet
  captions `Requires speaker models.` / `Install speaker models to
  re-enroll.`, never a second Local Models button), and `Saved voices`
  (non-self profiles only, no You pill; `No saved voices yet.` /
  `No other saved voices yet.` when empty). The sample sheet title is
  `Record 10s sample` with instruction `Read any sentence for 10 seconds
  (minimum 6 seconds).`. Speaker model download/import lives only in Local
  Models.
- **Filter pill rails (Pass 1.7).** For You and Library filter pills sit in
  a hoisted `rememberScrollState()` rail with
  `horizontalBleed(EssenciaSpacing.md)` →
  `horizontalScrollEdgeFade(filterScrollState)` →
  `horizontalScroll(filterScrollState)` → horizontal padding; the fade
  reads scroll state only in the draw phase. `EssenciaCollapsingSection`
  clips vertically with `clipRect` (horizontal bounds overscan) so the
  bled rail is never cut at the column edges.
- **Pairing (wizard; full-screen swap from Settings > Sync,
  ADR-0035).** Settings back header (`EssenciaBackHeader`, "SYNC") +
  section cards: SHOW CODE (centered QR + fingerprint badge +
  compare copy), SCAN (full-width Primary), PAIRED DEVICES (peer
  cards, Unpair `Destructive`); fingerprint confirm dialog (mono,
  side-by-side comparable) is the gate — never auto-advance past it;
  errors copyable banners. System Back returns to Settings > Sync
  (scanner/dialog consume Back first while up).
- **Trash (list + confirm; full-screen swap from Settings >
  Storage, ADR-0035).** Same back header ("STORAGE"); cards mirror
  Library/Search anatomy (SemiBold title + mono stamp, hug-content
  preview): Restore (`Secondary`) + "Delete forever" (`Destructive`)
  right-aligned, delete only via `EssenciaModalSheet` confirm
  pointed at the consequence; failures surface in an error banner.
  Empty = `EssenciaEmptyState`. System Back returns to Settings >
  Storage.
- **Detail/inspector.** `CaptureInspectorSheet` (bottom sheet, opened by
  tapping a card in For You / Library / Search): title row with the
  date stamp at its right, no kind header and no AI-processing
  label — while processing, the Library card's border turns yellow
  with a glowing comet circling it clockwise (slow at the top, fast
  falling down the right flank; ADR-0066) and the inspector shows
  its processing telemetry strip card (`EssenciaProcessingCard`:
  stage verb + tabular counter + honest hairline + calm monochrome
  Stop; calm static yellow-tinted 1dp border — the hairline is the
  single motion cue inside the card),
  image/voice cue (image tap → full-screen viewer: pinch zoom
  1–5×, drag pan clamped to the image edges, double-tap toggles
  fit/2.5×, back arrow or system Back closes; voice → inline player
  below the summary text with grey play/pause icon flush-left + mono
  `MM:SS / MM:SS` hugging the right corner, clustered tight above
  the desktop-geometry yellow seek bar when a file resolves
  locally — for ANY capture kind with playable audio, incl.
  screenshot+voice combos (ADR-0052; was gated on kind=="voice"
  and hid combo players entirely), no cue line,
   ADR-0022/0025/0026/0027), Pass 1.4 (2026-12-30): full mode is a
   symmetrical 3-zone row — mono `MM:SS` elapsed far-left,
   `[-10s] [Play/Pause] [+10s]` dead-center, mono `MM:SS` total
   far-right — and the Ask tab auto-switches to the 1-row compact
   mini-player (play/pause + weighted seek rail + `MM:SS / MM:SS`)
   without interrupting playback; the `Overview | Ask` capsule shares
   one row with the compact `Clear` text pill + `Ask Vault →`
   handoff (Ask tab only), the Ask-tab title clamps to one line, and
   the Ask tab's citation rail is full-bleed via
   `Modifier.horizontalBleed`; Pass 1.5 (2026-12-30): the rails also
   carry `Modifier.horizontalScrollEdgeFade` (draw-phase edge fade only
   while scrollable), the full player tightens the seek rail to
   22.dp flush against the 36dp controls row and the Ask-tab mini-player
   left-aligns its play glyph on the sheet's left axis, one hoisted
   `Overview | Ask` capsule row persists across tab switches with
   `Clear` + `Ask Vault →` separated by `sm` + a 1.dp divider, the
   on-sheet user bubble lifts via `textPrimary` @ 0.08 + `dividerStrong`
   @ 0.35 hairline, and Ask Vault's `Clear` is the same calm muted text
   pill); Pass 1.6 (2026-12-30): Ask Vault's top canvas is pure (no top
   `Clear` row — the conversation starts at the top of the screen), a
   floating `[New]` stadium pill (`New chat`) slides left of
   `Search | Ask Vault` only while the Ask session holds a chat (gap
   inside the AnimatedVisibility block, no outer `spacedBy`), quiet
   under-answer `Copy`/`Share` icon actions (existing
   `UiIcon.Copy`/`Check`/`ShareUpload`) sit under the newest citation
   rail or newest settled answer and under older settled turns, the
   inspector row renames `Clear` to `New` (`New chat`) with the same
   `AskAnswerActions` placement, and Desktop `tape_ask_tab` matches with
   `New` + quiet under-citation `Copy` (no Share)),
  summary text (no header, ADR-0027),
  body-or-transcript text (no header) — or, while editing
  (ADR-0086), Title/Body fields with Save (Primary) / Cancel
  (Ghost) replacing the actions row,
  extracted-link rows (mono `domain — title` + URL, tap opens),
  tag chips (wrapping FlowRow, no header, ADR-0027; tap opens
  Search prefilled with the tag), linked-task rows (48dp
  checkbox toggle + live due label, × deletes the tombstone),
  manual collection
  pills, read-only smart rows (`rule · N live`, member SemiBold;
  all counts/memberships from core `inspector_context`, never a
  loaded page — ADR-0086), then the compact single-row action bar:
  leading split button **`[ Process | ▾ ]`** (`Execute` Essential Yellow,
  the sheet's one Execute) for incomplete/fallback captures or calm
  monochrome `Secondary` **`[ Reprocess | ▾ ]`** for completed captures
  (never yellow), followed by compact `48.dp` `AdwIconButton`s for
  **Edit** (`UiIcon.Edit`), **Share** (`UiIcon.ShareUpload`), and
  trailing **Move to Trash** (`UiIcon.Delete`, calm monochrome — never
  red on rest). Tapping **`▾`** opens the one-time **Processing options**
  sheet (engine override, conditional **Re-transcribe audio** switch,
  conditional **Tape type** pills; never mutates `Settings > Local
  Models`). While queued or processing, the telemetry strip card
  (`EssenciaProcessingCard`, 2027-01-01) replaces the action row —
  stage verb + tabular counter + honest hairline + calm monochrome
  Stop; calm static yellow-tinted 1dp border — the hairline is the
  single motion cue inside the card; Stop cancels cooperatively and
  discards late output without wiping a previously completed capture.
  No section header over the meta/body blocks, no HLC id line,
  and no standing AI-status chip (ADR-0020) — processing state shows
  as the card's orbiting yellow border (ADR-0066; the "AI PROCESSING"
  badge is retired — `EssenciaAiBadge` remains for DOWNLOADING/
  EXPORTING only) and the inspector's telemetry strip card.
  Don't invent a second detail anatomy.
- **Tape recording (ADR-0111 Phase 1 Slice B, slice 3 rebrand).**
  `MeetingRecorderSheet` (bottom sheet from the Library `Tape` pill or
  the recording notification): single-line header ("Tape" + live state
  — Signal Red dot + "Recording" ONLY while actively recording, muted
  dot + "Paused" while paused), the `EssenciaTapeDeck` telemetry card
  (pack-aware twin 48dp reels — Minimal Ring for Classic, Dot Matrix
  for Dot Matrix — 26 RPM supply / 1.12x take-up, 180ms spin-up /
  250ms coast inertia; top-anchored [Play/Pause] + tabular-mono `MM:SS`
  transport; 12-square level meter below; Essential Yellow cue bridge
  + reel glow pulsing per dropped marker through a decoupled
  MarkerGlowEnvelope — 50ms attack / 750ms exit; an in-sheet + tap
  fires the pulse on the tap frame), the always-visible MARKERS card
  (count + slot-0 `[ + ]` add pill + read-only mono `MM:SS` pills in a
  wrapping FlowRow — the middle Pause/Add-marker row and boxed marker
  list are retired),
  Idle "Start recording" and live "Save" are the sheet's `Execute`
  (mutually exclusive — one per state), Discard `Ghost` behind a
  confirm sheet whose destructive button arms after a 3-second count.
  Closing the
  sheet never stops a
  live session (foreground service + notification actions keep it);
  a killed process leaves the draft for the floating orphaned-draft
  recovery banner (Save repairs the WAV header + sidecar markers,
  Discard deletes both). The inspector adds tappable `[MM:SS]` marker
  rows (48dp, TalkBack "Jump to MM:SS") that seek the voice player
  (pre-prepare taps queue until prepare lands) and
  a polled stage line (Transcribing/Classifying/Summarizing/Assembling
  + counter).
  Wake locks stay scoped to the active recording only (§1 battery law).
  Fast entries (ADR-0111 addendum; slice-3 labels read **Tape** while the
  `Meeting*` IDs stay internal): QS `MeetingTileService` mirrors
  active/paused state and autostarts once; the 2x2 Meeting widget keeps
  the Signal Red dot recording-only, a live Chronometer while recording
  and a frozen `MM:SS Paused` readout while paused, plural-aware marker
  count, and Add marker/Pause/Stop pills (Stop saves and deletes the
  draft); an idle header tap starts recording, a live one reopens the
  sheet; every widget color is a resource (ADR-0097). The Essential
  Key `meeting` gesture drops a pure-timestamp marker when a session
  runs, else launches with the one-shot `EXTRA_MEETING_AUTOSTART`.

## §3 Anti-patterns (scan every screen; zero hits to ship)

- Evenly spaced, evenly styled everything (no hierarchy).
- >1 `Execute` yellow, or yellow on a non-primary action.
- Red on anything routine; red used as decoration.
- A `Row` where text can crowd out a button (Truncation law violation).
- Happy-path-only screens; long ops with no busy state or double-submit open.
- Fake/indeterminate progress where real bytes/% are known; fake sync/AI state.
- Keyboard covering the field's action or the bottom bar with no IME handling.
- Tiny tappable text/links under 48dp; adjacent targets <8dp apart.
- Card-per-row inflation turning a scannable list into a stack of boxes.
- Dot-matrix or display font in body/data/controls.
- Raw jargon in headers (ids are mono *meta*, never the headline).
- Templated chrome: eyebrow label over every block, `→`-suffixed
  buttons, single-word headline accents, identical shadowed cards
  (§0/essencia-compose-design intentional-direction rules); vague
  CTAs ("Submit", "OK") or verbs that change mid-flow (§1.12).
- Fixed heights that break at largest font scale; long strings untested.
- RemoteViews colors set as recorded actions with baked-in ints:
  they never re-resolve on a device theme flip (widgets stuck on
  first render). Widget theming lives in resources
  (`@color/widget_*` + `values-night`, `drawable-night`) so the
  launcher re-resolves it (ADR-0097).
- Transparent-fill assumptions for launcher shortcut icons: the
  launcher backgrounds transparent glyphs with its own white circle
  in both modes and shrinks plain PNG tiles inside it. Dark-mode
  shortcuts need adaptive icons (background layer fills the mask;
  foreground fraction sized from device screenshots — this launcher
  renders foregrounds above their canvas fraction).
- Launch-task interference: a trampoline activity sharing
  EssenciaActivity's affinity brings the full app task forward under
  the composer (and reveals it on finish), and a plain `NEW_TASK`
  to a live task is task-to-front with no launch-bounds morph.
  Trampolines get their own `taskAffinity`; morph-from-widget
  entries launch fresh (`CLEAR_TASK`).

## §4 Review mode

Trigger: "review this screen", "is this UI right?", "fix the design issues".
Audit the target files against §0–§3 and report, most severe first, one per
line, no praise inflation:

```
path:line — severity — problem. fix.
```

Severity: 🔴 critical (broken/inaccessible/data-loss risk) · 🟠 major
(guideline violation users will hit) · 🟡 minor (polish). Fix only when
asked; keep fixes inside project conventions. End by restating the top 1–3
changes that matter most.

Audit checklist (condensed): targets ≥48dp & ≥8dp apart · thumb-zone
placement · tokens only (no literals; run the `essencia-compose-design`
greps) · contrast in all 3 palettes · insets + IME · all states present ·
truncation law at max string/font scale · one yellow/one job · TalkBack
labels & focus order · reduced-motion respected · long-content/empty-list
proof.

## §5 Pre-completion checklist

- [ ] Both skills applied: tokens/mechanical (`essencia-compose-design`
      greps return 0) and this skill's laws/patterns.
- [ ] Gradle gate green: `assembleDebug lintDebug testDebugUnitTest` and
      `:app:verifyPaparazziDebug` (ADR-0009 goldens; re-record deliberately
      with `:app:recordPaparazziDebug` and eyeball the PNG diffs).
- [ ] Verified by evidence: screenshots in Dark (and Light/Extra Dark when
      theme tokens change), keyboard open + closed, empty + filled states,
      longest real strings, largest font scale spot-check.
- [ ] Honest state: every number/status on screen is live (bytes, %, bench,
      sync), errors copyable, no fabricated capability.
- [ ] Restraint: one job, one yellow, ≤3 type sizes, whitespace intentional.

## §6 Known gaps — 2026-12-11 device-session snapshot

From the on-device session (`docs/DEVICE_TEST_2026-12-11.md`); re-check
before citing as current:

- Historical note: the 2026-12-11 `HomeScreen.kt` / `ModelsScreen.kt` files
  have since been replaced by `home/ForYouScreen.kt`, `library/LibraryScreen.kt`,
  `setup/SettingsLocalModelsPage.kt`, `setup/EngineConfigurationSection.kt`,
  `ScaffoldBanners.kt`, and `search/CoreAskVaultBackend.kt`.
- Capture notes list now owns remaining height (`LazyColumn` `weight(1f)`)
  instead of leaving a void below it. `trash/TrashScreen.kt` actions row
  gained button separation. Both build-verified; device re-check pending.
- Full-surface pass (2026-12-11, ADR-0009 goldens judging): `Ghost` buttons
  are truly transparent now (were solid background pills competing with
  Primary); documented-but-missing `EssenciaFingerprintBadge` implemented
  and used in Pairing (incl. confirm dialog); new `EssenciaProgressBar`
  hairline used by Models downloads; Pairing rebuilt on primitives
  (section labels SHOW CODE/SCAN/PAIRED DEVICES, banner messages, card peer
  rows, Destructive Unpair); bottom-bar selected tab uses monochrome
  inversion (golden-verified); Models pack action is the one Primary,
  per-model downloads demoted to Secondary; Settings sync actions
  full-width; Trash cards match NoteCard rhythm (bounded title/body,
  summary line, right-aligned actions); Trash tab shows the startup-error
  banner instead of dead text when the workspace failed to open.
  On-device re-verification pending reconnect.
- **ADR-0010 automatic processing implemented** (2026-12-11): persistent
  foreground queue (`capture/AutoProcessQueue.kt`, JVM-tested), shared
  `processNote` for manual+auto, opt-out switch in Models (new
  `EssenciaSwitch`). Voice manual Process reported working on-device by
  the maintainer. Pre-warm implemented under ADR-0011 (resident caches,
  host-spike proven); automatic text/voice runs on device are the
  follow-up verification.

- **Mobile best-practices audit (2026-12-14, designstudiouiux 18
  practices):** converged already (thumb-reach dock, 48dp targets,
  shallow labeled nav, in-context permissions, designed empty/
  error states, speed-by-local-first). Fixed from it: computed
  contrast audit found `textMuted` at 2.6–3.5:1 in all palettes —
  informational text (stamps, captions, section labels,
  placeholders, field labels) now uses `textSecondary` (≥4.5:1
  everywhere); `textMuted` remains only for disabled states,
  decorative tints, and switch tracks. Known exception: the
  frozen dock's unselected tabs still use `textMuted` (dock is
  finished/frozen by maintainer call — revisit when unfrozen).
  Recorded divergences: ExtraDark pure-black OLED vs "dark grays
  not pure black" (deliberate product choice); AI output unlabeled
  in the inspector per ADR-0020 vs "label AI content" advice
  (edit = title/body edit, undo = reprocess/trash exist; no
  report-incorrect affordance); account deletion N/A local-first
  (erase-on-pair + delete-forever are the equivalents).
- **Mobile App UX Principles audit (2026-12-14, Griffiths/Google 2015
  conversion framework — commerce-oriented, adapted selectively):**
  adopted hygiene already present or fixed — type floor 11sp
  (`caption` is the smallest size, nothing below), 48dp targets +
  pressed-state feedback, in-context permission asks with benefit
  copy (§1.9), no-dead-end search ("No matches — try a different
  word"), infinite Library paging instead of dead footers, modals
  exit via handle/scrim/back, primary CTA proximity (secondary
  actions sit beside the primary). Declined with reasons: top
  app/tab bar (dock is finished/frozen, bottom placement is the
  product), visible zoom hints on images (restraint
  wins; TalkBack describes the viewer), in-app browser (external
  links are user-intended web opens). Lateral-swipe tab navigation was later
  shipped via `components/TabSwipeContainer.kt` alongside dock drag-scrub.
  Deferred pending device
  verification: sticky inspector actions footer (sheet sizing
  risk, needs on-device check), recent-searches list (feature,
  not just polish), crash-state restoration to last tab.

## Sources

Adapted principles (restated; no text/code copied — the external skill
carries no license file, so treat it as inspiration and verify against
official docs):

- `mobile-design` agent skill — design-review mode & screen-pattern anatomy:
  https://github.com/ulugbekeshnazarov409/mobile-design/blob/main/SKILL.md
- Anthropic `frontend-design` skill (Apache-2.0) — intentional,
  distinctive-over-templated direction, two-pass plan/review/critique,
  copywriting-as-design (§1.12; visual direction in
  `essencia-compose-design`'s intentional-direction section):
  https://github.com/anthropics/skills/tree/main/skills/frontend-design
- Material Design 3 foundations — structure/hierarchy, usability, layout,
  grids & spacing, buttons, toolbars/navigation:
  https://m3.material.io/foundations/designing/structure
  https://m3.material.io/foundations/usability/overview
  https://m3.material.io/foundations/layout/layout-overview
- Essencia's own coded system (canonical where sources disagree):
  `../essencia-desktop/design/TOKENS.toml`,
  `docs/DESIGN_SYSTEM.md`, `docs/COMPONENTS.md`,
  `.agents/skills/essencia-compose-design/SKILL.md`
