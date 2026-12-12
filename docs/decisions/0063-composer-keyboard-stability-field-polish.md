# ADR-0063: Composer image stable under keyboard; borderless field; placeholder baseline

Status: Accepted (2026-12-12). Amends ADR-0049/0054/0059/0062 composer layout details.

## Context

Maintainer on-device feedback (2026-12-12), three defects:

1. Opening the keyboard moved/shrank the shrunk image. Root cause:
   the presentation was a weighted `Column` (crop area `weight(1f)`
   above the dock) in an `adjustResize` window — the IME shrinks
   the window, and the weighted crop area shrank with it.
2. A grey rounded-rectangle highlight appeared around the text
   field while typing/focused (the ADR-0054 `dividerStrong`
   focused border), breaking the ADR-0062 blend.
3. The placeholder ("Add text about this screenshot…") sat ~2dp
   lower than typed text would (measured baseline offset ≈5px
   @420dpi): Material's placeholder `Text` keeps full line-height
   leading + font padding, while the field's inner text trims
   both, so the two baselines disagreed and text visibly jumped
   on first keystroke.

## Decision

- **Overlay layout, fixed crop height**: the presentation is now a
  `Box` — `CropImageArea` top-anchored with a fixed height of
  `screenHeightDp − 72dp` (56dp row + `xs`×2 inner padding + `sm`
  stadium margin, i.e. exactly its previous keyboard-closed
  height), dock `BottomCenter`-aligned over it with its existing
  IME-inset bottom padding. The crop area's size/geometry are
  identical keyboard-open or -closed (its container never
  resizes, so the ADR-0056 alignment math is untouched); the dock
  rides the resized window bottom up over the image's bottom
  margin, as requested.
- **Borderless in every state**: composer field passes
  `focusedBorderColor = surfaceRaised` too — fill and border both
  match the dock, focused or not (supersedes ADR-0062's
  focus-hairline; never the blue ring, ADR-0054, still holds).
- **Placeholder baseline parity** (`EssenciaTextField`, shared):
  the placeholder `Text` now copies the ambient text style with
  `PlatformTextStyle(includeFontPadding = false)` and
  `LineHeightStyle(Proportional, Trim.Both)` — the same trimming
  the inner text applies — so placeholder and typed glyphs share
  a baseline in the composer and search fields alike.
