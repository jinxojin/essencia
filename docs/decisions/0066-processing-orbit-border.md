# ADR-0066: Orbiting yellow border replaces the AI PROCESSING label

Status: Accepted (2026-12-12). Amends ADR-0022/0024/0025/0026 display
of processing state; supersedes the "AI PROCESSING" badge on cards
and in the inspector.

## Context

Maintainer request (2026-12-12): while a capture is processing, drop
the "AI PROCESSING" label; instead the capture's yellow border
glows with a light circling clockwise around the border — slowing
at the top, faster when it falls.

## Decision

- **Library card**: `processing` now (a) tints the card hairline to
  `essentialYellow` at 55% alpha (new optional `borderColor` on
  `EssenciaCard`, default unchanged) and (b) draws an orbiting
  comet over the border via `Modifier.processingOrbitBorder(...)`
  (`components/ProcessingBorder.kt`, draw phase). The badge block
  (and its spacer) is deleted — cards shrink back to content
  height when processing ends, with no layout jump from the label.
- **Motion**: one orbit per 3000ms (`rememberInfiniteTransition`,
  linear). Position is warped from linear phase by
  `s = u − (k/2π)·sin(2πu)`, k = 0.62: speed `ds/du = 1 − k·cos(2πu)`
  is slowest (`1−k`) at the top, fastest (`1+k`) at the bottom,
  passing average speed down the falling right flank — a bead
  under gravity. Clockwise starting at the top edge; arc-length
  parameterized rounded rect (`roundedRectPerimeterPoint`, pure
  and JVM-tested). The phase is read in the draw phase only
  (ADR-0056 law: no per-frame recomposition of the card).
- **Glow**: the comet is a 17%-of-perimeter tail of 26 segments
  drawn in three layered round-cap strokes (6dp @ 14%, 3.5dp @ 32%,
  1.75dp @ 95%, alpha ramped by a power curve to the head) plus a
  halo + solid head dot. No shadow/blur/gradient APIs are used, so
  the mechanical DesignRulesTest/greps stay clean — but the
  layered-alpha glow is a maintainer-requested exception to the
  flat-effects spirit of DESIGN_SYSTEM §0, confined to this one
  transient indicator.
- **Inspector**: the badge row is deleted. Processing state there
  is carried by the existing busy Process button ("Processing…",
  disabled) — no label, no sheet border (the sheet's own chrome
  is not ours to orbit). `EssenciaAiBadge` itself remains for
  DOWNLOADING/EXPORTING.
- **Goldens**: `DesktopCaptureCardScreenshotTest.voiceCardProcessing`
  pins `processingPhase = 0.30f` (new test-hook parameter threaded
  to the modifier) because infinite transitions render
  nondeterministically in Paparazzi.
