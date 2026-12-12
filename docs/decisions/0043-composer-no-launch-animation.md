# ADR-0043: Composer appears instantly (no splash / window animation)

Status: Accepted (2026-12-12). Amends ADR-0040/0042 presentation.
Diagnosis superseded by ADR-0044 (the animation is the OEM shell
transition, which ignores these theme attrs; on-device retest
showed the bar unchanged).

## Context

Maintainer report (2026-12-12): when the composer appears, a black
bar is visible above the sheet, moving until it settles at the top
of the screen — janky and unclean against the "app stays visible"
intent of ADR-0040. That is the platform's launch surface showing
through the translucent window: the Android 12+ splash/starting
window (black background, slide/fade exit animation) plus the
default activity/task enter-exit window animations for the
translucent activity (which also animate the activity behind it).

## Decision

- **Transparent splash**: the composer theme sets
  `windowSplashScreenBackground` transparent,
  `windowSplashScreenAnimatedIcon` null, and a 1ms splash
  animation duration (minSdk is 31, so these attrs are always
  honoured).
- **No starting-window preview**: `android:windowDisablePreview`
  on the activity (belt-and-braces alongside the splash attrs).
- **Null window animations**: a dedicated
  `Theme.Essencia.ComposerWindowAnimation` style wired as the
  composer's `windowAnimationStyle`, with all activity/task
  open/close/toFront/toBack enter+exit animations `@null`. The
  sheet simply appears over the current screen and disappears on
  finish, with no sliding surfaces from either window.

No behaviour change: same translucent bottom sheet, same save
paths. The main app's launch animations are untouched — this is
scoped to the composer activity's theme only.
