# AGENTS.md — Essencia Mobile

Always-loaded rules for any agent (human or AI) working in this repository.
This file is the mobile half of a two-repo brain: read
`../essencia-desktop/AGENTS.md`, `docs/ARCHITECTURE.md`, `TASKS.md`,
`docs/DESIGN_SYSTEM.md`, `docs/COMPONENTS.md`, `docs/DESIGN_SYNC.md`
(mobile↔desktop parity register), and `docs/decisions/` before
cross-cutting or UI changes. Nothing here overrides the desktop's ADRs; where
the two disagree, the desktop ADR wins until a new ADR here records the
divergence. The framework is `docs/PRINCIPLES.md` (canonical name **Essencia**);
connectivity is ADR-0003 (P2P-first, self-hosted mailbox, relay opt-in). This
repo's lead does **not** edit the desktop repo — cross-repo needs go through the
coordination protocol in `docs/PRINCIPLES.md`.

## Project identity

Essencia is an **independent** open-source project inspired by the design
language of Nothing OS. It is not affiliated with, endorsed by, or sponsored by
Nothing Technology Ltd. Never claim affiliation, never ship Nothing assets or
trademarks, and never invent undocumented Nothing MCP or Essential Key
capabilities — record unknowns as unknown and stop.

## Execution discipline (OpenCode / agent guardrails)

1. **Verify before citing.** Never state file paths, line numbers, schema
   columns, or test counts from memory. Read or grep the file first, then cite
   only what you directly observed.
2. **Bidirectional parity lockstep.** Whenever a change touches a shared
   contract (AI extraction `SYSTEM_PROMPT`, model presets, `design/TOKENS.toml`
   parity, `essencia-core`/`essencia-transport`, migrations, backup schema,
   reminders, or user-facing parity features), keep desktop
   (`../essencia-desktop`) and mobile in lockstep: mirror the change in
   both repos when orchestrated jointly, or record the exact discrepancy/action
   in `docs/DESIGN_SYNC.md` and `TASKS.md` in the **same commit**. Update
   `docs/DESIGN_SYNC.md` whenever a gap closes so the register never goes stale.
3. **Tight slice scope ("remaster", not overhaul).** Keep each task focused
   (typically 1–4 files, one clear responsibility). Do not opportunistically
   refactor unrelated modules, reformat untouched files, or broaden scope.
4. **Honest verification only.** Never claim a build, lint, or test passed
   unless you ran the exact command in this turn and observed exit code 0.
   Never silence warnings with `#[allow(...)]` or `@Suppress` to pass a gate.
5. **Stop on unknowns or policy gates.** Do not add dependencies without an
   accepted ADR in `docs/decisions/` first. Do not run `git commit` or
   `git push` unless explicitly asked by the user.
6. **Load the right skill before editing.** Load
   `.agents/skills/essencia-mobile/SKILL.md` for Rust core / FFI / sync /
   transport work, and `.agents/skills/essencia-compose-design/SKILL.md` before
   writing or editing **any** Jetpack Compose UI. For screen layout, hierarchy,
   states, or UI review work, also load
   `.agents/skills/essencia-mobile-ui/SKILL.md` (Nothing-style mobile UX laws
   and screen patterns; the compose-design skill still owns tokens). Write or
   edit any user-facing copy (docs, labels, error text, release notes) with
   `.agents/skills/essencia-ste100-copy/SKILL.md` loaded (ASD-STE100 rules +
   the Essencia Technical Dictionary).
