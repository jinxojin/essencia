# ADR-0016: Search-input dock mode (Search-tab exception to the pinned dock)

- **Status:** Accepted (2026-12-11, maintainer direction)
- **Amends:** ADR-0015 decision 2 (the dock never moves for the keyboard).
  That law stands for every tab and every other text field; this ADR carves
  out the single Search-tab exception below. ADR-0015's overlay placement,
  stadium shape, token margins, equal-quarter tabs, tap/drag selection, and
  80dp scroll clearance are unchanged.

## Decision

1. **While search is active, the dock becomes the search field.** Entering
   the Search tab (tap, or a drag that *ends* on the Search quarter) puts
   the floating dock into search-input mode: the tab row is replaced by a
   back-arrow affordance, the search text field, and a clear (×)
   affordance shown only while the query is non-empty — inside the same
   stadium chrome (surface tier + hairline, no shadow). The field itself
   blends into the dock (same `surfaceRaised` fill, borderless — no
   focus-ring outline; maintainer direction, verified on device). The scaffold adds
   `imePadding()` to the dock's modifier in this mode only, so the dock
   rises with the keyboard and sits directly above it while typing.
2. **One query, one field.** The scaffold owns the search query state and
   passes it both to the dock field and to `SearchScreen`'s result
   filtering. `SearchScreen` no longer renders its own in-content field
   (the previous autofocus field at the top of the tab is removed), so
   there is never a second, independent search input. The scaffold also
   owns the `FocusRequester` and focuses the dock field when search
   activates; the dock composable itself never requests focus (host
   screenshot renders have no input pipeline — requesting focus there
   crashes Paparazzi, and Paparazzi text-field focus is nondeterministic,
   so the ADR-0009 golden for this mode renders the field unfocused via
   `searchFieldCanFocus = false`).
3. **Activation is deliberate, never mid-scrub.** Tap on the Search tab
   activates (including re-tapping Search while already on it after a
   close). Drag-scrubbing *through* the Search quarter on the way to
   another tab selects it transiently like any other tab but does **not**
   transform the dock — transformation replaces the tab row that hosts
   the drag detector, which would kill the gesture mid-drag. A drag
   activates search only when it *ends* on the Search quarter
   (`onDragEnd`). Tap/drag selection on all other tabs is unchanged.
4. **Search concludes on leave or dismiss — not on submit.** Submitting a
   query (e.g. the IME search action) keeps search-input mode; filtering
   is live as the user types. Search concludes, restoring the regular
   pinned tab dock, when the user: (a) leaves the Search tab (tap/drag to
   another destination), (b) taps the dock back-arrow, or (c) presses
   system Back while search is active. Concluding clears the query
   (matching the previous behavior where the per-visit `SearchScreen`
   state reset on exit). Dismissing the keyboard alone (IME back/swipe)
   does not conclude search: the input dock drops back to its pinned
   bottom position, still in input mode, ready to refocus by tapping the
   field.

## Consequences

- `EssenciaBottomBar` gains search-mode parameters (`searchActive`,
  `searchQuery`, `onSearchQueryChange`, `onCloseSearch`,
  `onActivateSearch`, `searchFocusRequester`, `searchFieldCanFocus`),
  all defaulted: tab mode is byte-for-byte the ADR-0015 dock and its
  existing goldens are unchanged. A new bundled drawable `ic_close`
  serves the clear affordance. The clear slot is always reserved
  (48dp, icon/tap only while non-empty) and the field is fixed at
  56dp with an ellipsized single-line placeholder, so the dock is
  pixel-identical between empty and typed states (device-verified).
- `SearchScreen` becomes query-stateless (query passed in); the scaffold
  in `MainActivity.kt` owns `searchQuery` / `searchActive` and the
  conclude-on-leave logic.
- `MainActivity` declares `windowSoftInputMode="adjustResize"`: with the
  default unspecified mode the window pans up to reveal the
  bottom-focused dock field, pushing the scaffold header off-screen
  (verified on device). Resize keeps layout in place and lets the
  `imePadding` insets position everything, as they already did elsewhere.
- Explicitly preserved (ADR-0015): on For You / Library / Setup — and for
  general text entry such as the compose field — the dock remains a
  pinned overlay that ignores IME insets and is covered while the
  keyboard is open.
- Living docs synced: `docs/COMPONENTS.md` (bottom-bar entry),
  `docs/DESIGN_SYSTEM.md` §3 (bottom navigation), `AGENTS.md` shell map,
  `TASKS.md` M1 note, and the `essencia-mobile-ui` skill (§2 scaffold +
  Search patterns).
