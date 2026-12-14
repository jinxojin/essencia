---
name: essencia-design-eng
description: Emil Kowalski's design-engineering philosophy adapted to Essencia/Nothing (Android/Compose). Use when building or reviewing UI interactions, motion, press feedback, transitions, easing/duration choices, and polish details. Tokens/mechanical rules stay in essencia-compose-design; UX laws stay in essencia-mobile-ui — this skill owns motion and interaction feel only.
---

# Essencia Design Engineering (Nothing adaptation)

Adapted from `emil-design-eng` (Emil Kowalski). Load
`essencia-compose-design` and `essencia-mobile-ui` first — nothing
here overrides their token, color, or layout rules. Where Emil's
web idioms conflict with Essencia's mechanical rules, **Essencia
wins** (the divergences are marked below).

## Core philosophy (unchanged)

- **Taste is trained, not innate.** Reverse-engineer why good
  interfaces feel right; don't just make it work.
- **Unseen details compound.** When a feature behaves exactly as
  the user assumes, they move on without thinking — that invisible
  correctness is the product feeling.
- **Beauty is leverage.** Good defaults and good motion are real
  differentiators in a world where software is good enough.

## Review format

When reviewing UI code, findings go in one table, one row per
issue, Before / After / Why:

| Before | After | Why |
| --- | --- | --- |
| Button label swaps to "Checking…" while busy | Label stays "Check for updates", disabled; status line carries progress | Text swaps shift layout and read as flicker; state belongs in one place |
| Status text grows 1→2 lines, card jumps | Reserve a two-line `heightIn` on the status slot | Preventing jarring changes; layout stability |
| Block of buttons appears instantly | `AnimatedVisibility` fade + expand, 200ms ease-out (exit 150ms) | Appearances without transition feel broken; exit faster than enter |

## The animation decision framework

### 1. Should this animate at all? (frequency decides)

| Frequency | Essencia examples | Decision |
| --- | --- | --- |
| 100+/day | Dock tab taps, Essential Key gestures, search typing | **No animation, ever.** Capture is instant (never waits on anything); the dock answers in the same frame. Raycast principle. |
| Tens/day | Library scroll/filter pills, settings toggles | Remove or drastically reduce — instant state change, color only |
| Occasional | Sheets, dialogs, composer entry/exit, panel switches | Standard animation (the ADR-0039–0061 composer saga is the reference implementation) |
| Rare/first-time | Onboarding, pairing success, celebrations | Delight allowed, still under the duration ceiling |

### 2. Purpose before pixels

Valid: spatial consistency (enter/exit same path), state
indication, explanation, press feedback, preventing jarring
appearances. "Looks cool" + frequent = don't animate.

### 3. Easing

Entering/exiting → strong ease-out. On-screen movement →
ease-in-out. Constant progress (processing orbit, meters) →
linear. **Never ease-in for UI** — it delays the exact moment the
user is watching.

Compose equivalents of Emil's custom curves (prefer these over
stock `FastOutSlowInEasing` for new motion):

```kotlin
val EssenciaEaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)      // strong out
val EssenciaEaseInOut = CubicBezierEasing(0.77f, 0f, 0.175f, 1f)   // strong in-out
val EssenciaEaseDrawer = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)   // sheets/drawers
```

### 4. Duration

Press feedback 100–160ms; small popovers/sheets' small elements
125–200ms; dropdowns/selects 150–250ms; modals/drawers/sheets
200–500ms (composer exceptions per existing ADRs). **UI stays
under 300ms.** Perceived speed is real speed: ease-out at 200ms
feels faster than ease-in at 200ms.

## Interaction details (translated to touch/Compose)

- **Press feedback.** Custom pressables (pills, cards, dock) get
  instant feedback: subtle `graphicsLayer` scale (0.97–0.98)
  driven by `collectIsPressedAsState`, or the established color
  state change. Stock M3 buttons keep their ripple. Feedback must
  land the same frame as the finger — never delayed.
- **Never animate from scale(0).** Start ≥0.95 with opacity.
  Nothing real-world appears from nothing. (Composer's shrink-in
  is a deliberate ADR-coded exception: it shrinks *from* full
  size, never from 0.)
- **Origin-aware entrances.** Sheets/modals stay centered/bottom
  anchored per their ADR presentation; anchored popovers scale
  from their trigger. The inspector is a bottom sheet — it
  enters from the bottom edge, never center-scale.
- **Interruptibility.** Prefer state-driven `animate*AsState` /
  `Animatable` (retargetable velocity) over fixed keyframe
  timelines for anything gesture-driven (cropper, viewer,
  swipe-to-dismiss). `InfiniteTransition` only for truly constant
  loops (processing orbit), pinned in Paparazzi.
- **Asymmetric timing.** Deliberate press/hold slow (hold-to-talk
  latch, recording), release/response fast. Enter 200ms, exit
  150ms as the default pair.
- **Status text stability.** Progress/state goes in one reserved
  slot (fixed min-height, tabular mono figures) — labels of
  buttons stay constant while busy; disabled is the busy signal.
- **Stagger sparingly.** 30–80ms, non-uniform, only for rare
  group entrances; never block interaction; never in Paparazzi
  goldens unpinned.

## Essencia divergences from Emil (binding)

- **No blur masking.** Emil's blur-crossfade trick is mechanically
  banned (`blur(`, gradients, shadows — see essencia-compose-design
  grep). Crossfades are solved with opacity + timing, or not at all.
- **No hover.** Touch-first: hover states, tooltip delays, and
  mouse-tracking springs don't exist; translate to press/long-press.
- **No bounce for decoration.** Springs are for interruptible
  gestures (cropper/viewer/meters), stiffness/damping tuned like
  the recording meter — playful bounce fights the flat Nothing tone.
- **Reduced motion** comes from the framework
  (`MotionDurationScale`, ADR-0080): remove movement, keep opacity/
  color comprehension cues. Goldens run at fixed phases — new
  infinite motion needs a pinned-phase test hook (ADR-0066 pattern).
- **Animate transform/opacity (and crossfade) only.** No layout
  property animation; reserve slots (`heightIn`) instead of
  animating height.

## Debugging motion

Slow it 2–5× (temporarily multiply durations) and watch for
two-state overlap, abrupt stops, wrong transform-origin
(anchor), and out-of-sync properties. Verify gestures on the
physical phone — adb-injected drags/keys don't reach cropper or
the a11y key filter. Screenshot goldens verify rest states only;
motion feel is a device-verification checklist row.

## Review checklist

| Issue | Fix |
| --- | --- |
| Animation on dock/gesture/search typing | Remove entirely — instant |
| `ease-in` or weak stock easing on new motion | Strong custom curve (`CubicBezierEasing` above) |
| Duration >300ms on a non-sheet UI element | 150–250ms |
| Entrance from scale(0) | Start ≥0.95 + opacity |
| Button label swaps while busy | Constant label + disabled; status slot carries state |
| Content appears with layout jump | Reserve min-height, or fade+expand 200ms |
| Keyframed gesture that can be interrupted | Retargetable `Animatable` |
| Blur/gradient/shadow "polish" | Banned — opacity/timing instead |
| Motion with no reduced-motion path | Framework duration scale; opacity-only fallback |