7. **Release tags are two-tier: public "What's New" + technical CHANGELOG.**
   The public tier — GitHub Releases, annotated tag messages, and fastlane
   `changelogs/*.txt` (500-byte F-Droid limit) — uses the energized
   ASD-STE100 "What's New" format: a punchy 2–3 sentence opener,
   outcome-led bold bullets, zero commit SHAs / file paths / ADR numbers /
   class names; exclamations stay in the title/opener of major releases
   only, and every mechanical STE100 rule stays strict. `CHANGELOG.md`
   stays the full technical contributor log (SHAs, ADRs, refactors) and is
   exempt from the STE100 linter. Before drafting either, run
   `git log <prev-tag>..HEAD --oneline` and check `docs/DESIGN_SYNC.md`
   rows dated since the prior tag — every user-facing feature must appear
   (Custom Endpoint and Vault Key were missed once). Save tag-message
   drafts under `docs/releases/vX.Y.Z-whats-new.md` and verify with
   `scripts/check-ste100-docs.py --file <path>` (the default scan also
   covers the fastlane changelogs). `.github/workflows/release.yml`
   surfaces the tag message in the published GitHub Release notes.
8. **Unconditional doc, skill, and screenshot sync.** Before finishing or
   pushing any change (regardless of execution mode — direct, executor, swarm,
   or worker — never skip doc-sync when not delegating), update every affected
   doc, skill, and screenshot strictly from the actual diff:
   - `CaptureAccessibles` / defaults / UI screens / Settings copy → `README.md`,
     `docs/COMPONENTS.md`, `.agents/skills/essencia-mobile-ui/SKILL.md`, and
     retake affected `docs/assets/screen-*.png` (verify visually; no stale
     defaults, contradictions, or private/clipboard data).
   - AI prompts (`SYSTEM_PROMPT`) / model packs / Local API →
     `docs/AI_PROCESSING.md`, `README.md`, `docs/DESIGN_SYNC.md`,
     `.agents/skills/essencia-mobile/SKILL.md`.
   - `Cargo.toml` / `build.gradle.kts` deps → ADR first +
     `THIRD_PARTY_NOTICES.md`.
   - New or superseding ADRs → `docs/decisions/README.md`.
   Avoid hardcoded rule/test counts in prose headings or summaries.
9. **Zero-regression gate (worker and orchestrator).** Before finishing or
   accepting ANY code change (whether authored directly or delegated), read the
   **full** `git diff` of every modified production file — never rely on
   summaries, partial diffs, or green tests alone — and actively audit for:
   - **Invariant preservation:** comments, ADR rules, and existing guards
     around touched lines (never remove/invert a guard without proving it is
     obsolete).
   - **Compose hot-path performance:** animated state (`Animatable.value`) and
     animated insets (`WindowInsets.ime`) never read in composition phase across
     heavy subtrees; synchronous frame-1 viewport/geometry seeding; stable
     `.pointerInput` keys via `rememberUpdatedState`; never disabling focused
     `TextField`s mid-exit; parallel `coroutineScope { launch { ... } }` exits
     with zero trailing dead `delay()`s; `FastOutLinearInEasing` for off-screen
     slide-outs.
   - **Threading, lifecycle & races:** Compose `mutableStateOf` strictly on
     main thread; blocking I/O/FFI off-main; concurrent teardown/timeout races
     serialized; cancellation/save cleanup under `NonCancellable` or
     process-scoped scopes when a UI exits mid-save.
   - **Caller & behavior compatibility:** unchanged callers, error contracts,
     defaults, and security boundaries remain intact.
10. **Release tags need a passed gate + full on-device feature verification
   (hard stop).** Never run `git tag` or push a `vX.Y.Z` tag (which triggers
   the CI release build) unless ALL of the following pass for the exact SHA
   being tagged:
   - `scripts/release-gate.sh --full --release-build --pkg dev.essencia.mobile.debug`
     exits 0 (Gate A + strict STE100 + Gate C debug verify + R8
     `assembleRelease` + fresh `app-debug.apk` install onto
     `dev.essencia.mobile.debug` + Gate B `adb-smoke` C0–C6 + mandatory
     `scripts/device-e2e.py --suites smoke,ui,mcp,backup` + ProGuard parity).
   - **On-device changed-feature verification (Gate B2):** the delegate agent
     enumerates every user-facing feature and fix in
     `git log <prev-tag>..HEAD` and exercises each one live on the freshly
     installed `dev.essencia.mobile.debug` build (never `dev.essencia.mobile`)
     with observed UI/logcat evidence — launch smoke alone is **not** enough.
     When inference, prompts, schema, model routing, `LiteRtEngineDriver`,
     `CaptureProcessor`, or `AskVault` changed, pass `--fixtures` (both
     `llama` and `litert` suites) so `C3-fixtures` runs too.
   - Any feature that cannot be exercised on the connected device stays
     `skip`/`unverified` with a concrete reason and must be surfaced to the
     user before tagging.
   - Gates D/E/F in `docs/RELEASE_GATE.md` are satisfied. Never weaken a gate,
     threshold, or safety lock to make it pass.

