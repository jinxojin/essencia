# TASKS.md — Essencia Mobile roadmap

Each milestone gates on `cargo fmt --check`, `cargo check`,
`cargo clippy --all-targets --all-features -- -D warnings`, `cargo test`
(Android adds `./gradlew lintDebug testDebugUnitTest`).

## M0 — Shared core — ✅ done (2026-12-09)
- [x] Cargo workspace: `crates/essencia-core`, GPL-3.0-or-later, `publish = false`.
- [x] UUIDv7 entity ids + 16-hex device ids.
- [x] HLC with `observe`/`tick`, fixed-width sortable encoding, clock-skew tests.
- [x] Domain records mirroring the desktop schema + normalized tags.
- [x] X25519 identity, vault key, ChaCha20-Poly1305 sealed envelopes with
  device/event AAD, BLAKE3 content hashing.
- [x] Append-only sealed event log, LWW conflict rule, tombstones.
- [x] `SyncEngine`: stamp local edits, seal into the log, page outbound
  batches, apply peer batches (dedupe → conflict rule → write), header stamps
  win over payload stamps.
- [x] Shared migrations `0001..0004` (copied) + additive `0005_sync_columns.sql`.
- [x] `rusqlite` store with FTS5 search, tag rewrite, event paging, peer table.
- [x] `ESSA1:` QR pairing payload + human fingerprint.
- [x] UniFFI boundary; `cdylib` builds and Kotlin bindings generate (verified).
- [x] 48 tests green (43 unit, 4 two-device convergence, 1 desktop migration
  parity); clippy clean with `-D warnings`; release `cdylib` builds.

## M1 — Android shell — ☐ scaffolded, not built
- [ ] Install Android SDK + NDK, `cargo-ndk`, JDK 21; document versions in
  `android/README.md`.
- [ ] Gradle project (Kotlin 2.x, Compose BOM, minSdk 31 / target 36).
- [ ] `cargo-ndk` + `uniffi-bindgen` Gradle tasks wiring `essencia-core`.
- [ ] Single-activity Compose shell mirroring the desktop's monochrome design
  tokens and six-tab settings drill-down.
- [ ] Capture entry points: Quick Settings `TileService`, share sheet,
  `AccessibilityService.takeScreenshot()` (Android 11+), in-app compose.
- [ ] Foreground voice recorder (WAV) → event enqueue; no upload without a
  visible session.
- [ ] Privacy hardening: `allowBackup=false`, `dataExtractionRules`, no backup of
  DB/keys, no analytics.
- [ ] Review-before-commit inbox + recoverable 30-day trash.

## M2 — Essential Key remapper — ☐
- [ ] `AccessibilityService` with `canRequestFilterKeyEvents="true"` and a
  single/double/triple/long-press state machine with debounce.
- [ ] Action targets: silent screenshot, voice, text capture, open search.
- [ ] Optional Shizuku (`dev.rikka.shizuku:api`) one-tap "disable Nothing
  Essential Space" toggle with an equally reachable restore.
- [ ] Graceful degradation on non-Nothing devices (tile/share only).

## M3 — Transport & pairing UI — ◐ in progress
- [x] `essencia-transport` crate: `EventBatch`/`Ack` framing (length-prefixed
  JSON), ACK/cursor logic, two-device byte-pipe handoff tests (13 tests).
- [ ] `iroh` 1.6 endpoint + mDNS LAN discovery + `iroh-blobs` media transfer
  (needs an ADR for the new dependencies).
- [ ] QR scan screen (camera) + fingerprint comparison + peer management.
- [ ] Self-hosted Essentia node client (HTTP/WebDAV) with offline outbox.
- [ ] Battery/thermal validation: sync session budget, no polling.

## M4 — Desktop interop — ☐ (coordination with desktop team)
- [ ] Desktop ADR adopting `essencia-core` + `0005_sync_columns.sql`.
- [ ] Desktop ingress: apply `EventBatch` through the same `should_apply`.
- [ ] End-to-end test: phone capture → desktop AI tags → phone sees tags.
