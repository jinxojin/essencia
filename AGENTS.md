# AGENTS.md — Essencia Mobile

Always-loaded rules for any agent (human or AI) working in this repository.
This file is the mobile half of a two-repo brain: read
`~/Projects/open-essential/AGENTS.md`, `docs/ARCHITECTURE.md`, `TASKS.md`, and
`docs/decisions/` in the desktop repo before cross-cutting changes. Nothing here
overrides the desktop's ADRs; where the two disagree, the desktop ADR wins until
a new ADR here records the divergence.

## Project identity

Essencia is an **independent** open-source project inspired by the design
language of Nothing OS. It is not affiliated with, endorsed by, or sponsored by
Nothing Technology Ltd. Never claim affiliation, never ship Nothing assets or
trademarks, and never invent undocumented Nothing MCP or Essential Key
capabilities — record unknowns as unknown and stop.

## Rules inherited from the desktop (adapted, not weakened)

1. **License:** GPL-3.0-or-later everywhere, `publish = false`, no proprietary
   dependencies. MIT/Apache-2.0 crates are compatible; anything else needs an ADR.
2. **"Remaster", not overhaul:** keep changes focused and minimal; do not
   broaden scope beyond the task; do not commit unless asked.
3. **Design tokens are canonical:** colors/spacing/radius come from the desktop's
   `design/TOKENS.toml` semantics. Compose mirrors them — no hardcoded hex in
   composables, no shadows, no gradients, no glassmorphism, at most one dot-matrix
   texture per screen, red only as a signal.
4. **No fabricated capabilities:** only implement documented behavior. Every
   failure surfaced to the user must be honest and copyable.
5. **Validation gate (all must pass, 0 warnings):** `cargo fmt --check`,
   `cargo check`, `cargo clippy --all-targets --all-features -- -D warnings`,
   `cargo test`, `cargo build --release`. Android: `./gradlew lintDebug testDebugUnitTest`.
6. **Dependencies need an ADR** in `docs/decisions/` before they are added.
7. **New behavior ships with tests.**
8. **No secrets in the repo or logs:** device secret keys and vault keys live in
   platform secure storage (Android Keystore-wrapped), never in SQLite, logs,
   fixtures, or committed files.
9. **Keep the desktop's layer boundaries intact** where the code is shared: the
   core never imports UI, and transports never see plaintext entity data.

## Mobile-specific rules

1. **One core, two shells.** Domain, HLC, crypto, sync framing, and the SQLite
   schema live in `essencia-core`. Kotlin must not re-implement any of that; if
   the phone needs new behavior, add it to the core and expose it through
   `src/ffi.rs`.
2. **FFI is a narrow door.** `src/ffi.rs` exports plain data only (strings,
   bytes, records). No rusqlite types, no generics, no `unwrap` on user input;
   every error becomes `CoreError` with a secret-free message.
3. **SQLite schema is shared, engine is not.** `migrations/0001..0004` are byte
   copies of the desktop's files and must be re-copied, never edited, when
   desktop migrates. Mobile-only additions are new numbered migrations that stay
   additive (see ADR-0001).
4. **Ordering authority is the HLC.** Never sort synced rows by wall-clock text
   or rowid. Never hard-delete a synced entity — write a tombstone; deletes must
   travel as events.
5. **Transports are dumb.** `essencia-transport` (M2) moves sealed bytes and
   acknowledges them. A LAN peer, an `iroh` relay, or a self-hosted Essentia node
   must never need the vault key.
6. **Capture is instant.** The phone's job is to capture and enqueue, not to
   infer. Heavy AI (vision/text/ASR) runs on the desktop; the phone may add
   lightweight on-device inference later, never as a prerequisite for capture.
7. **Battery and silence.** No polling loops, no wake locks without an explicit
   user-visible session, no background service that the user did not start.
8. **Privacy hardening is part of the feature.** `android:allowBackup="false"`,
   `android:fullBackupContent`/`dataExtractionRules` excluding the vault DB and
   keys, and no analytics, crash reporting, or telemetry SDKs.

## Android shell map (M1)

```
android/app/src/main/java/dev/essencia/mobile/
  MainActivity.kt            Compose host, single-activity
  capture/                   QuickSettings tile, share sheet, screen capture
  essentialkey/              AccessibilityService state machine + Shizuku gate
  sync/                      foreground sync session, QR pairing UI
  core/                      generated UniFFI bindings (do not hand-edit)
```

`AccessibilityService` declares `canRequestFilterKeyEvents="true"` and maps
single/double/triple/long press to capture actions; single press on Nothing OS
additionally requires the *optional* Shizuku `pm disable-user` toggle for the
built-in Essential Space package, always paired with a one-tap restore.
