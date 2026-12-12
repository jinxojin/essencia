# ADR-0052: Save on send only; entrance motion via Animatable

Status: Accepted (2026-12-12). Amends ADR-0038/0039/0049/0051.

## Context

Maintainer on-device report on r7 (2026-12-12):

1. Empty text should be submittable (send was disabled on blank).
2. The screenshot should not be saved immediately: dismissing the
   composer should leave nothing, and cropping happens later in
   the composer.
3. Voice captures no longer show the inspector voice player.
4. Entrance animations (shrink-in, dock glide) didn't visibly run
   (the slide-right exit did).

Root causes found:

- (3) The inspector gated the player on `kind == "voice"`, but
  screenshot+voice combo captures are kind `screenshot` with
  audio attached — their player never rendered. Pre-existing
  since the combo flow (ADR-0038), surfaced now that combos are
  the primary voice path.
- (4) The image shrink used `animateFloatAsState` whose first
  composition inside the bitmap-loaded branch already saw
  `entered == true` (the flag flipped before the async bitmap
  arrived), so it started settled at scale 1; its start scale
  also only covered width (~1.08×, imperceptible). The dock
  glide used the same state pattern.

## Decision

- **Deferred save**: the service writes the screenshot to a temp
  file and hands the composer the temp path + source title.
  Nothing is persisted until send: send crops (if touched) from
  the temp, saves one new capture (`save_image_capture`), then
  attaches text (skipped when blank — empty-text send is now
  allowed) or audio, and enqueues. Dismiss/Back deletes the temp
  and leaves no capture. The composer no longer needs
  `replace_capture_image` (kept in core, tested, unused here).
  The plain (non-combo) screenshot path still saves immediately.
- **Voice player for any kind**: the inspector shows the player
  whenever a locally playable audio file resolves, regardless of
  capture kind.
- **Entrance motion via `Animatable`**: shrink is primed on first
  layout (snap to coverage scale = max(screenW/fitW,
  screenH/fitH), then spring to 1); the dock glide is an
  `Animatable(0)→1` spring — both start from their initial value
  on the first drawn frame by construction, like the working
  slide-right exit.
