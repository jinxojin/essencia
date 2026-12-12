# ADR-0044: No-animation launch for the composer (supersedes ADR-0043 diagnosis)

Status: Accepted (2026-12-12). Supersedes ADR-0043. Amends
ADR-0040/0042 presentation. Bar-colour approaches below were
ineffective on-device; superseded by ADR-0045 (partial-height
window). The no-animation launch itself stands.

## Context

ADR-0043's splash/window-animation fix did not cure the black bar
(maintainer retest). Reproduced on device with Essencia in Light
mode (invisible on black-themed apps) via the shade-free assistant
path and a screencap loop: mid-launch, a solid black rectangle
rises from the bottom of the screen over the app behind — the
composer window's own surface before its first frame — and once
settled, the status bar stays black over light apps. Logcat shows
Nothing OS's shell handling the launch (`NtStartingWindowManagerImpl`,
OPEN transition with `AppZoomOut`): OEM shell transitions ignore
app `windowAnimationStyle`, so the nulled theme animations never
took effect. No splash/starting window appears in window dumps
during launch.

## Decision

- **`FLAG_ACTIVITY_NO_ANIMATION`** on the composer launch intent —
  the server-side opt-out of launch animation, honoured regardless
  of who drives the transition.
- **Programmatic zero transitions**: `overrideActivityTransition`
  (OPEN in `onCreate`, CLOSE in the single `finishNoAnimation()`
  helper used by every finish path including system Back, which
  now routes through an `OnBackPressedCallback`) on API 34+;
  earlier APIs rely on the intent flag + theme.
- **Transparent system bars**: `statusBarColor` /
  `navigationBarColor` transparent in the composer theme (the
  translucent parent's black bar colors leaked in and painted a
  permanent black status bar over light apps), with light/dark
  icon appearance set per resolved palette in `onCreate`.

ADR-0043's splash attributes and nulled `windowAnimationStyle`
stay (harmless, and correct for stock transitions); its
diagnosis is superseded by this ADR.
