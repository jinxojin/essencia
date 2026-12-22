# ADR-0108: First-install onboarding — knowing which clients touch the vault

Status: accepted (2026-12-21) — all four phases shipped with this
commit set: phase 1 (crate observer + FFI surface + tests), phase 2
(shell wiring + live "clients seen" state), phase 3 (first-install
onboarding surface + fresh-install gate), phase 4 (tour shell, setup
guide, retention decision).

Extends ADR-0105 (local HTTP + MCP endpoint) and ADR-0106 (mutable
scopes + mutation observer). Supersedes nothing; the ADR-0106
`MutationObserver` behavior is untouched by this ADR.

## Context

After first install the owner starts the Local API and connects agents
(desktop CLI, MCP clients such as OpenCode, LAN tools). The app
currently has no signal for *which clients are touching the vault*:
the ADR-0106 observer only reports committed mutations, so a read-only
agent that never writes is invisible. Onboarding ("who is connected /
who has been here") needs one post-auth activity signal per client
request, on both surfaces, without leaking anything sensitive.

Repo facts verified while writing this ADR:

- `essencia-local-api` already has a post-lock `MutationObserver`
  pattern (`mutate.rs`) and a `#[uniffi::export(with_foreign)]`
  foreign-callback pattern (`essencia-mobile-ffi/src/local_api.rs`,
  uniffi 0.33) — phase 1 reuses both shapes.
- The router (`lib.rs`) answers rejected `Origin` (403) and failed
  Bearer checks (401) *before* any surface dispatch — the single
  enforceable post-auth seam.
- Client identity is only observable via the `User-Agent` header (REST
  and MCP) and `params.clientInfo.name` (MCP `initialize`). Both are
  attacker-controlled strings: they must be sanitized before they ever
  reach a callback, a log, or storage.

## Decision

1. **Non-blocking, post-auth `ClientActivityObserver`** in
   `essencia-local-api`:
   `fn on_client_activity(&self, client_name: &str, surface: &str)`.
   It fires **strictly after** `BearerGuard::check` passes and the
   `Origin` guard accepts — never on 401/403/rejected Origin, never
   pre-auth. Like `MutationObserver`, implementations must not block
   (the local API runs callbacks on its tokio runtime).
2. **Sanitized labels only.** `sanitize_client_label(raw, fallback)`:
   trim → strip control characters → first product token before `/` or
   whitespace → cap at 64 chars → `fallback` when empty. The observer
   never receives tokens, headers beyond the first UA product token,
   request bodies, or any payload.
3. **Firing rules.**
   - MCP `initialize`: prefer `params.clientInfo.name` (sanitized),
     else sanitized `User-Agent`, else `'MCP client'`; surface
     `'mcp'`.
   - Other dispatched MCP methods (after envelope + protocol-version
     validation): sanitized `User-Agent`, else `'MCP client'`; surface
     `'mcp'`. Parse/envelope/protocol errors never fire.
   - REST `/v1/*` responses with status 2xx: sanitized `User-Agent`,
     else `'HTTP client'`; surface `'rest'`. 4xx/5xx never fire.
4. **FFI surface** (`essencia-mobile-ffi`): `LocalApiClientObserver`
   foreign callback trait (`#[uniffi::export(with_foreign)]`) +
   `ClientObserverBridge`; `start_with_scopes(...)` gains a
   `client_observer` parameter. `start(...)` stays unchanged and
   passes `None`. The Android shell passes `null` until phase 2 wires
   the observer; `proguard-rules.pro` documents the keep coverage.
5. **Phases (all shipped, 2026-12-21).**
   - **Phase 1:** crate observer + sanitization + both
     surface firing points + integration/FFI tests. No shell behavior
     change.
   - **Phase 2:** shell wiring — `LocalApiService` implements
     `LocalApiClientObserver` and exposes live "clients seen" state
     (`LocalApiStateHolder.status.lastConnectedClient`).
   - **Phase 3:** first-install onboarding surface built on that state
     (nothing persisted without an explicit owner decision): the
     fresh-install gate (`shouldShowOnboarding`), the one-flag
     completion store (`OnboardingStore`), the hardware tier
     recommendation, and the Local Models tier entry points
     (`installLiteTier` / `installStandardTier`).
   - **Phase 4:** tour polish — the 4-step shell (Models → Capture →
     Sync → Local API), step-by-step Skip, the Settings > About
     revisit entry, and the MCP exit-safety ownership rule
     (`shouldStopUnusedMcpOnExit`: Finish keeps an owner-started
     server; every other exit stops a server this tour started with
     no client connected, and the started flag resets on every exit
     and entry).
6. **Client retention: in-memory only.** The most recent authenticated
   client (`LocalApiStateHolder.lastConnectedClient`) lives in process
   memory and dies with the process; the only persisted onboarding
   state is the single `completed` boolean. No client history is ever
   written to disk — the tour shows "who has been here" for the current
   server run only.

## Alternatives considered

- **Persisting raw `User-Agent` strings:** rejected — unbounded length,
  control characters, and no sanitization seam would leak into storage
  and logs.
- **Firing before/independent of auth:** rejected — unauthenticated
  probes would poison the onboarding signal and violate the ADR-0105
  security model.
- **A per-client DB table in phase 1:** rejected — privacy first; the
  phase is in-memory only, retention is a phase 4 decision.
- **Reusing `MutationObserver` for activity:** rejected — it fires only
  on committed mutations (post-lock), so read-only clients stay
  invisible; the two observers have disjoint jobs.

## Consequences

- Both surfaces report through one seam; a firing bug cannot exist on
  only one surface without a shared test catching it.
- Sanitization is total (controls stripped, 64-char cap, fallback), so
  downstream phases can display labels safely.
- The ADR-0106 mutation observer contract is byte-for-byte unchanged;
  `start_with_scopes` only gains a trailing parameter, and `start`
  keeps its exact signature.
- Zero new crates.io dependencies; no secrets, private IPs, or home
  paths enter the code or tests.
## Amendment (2026-12-22): onboarding scope selection

Maintainer decision from the 2026-12-22 capture review: scope picking
lives in this tour's MCP step, but only after the MCP server has
connected successfully — `shouldShowMcpPermissions(serverRunning,
clientConnected)` gates a Permissions box (the ADR-0106 write/update/
delete toggles) behind both a running server AND an authenticated
client. On connection the page refreshes: the initial read-only card
leaves and the Permissions box takes its place. A selection persists
to the owner's ADR-0106 flags and restarts the running server in place
without `EXTRA_READ_ONLY`; until a selection is applied the server
stays read-only. Auto-finish (`shouldAutoFinishMcp`) now also requires
`scopesApplied`, so the automatic exit never skips the box. This
amends the phase-4 default that the tour never mutates persisted scope
flags: mutation now requires an explicit owner tap in that box, and
the Settings > Local API page keeps the same toggles as the owner
surface.