## Delivery lifecycle (5 mandatory stages)

Every non-trivial change walks all five stages, in order. Skipping a stage is
the usual cause of a regression that green tests miss.

1. **Scope & blast-radius map.** Before editing, list every file you will
   touch and every caller, test, comment, ADR, and doc that depends on those
   lines. Read them; do not infer them. This is where you find the invariant
   you were about to break. Record the map in the task report.
2. **Failure/edge states.** Enumerate and handle the **six** states below for
   the code you touch. A state that genuinely does not apply must be stated as
   not-applicable with a reason, never left silent.
3. **Full-diff self-audit.** Read the **entire** `git diff` of every modified
   production file and audit it against rule 9. Never audit a summary.
4. **Mechanical host verification.** Run the real commands from the validation
   gate below and quote observed exit codes. `cargo fmt --check`, `cargo check`,
   both clippy passes, the test set, `python3 scripts/gen_tokens.py --check`,
   `python3 scripts/check-ste100-docs.py`, and the Android/Paparazzi gates when
   `android/` or `src/ffi.rs` changed.
5. **Pre-tag release gate.** Before creating or pushing any `vX.Y.Z` tag
   (before CI builds it), `scripts/release-gate.sh --full --release-build`
   (which runs `scripts/adb-smoke.sh` and mandatory `scripts/device-e2e.py`)
   must exit 0 AND the delegate agent must complete Gate B2 (live on-device
   verification of every feature/fix in `git log <prev-tag>..HEAD` on the
   freshly installed `dev.essencia.mobile.debug` build — rule 10). Attach the
   gate report that `scripts/release-gate.sh` writes and log both the gate table
   and the per-feature matrix in `docs/DEVICE_VERIFICATION.md`.

### The six failure/edge states

For every change, walk these six and say what happens:

1. **First run / empty state.** No vault, no captures, no paired device, no
   model pack, fresh install onboarding (ADR-0108). Nothing may crash or show
   fabricated content.
2. **Cancellation and mid-flight teardown.** The user leaves mid-save, mid-stream,
   or mid-sync; the process is killed; a timeout races a completion. Cleanup must
   run under `NonCancellable` or a process-scoped scope, and partial writes must
   not survive.
3. **Permission and scope denial.** Notification, microphone, overlay, and Local
   API scope denial (`scope_disabled`, ADR-0106) plus the Shizuku gate. Deny
   paths must degrade honestly, never silently succeed.
4. **No network / no peer / transport loss.** Airplane mode, an unreachable
   mailbox, a dropped LAN peer, a dead relay (ADR-0003). Sync must retry and
   report a copyable status, never invent progress.
5. **Resource pressure.** Low memory, LMKD kills, thermal throttling, a large
   library, and model RAM contention between engines (the `release` hook). No
   wake locks, no polling loops, no background service.
6. **Data-version and integrity edge.** Schema migration (`PRAGMA user_version`),
   a restore from backup, a tombstone replay, and trash restore/purge. Ordering
   stays on the HLC; deletes stay tombstones.

## Rules inherited from Essencia Desktop (adapted, not weakened)

1. **License:** GPL-3.0-or-later everywhere, `publish = false`, no proprietary
   dependencies. MIT/Apache-2.0 crates are compatible; anything else (including
   MPL-2.0 like `uniffi`) requires an explicit ADR note and notice in
   `THIRD_PARTY_NOTICES.md`.
