# PRINCIPLES.md — Essencia framework

Adopted 2026-12-10 (mobile repo lead). This is the normative framework for
`essencia-mobile` and the shared contract with Essencia Desktop
(`../essencia-desktop`). `AGENTS.md` in each repo carries the
always-loaded short rules; this file is the reasoning they point at.
Where this file and a desktop ADR disagree, the desktop ADR wins until a
new ADR records the divergence (per mobile `AGENTS.md`).

**Canonical name: Essencia** (mobile app: Essencia Mobile; self-hosted
server: `essencia-node`). "Essentia" in older docs is a typo — sweep it
from living documents; accepted ADRs are immutable history and are
corrected only by newer ADRs.

## 1. Identity & honesty

Independent project inspired by Nothing OS's design language; no
affiliation with Nothing Technology Ltd., ever, in copy or metadata.
Never invent undocumented Nothing MCP / Essential Key capabilities —
record as unknown and stop. UI status is always truthful (`LOCAL`, peer
state, sync outcome), and every failure is user-visible and copyable.
No fabricated sync/AI claims in README, store copy, or UI.

## 2. Local-first & user ownership

Core features work offline, account-free, network-free. No telemetry,
analytics, crash SDKs, or cloud accounts — a dependency that phones home
fails review. Export (Markdown + JSON on desktop; encrypted vault-key
recovery export on mobile, pre-M1 decision) is the guaranteed exit.
The self-hosted node and any relay are optional and disposable (§7);
devices keep their own logs, so losing infrastructure never loses data.

## 3. One core, thin shells

`essencia-core` owns domain records, HLC, crypto, sync rules, and schema
semantics. Shells own presentation and platform access only: desktop
keeps its 5-layer graph (`ui → app → services → database/integrations`),
mobile keeps core module order (`domain → hlc → crypto → sync → store`,
`ffi` as a leaf). Kotlin never re-implements core behavior; new behavior
lands in the core, exposed via `ffi.rs` as plain data (`CoreError` on any
failure, no rusqlite types, no panics on user input). Transports are
dumb sealed-bytes pipes and never see plaintext or keys.

## 4. Schema & wire discipline

- **One migration sequence, owned by the desktop repo.** Mobile copies
  desktop migrations byte-for-byte (guarded by
  `tests/desktop_compat.rs`); sync additions take the next free number at
  adoption time (currently `0008_sync_columns.sql`) and are additive-only.
  Mobile never renumbers desktop files and never edits copies.
- **Atomic writes:** entity row + `sync_events` append (+ observed HLC)
  commit in one transaction, both engines (`*_logged` store methods;
  desktop dual-write in one SQLx transaction when M4 lands).
- **Wire format:** `SYNC_PROTOCOL.md` is normative. Changes bump the
  version and ship a test proving old envelopes still open.

## 5. Sync correctness

Append-only event log is the source of truth; HLC (`(hlc, device_id)`)
is the only ordering/conflict authority — never wall-clock text or rowid.
Captures use **dual stamps** (ADR-0005): user fields (including `tags` and
`links`, since users paste/share URLs directly without AI) follow the user
stamp, AI fields (`summary`, `transcript`, `image_caption`, `ai_*`) follow
the AI stamp, both carried in the event header (`hlc` + `ai_hlc`/`ai_device`). Tags are user-group — no union-merge
(it would resurrect deleted tags). Deletes are tombstones that travel as events; synced
rows are never hard-deleted. Application is idempotent (dedupe by
`event_id`), header stamps override payload stamps, stale events are
still logged, and clock skew is surfaced to the user, never swallowed.

## 6. Security & privacy lifecycle

Secrets live only in platform secure storage (desktop keyring, Android
Keystore-wrapped) — never in SQLite, logs, fixtures, or the repo.
Ciphertext only on every wire, including between paired devices.
Paired-endpoint authentication before applying any batch (ADR-0003).
`allowBackup="false"` + backup-exclusion rules on Android. **Before
multi-device support ships, the vault-key lifecycle must be designed:**
recovery export, rotation, and device revocation (a revoked device
retains the vault key in v1 — this limitation is documented honestly,
not hidden). The desktop's plaintext `backup.json` is never silently
treated as an encrypted recovery path.

## 7. Connectivity (ADR-0003)

Staged hierarchy, one framing, user-visible foreground sessions only —
no polling, alarms, wakelocks, or push plumbing without explicit user
intent: (1) direct iroh P2P on LAN (default, zero third parties),
(2) blobs over the same connection, (3) self-hosted `essencia-node`
mailbox when configured, (4) internet relay only as explicit opt-in.
Every leg carries identical sealed batches and per-peer cursors.

## 8. Design system

