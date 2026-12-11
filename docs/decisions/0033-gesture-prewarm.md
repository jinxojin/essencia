# ADR-0033: Pre-warm engines at capture-gesture decision time

Status: Accepted (2026-12-11). Extends ADR-0011 (resident pre-warm).

## Context

ADR-0011 warms the resident engines when the workspace opens and
when in-app voice capture starts. But the fastest capture paths —
Essential Key / volume-shortcut gestures handled by
`EssentialKeyService` — run in the accessibility service, often with
the app closed or the engines idle-unloaded. Those captures paid
the full model load at process time, after the user had already
finished inputting, even though the load could have overlapped the
input itself.

## Decision

- **Warm at gesture decision, not raw key-down.** `perform()`
  (double/triple/long resolution) fires the warm for compose/voice
  before opening the app; screenshots warm inside `captureScreen()`,
  which also covers the notification/assistant entries. Waiting for
  the decision avoids warming on single presses that resolve to the
  system assistant.
- **Service-side entry point.** New additive UniFFI free function
  `warm_engine_at_paths(text, speech)` shares its body with
  `TransportHandle.warm_processing_engine` (the resident caches are
  process-global, so no workspace/transport is needed). The service
  resolves paths through `ModelRegistry` + the CPU gate — the same
  selection the processor uses — and warms on a background thread.
  Best-effort as in ADR-0011: toggle off, gate blocked, no models, or
  any failure is a silent no-op; the gesture never waits.
- **Toggle, default on.** "Warm engine on capture" in
  Settings > Local AI, directly under "Process captures
  automatically" (shared-preferences pattern like
  `AutoProcessQueue`, new `GesturePrewarm` holder). Off restores
  ADR-0011 behavior exactly (warm on workspace-open / in-app voice
  only). The description states the memory cost honestly: models
  stay resident until the 120 s idle unload.
- Foreground-only discipline (ADR-0010) is preserved: warming is
  triggered by an explicit user gesture, with no wakelock or
  background service.

## Consequences

- An accidental/ignored gesture may hold ~one resident text model
  (Lite 0.8B ≈ 0.6 GB RSS) plus whisper (~150 MB) until idle unload;
  Standard is larger. The toggle is the opt-out.
- Double-warm (service, then in-app voice request) is a native cache
  hit — keyed by path — so it costs a lookup, not a reload.
