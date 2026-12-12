# ADR-0084: Capture settings organisation; basic Engine configuration in Local AI

Status: accepted (2026-12-12)

## Context

Settings > Capture had grown by accretion into seven cards: a
status card whose wording ("Essential Key & hotkeys", "On, single
press freed below") repeated information owned by later cards,
three lone-switch cards, and an optional Nothing-only
single-press procedure presented before the main gesture
configuration. The most prominent action in that procedure —
"Open Intelligence toolkit" — never said why anyone would visit
Nothing's toolkit, and most users do not need to: the toolkit
(`com.nothing.essentialintelligence`) is Nothing's own management
app and is only one optional route to turn off Essential Space so
Essencia can take the single press. Press-and-hold, double press,
and triple press already work without it, as does everything on
non-Nothing devices.

Local AI likewise offered no basic tuning: the extraction prompt,
context size (`n_ctx`), reply length, and temperature were
compiled-in constants (`NativeBackend` defaults 4096/1024,
temperature 0.1), while performance (threads/backend) was and
remains engine-check calibration.

## Decision

1. **Capture page = four ordered blocks, prerequisite → main
   config → alternatives → optional:**
   - *Accessibility service* — status only ("Enabled…"/"Required…"),
     with the system-settings button shown only when off.
   - *Essential Key presses* — the four gesture rows, moved up;
     the description states plainly that Text/Voice include a
     screenshot and Open opens Essencia. Single press keeps its
     unavailable note pointing at the last section.
   - *Other capture methods* — one grouped card: volume-down
     shortcut, hold-to-talk, Assistant action (pills + "Choose
     default assistant app"), and the capture-notification switch,
     separated by `sm`+hairline+`sm` groups.
   - *Single press (Nothing phones)* — last, and only rendered
     when Nothing's handler packages are present. It states up
     front that freeing single press is **optional**; the direct
     App-info → Disable path (with the restricted-settings hint)
     comes first, the Intelligence toolkit button is demoted to a
     Secondary "Optional alternative — only needed if App info
     will not let you disable Essential Space", and the ADB
     commands sit last under an "Advanced" label. When freed, the
     card shows only status + restore guidance.
   Root-menu subtitle becomes "Essential Key & shortcuts" to match.
2. **Engine configuration card** in Settings > Local AI (after the
   processing switches, before the models content), with
   ADR-0083 density (`md` padding, `sm` divider groups):
   - *Extra instructions* — free text capped at 500 characters,
     sanitized (control characters dropped). It is **appended** to
     the built-in extraction prompt ("follow only where they do
     not conflict…"), never a replacement: the built-in prompt
     owns the strict JSON contract and desktop parity (ADR-0081 §1:
     prompts identical for every model). Blank = unchanged prompt.
   - *Context size* — Auto (4,096) / 8,192 / 16,384. **Users do
     not need to set this**: Essencia captures are short and the
     4,096 default (the pre-existing engine value) covers ordinary
     text, voice, and screenshots. Larger contexts only help very
     long notes and cost memory/pre-fill time, so Auto is first
     and the copy says so.
   - *Reply length* — 512 / Auto (1,024) / 2,048 (`max_tokens`).
   - *Temperature* — Stable (0.1) / Balanced (0.3) / Creative
     (0.6); Stable is recommended for structured extraction.
   - *Reset to defaults* restores all four. Defaults reproduce
     the previous compiled-in behaviour exactly.
   Performance knobs (threads, backend, GPU layers) are
   deliberately **not** exposed: the Engine check calibration
   (ADR-0008 §6/ADR-0081 §5) owns them per device+model, and the
   card says so.
3. **Plumbing, no dead UI:** `EngineConfigStore` (plain
   SharedPreferences, `essencia_engine_config`) → `CaptureProcessor`
   resolves it with the model selection →
   `EngineConfigFfi{n_ctx, max_tokens, temperature,
   extra_instructions}` (clamped to the offered options in the
   bridge) → `NativeBackend` (context/reply) and the pipeline
   input (prompt/temperature, sanitized again in Rust). The
   setting is a mobile-local processing preference: not synced,
   not part of model presets.

## Consequences

- The Intelligence toolkit visit is now explicable in one line
  and visibly optional; nothing functional changed (same intents,
  same prefs, same gesture gating).
- Users get the four basic generation knobs with safe defaults;
  nobody has to understand context size to use Local AI.
- JVM tests pin defaults/clamps/sanitizing; Rust tests pin prompt
  appending, pipeline delivery of extras/temperature, and FFI
  clamping. Physical verification (long-note context effect,
  toolkit path) stays in `docs/DEVICE_VERIFICATION.md`.