Desktop `design/TOKENS.toml` is canonical, mirrored in mobile
`docs/DESIGN_SYSTEM.md`, `docs/COMPONENTS.md`, and `theme/Tokens.kt`;
standing mobile↔desktop parity classifications (same / different
form / open gap / deliberate divergence / platform-only) live in
`docs/DESIGN_SYNC.md` (ADR-0087) and are updated with each feature
(monochrome surface tiers, Essential Yellow Execute max 1/screen, red as signal
only, radius ≤ 20dp cards, dot-matrix ≤ 1/screen, no shadows/gradients/glass). **No hand-mirrored hex in
Compose:** mobile tokens are generated from, or test-verified against,
`TOKENS.toml`. Budgets from the desktop skill apply (≤2 font families,
≤3 sizes, ≤2 weights per screen; Doto ≥28sp only). WCAG 2.1 AA contrast
and Android accessibility (TalkBack labels, 48dp targets, font scaling,
reduced motion) are requirements, not polish. Verify glyph coverage in
bundled OFL fonts before using any Unicode symbol.

## 9. Quality gates

All must pass with 0 warnings before work is declared done, both repos:
`cargo fmt --check`, `cargo check`, `cargo clippy -p essencia-core
-p essencia-transport -p essencia-inference -p essencia-local-api
-p essencia-mobile-ffi --all-targets -- -D warnings` (skip `--all-features`
unless host Vulkan/OpenCL headers are present), `cargo test`, `cargo build
--release` (+ `./gradlew lintDebug testDebugUnitTest` on Android). Feature-gated
suites run explicitly (`cargo test -p essencia-transport --features
iroh`). Required test shapes: layer-boundary tests, two-device
convergence, migration fresh **and upgrade** paths, old-envelope opens,
byte-parity of copied migrations. **No volatile numbers in prose** (test
counts, MSRVs restated in READMEs rot instantly — point at CI/`Cargo.toml`
instead). Never claim a build that was not run.

## 10. Sustainability & governance

GPL-3.0-or-later everywhere; `LICENSE` present in every repo;
`THIRD_PARTY_NOTICES.md` current (flag: `uniffi` is MPL-2.0 — needs
explicit review before first release, correcting ADR-0001's
"MIT/Apache only" claim). `publish = false`. Dependencies need an ADR
first; prefer minimal, permissive, MSRV-compatible crates; MSRV is the
max across repos sharing the core (currently 1.94, set by desktop
sqlx — ADR-0002 there). ADRs are immutable once accepted; change them
with superseding ADRs. "Remaster, not overhaul": focused changes, no
scope broadening, no commits unless asked. Before first public release:
CI in both repos, `CONTRIBUTING`/`SECURITY`/`CHANGELOG`, release process.

## 11. Platform honesty

Desktop: Linux primary (Wayland/X11), Windows/macOS as tracked in
desktop `PLATFORM_SUPPORT.md`. Mobile v1: Android only (minSdk 31 /
target 36 as planned). Capabilities are feature-detected, never
brand-assumed; degradation is graceful (Essential Key remapper and the
optional Shizuku toggle are M2, always paired with an equally reachable
restore; non-Nothing devices lose nothing but that remapper).

## 12. Capture philosophy

The phone's job is instant capture + enqueue; the desktop is the brain
(heavy AI: vision/text/ASR). Capture never waits on AI, sync, or network.
Desktop AI failure falls back to deterministic parsing and says so.
Phone-side inference (ADR-0008) runs automatically in the foreground queue
after capture completion (ADR-0010), never blocking capture itself.
Review-before-commit inbox and recoverable
30-day trash mirror desktop semantics (mapping to core tombstones is a
pre-M1 decision).

## Coordination protocol with the desktop repo

Desktop (`essencia-desktop`) and mobile (`essencia-mobile`) move in
**bidirectional lockstep** on all shared contracts (design tokens,
migrations, `essencia-core` / `essencia-transport`, AI extraction
`SYSTEM_PROMPT` and model presets, backup format, due-task reminders,
and user-facing parity features). When orchestrated jointly, mirror
shared-contract changes in both repos in the same session and update
`docs/DESIGN_SYNC.md` in the same commit. When a change is worked on in
only one repo, cross-repo follow-ups go through artifacts immediately,
in order: (1) ADR recording any deliberate divergence or contract
change, (2) a `docs/DESIGN_SYNC.md` row update + coordination item in
`TASKS.md` naming the exact sibling-repo action, (3) `desktop_compat`
and `TokensParityTest` as automated tripwires. Desktop-owned facts
(tokens, migration numbers/text, MSRV floor, product identity) are read
from the desktop repo, never restated from memory. The historical
itemized ask list for the desktop team is `docs/DESKTOP_HANDOFF.md`
(D1–D12).

## Open decisions (resolved items noted)

- Resolved: Compose token generation (`scripts/gen_tokens.py`), MPL-2.0
  `uniffi` review (ADR-0100), desktop migrations `0005`–`0007` landing, and
  trash mapping to core tombstones.
- Open / future: vault-key recovery UX; `essencia-node` spec + dependency ADR;
  node token
provisioning; Compose token generation from `TOKENS.toml`; MPL-2.0
`uniffi` review.