2. **Design tokens are canonical (`design/TOKENS.toml` in desktop repo).**
   Follow `docs/DESIGN_SYSTEM.md §0` and `docs/COMPONENTS.md` mechanically in
   every Compose pass:
   - Three palettes: **Light**, **Dark**, **Extra Dark (OLED `#000000`)**.
   - **Zero** hardcoded `Color(0x...)` hex literals outside `theme/Tokens.kt`
     / `theme/GeneratedTokens.kt` (generated by `scripts/gen_tokens.py`).
   - **Zero** `MaterialTheme.colorScheme` / `dynamicDarkColorScheme` /
     `dynamicLightColorScheme` — always use `EssenciaTheme.colors`.
   - **Zero** `shadow(`, `shadowElevation`, `tonalElevation`,
     `Brush.linearGradient`, `Brush.radialGradient`, or `blur(`. Depth comes
     from solid surface tiers + `1.dp` hairlines only.
   - **Execute budget:** `EssenciaButtonVariant.Execute` (Essential Yellow fill)
     is **max 1 per screen / modal / bottom sheet**. Signal Red (`#D71921`) is
     strictly for live recording indicators, alerts, and permanent-delete
     destructive actions — never routine buttons.
   - **Typography:** `Doto` display font at `>= 28.sp` only (max 1 hero/metric
     per screen). The repo bundles `doto_medium.ttf` (OFL-1.1) at
     `android/app/src/main/res/font/`, loaded as `DotoMediumFamily`
     (`OnboardingScreen.kt`); no `ndot` family exists. Tabular monospace
     (`fontFeatureSettings = "tnum"`) for all
     counts, timers, timestamps, and sync readouts.
   - **Grid & touch:** Strict `4.dp` spacing grid (`4, 8, 12, 16, 20, 24, 32, 48, 64`),
     card radius `<= 20.dp`, pill/button radius `CircleShape`, minimum `48.dp`
     touch target, bundled vector drawables for icons (never unverified
     Unicode symbols).
   - **Honest copyable status:** Every error and sync status banner must be
     selectable or have a one-tap Copy action.
3. **No fabricated capabilities:** Only implement documented behavior. Never
   fake sync progress, AI results, or hardware capabilities.
4. **Dependencies need an ADR** in `docs/decisions/` before they are added.
5. **New behavior ships with tests.**
6. **No secrets in the repo or logs:** Device secret keys and vault keys live
   in platform secure storage (Android Keystore-wrapped), never in SQLite,
   logs, fixtures, or committed files.
7. **Strict layer boundaries:** `essencia-core` never imports UI; `store`
   (`rusqlite`) and `ffi` (`uniffi`) stay behind optional Cargo features so
   desktop can depend on the pure core (`--no-default-features`) with zero
   SQLite/UniFFI baggage; transports never see plaintext entity data.

## Mobile-specific rules

1. **One core, two shells.** Domain, HLC, crypto, sync framing, and the SQLite
   schema live in `essencia-core`. Kotlin must not re-implement any of that; if
   the phone needs new behavior, add it to the core and expose it through
   `src/ffi.rs`.
2. **FFI is a narrow door.** `src/ffi.rs` exports plain data only (strings,
   bytes, records). No rusqlite types, no generics, no `unwrap` on user input;
   every error becomes `CoreError` with a secret-free message.
3. **SQLite schema is shared, engine is not.** `migrations/0001..0008` are byte
   copies of the desktop's files and must be re-copied, never edited, when
   desktop migrates. `0008_sync_columns.sql` holds the shared sync schema
   (ADR-0001 & ADR-0005); `0009_local_search_index.sql` is the mobile-only
   additive local search index (expanded FTS5 + `capture_embeddings`, ADR-0109,
   deferred on desktop until its FTS queries migrate).
4. **Ordering authority is the HLC.** Never sort synced rows by wall-clock text
   or rowid. Never hard-delete a synced entity — write a tombstone; deletes
   must travel as events. Dual-stamp captures keep USER fields (including
   `tags` and `links`) on `stamp` and AI fields on `ai_stamp` (ADR-0005).
5. **Transports are dumb.** `essencia-transport` moves sealed bytes and
   acknowledges them. A LAN peer, an `iroh` relay, or a self-hosted
   `essencia-node` must never need the vault key.
6. **Capture is instant — AI runs automatically in the foreground
   (ADR-0010, superseding ADR-0008's manual-only trigger).** Capture
   never waits on AI, sync, or network: the save returns first, then the
   capture is enqueued and processed on-device (text, transcription,
   vision) while the app is open. Engines pre-warm on capture
   engagement and stay resident across processes (single-entry cache,
   ADR-0011), unloading after 120 s without processing/recording
   activity — unless the user enables "Keep AI engine always on"
   (ADR-0034), which disables idle unload for the process lifetime
   (still no background service). A Models-screen switch opts out back to
   manual per-capture Process (the button stays for reprocessing).
   Never a background service or wake lock. Phone and desktop AI
   results are interchangeable through the dual-stamp AI field group
   (ADR-0005).
7. **Battery and silence.** No polling loops, no wake locks without an explicit
   user-visible foreground session, no background service the user did not start.
8. **Privacy hardening is part of the feature.** `android:allowBackup="false"`,
   `android:fullBackupContent`/`dataExtractionRules` excluding the vault DB and
   keys, and no analytics, crash reporting, or telemetry SDKs.

## Android shell map (M1)

```
crates/
  essencia-core/             pure domain/HLC/crypto/sync (+store/ffi features)
  essencia-transport/        sealed-byte transport (iroh + LAN discovery)
  essencia-inference/        prompt/pipeline/postprocess/WAV (pure) +
                             native_llama/ module (mod/cache/prefix_disk/
                             vision/bench) + native whisper behind
                             native-llama/native-whisper features
  essencia-local-api/        local HTTP + MCP endpoint on hyper (zero new
                             deps; REST /v1/* + MCP /mcp, ADR-0105 read-only
                             + ADR-0106 opt-in mutable scopes)
  essencia-mobile-ffi/       Android bridge cdylib (UniFFI TransportHandle
                             + LocalApiHandle; `native` feature links llama.cpp
                             text engine)
  essencia-whisper-ffi/      whisper.cpp facade cdylib, dlopened by the
                             bridge (separate ggml copy — ADR-0008 slice 4)
android/app/src/main/java/dev/essencia/mobile/
  EssenciaActivity.kt        thin Compose host (activity, theme, intent
                             extraction); ScaffoldScreen.kt holds the
                             workspace-open + tab shell — keep screen
                             composables in their packages below;
                             InspectorState.kt (inspector state/actions,
                             split out of ScaffoldScreen) + WorkspaceSession.kt
                             (vault adopt/close) + OpenableNames.kt (shared
                             DISPLAY_NAME lookup) are the scaffold helpers
  theme/                     Tokens.kt (public API; delegates canonical
                             values) + GeneratedTokens.kt (generated from
                             desktop TOKENS.toml via scripts/gen_tokens.py),
                             EssenciaTheme.kt
  components/                Reusable Essencia Compose primitives (docs/COMPONENTS.md)
  onboarding/                First-install onboarding flow (ADR-0108): model, hardware, MCP, sync steps
  capture/                   QuickSettings tile, share sheet, VoiceRecorder
  identity/                  Keystore-wrapped device identity/vault cipher
  models/                    model packs, downloader, registry, CpuFeatureGate
  pairing/                   QR show/scan/fingerprint confirm (ADR-0007)
  home/                      ForYouScreen home tab (pending hero + overdue /
                             today / upcoming due-date sections, ADR-0017
                             as amended by ADR-0069/0070; no in-app capture,
                             no events surface) + ForYouData derivations +
                             scaffold-owned CaptureProcessor
                             (intake/recorder/processing), LiteRtDriverHolder
                             (process-scoped experimental driver shared with
                             the debug harness) + ClipboardCaptureController
  library/                   LibraryScreen (filter pills + 2-col masonry
                             DesktopCaptureCard) + CaptureInspectorSheet
  search/                    SearchScreen (result rows for the scaffold-owned
                             query; the field itself is the bottom dock's
                             search-input mode, ADR-0016), AskVaultView,
                             AskVaultController, CoreAskVaultBackend, and
                             EmbeddingIndexer
  settings/                  SettingsScreen: grouped menu (Appearance / Local
                             Models / Capture / Storage / Sync / Local API /
                             About) with per-group drill-down detail pages,
                             desktop settings anatomy (ADR-0014); Trash, Models
                             and Pairing are sub-screens reached from here
  localapi/                  LocalApiService/Store/StateHolder — user-started
                             foreground read-only HTTP + MCP server (ADR-0105)
  assistant/                 VoiceInteractionService trio (ADR-0012)
  trash/                     Trash screen (restore/purge)
  sync/                      foreground SyncService + state holder
  essentialkey/              AccessibilityService state machine + Shizuku gate (M2)
  widget/                    Homescreen widgets (next-task + quick capture)
                             + shortcut trampoline activity (ADR-0097)
  update/                    In-app self-update checker + install receiver (ADR-0092)
  core/ (generated uniffi/)  generated UniFFI bindings (do not hand-edit)
```

Soft size guideline: keep `EssenciaActivity.kt` a thin host (aim ≲600 lines);
extract new screens into their packages (`home/`, `library/`, …) rather
than growing the host composable.

`AccessibilityService` declares `canRequestFilterKeyEvents="true"` and maps
single/double/triple/long press to capture actions; single press on Nothing OS
additionally requires the *optional* Shizuku `pm disable-user` toggle for the
built-in Essential Space package, always paired with a one-tap restore.

## Validation gate (all applicable checks must pass, 0 errors/warnings)

Run from the repo root before declaring work done:

```sh
cargo fmt --check
cargo check --workspace
cargo clippy --workspace --all-targets -- -D warnings
# (not --all-features: the vulkan/opencl spike features, ADR-0101, need
# host Vulkan/OpenCL headers and build Android-cross only.)
cargo clippy -p essencia-core --no-default-features --all-targets -- -D warnings
cargo clippy -p essencia-mobile-ffi --all-targets -- -D warnings
cargo test --workspace
cargo test -p essencia-core --no-default-features
cargo test -p essencia-transport --features iroh
cargo build --release
python3 scripts/gen_tokens.py --check          # desktop TOKENS.toml parity
python3 scripts/gen_icons.py --check           # generated vector icon parity
python3 scripts/gen_mascots.py --check         # generated Pica mascot parity
python3 scripts/check-ste100-docs.py           # user-facing copy (ASD-STE100)
```

`scripts/check-ste100-docs.py` is strict by default inside
`scripts/release-gate.sh` (0 findings at HEAD; pass `--ste100-report-only`
only when diagnosing a draft).

Before any `git tag` (before CI builds the release), run
`scripts/release-gate.sh --full --release-build` and complete Gate B2
changed-feature on-device verification (rule 10; contract in
`docs/RELEASE_GATE.md`).

When touching `ffi.rs`, UniFFI bindings, or anything under `android/`:

```sh
cd android && ./gradlew assembleDebug lintDebug testDebugUnitTest
cd android && ./gradlew :app:verifyPaparazziDebug   # ADR-0009 screenshot goldens
```

Note: `debug` builds use `applicationIdSuffix = ".debug"` (`dev.essencia.mobile.debug`
/ `Essencia Dev`) so local ADB testing coexists with signed release installs
without requiring `keystore.properties` (see `android/README.md`). When adding
or editing launcher shortcuts in `src/main/res/xml/shortcuts.xml`, update
`src/debug/res/xml/shortcuts.xml` to match (`ArchitectureRulesTest` enforces parity).

When touching Compose UI, also run the mechanical grep check in
`.agents/skills/essencia-compose-design/SKILL.md`.
