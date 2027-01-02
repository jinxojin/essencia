# Release gate contract

This document is the binding pre-tag contract for a Essencia Mobile release.
`AGENTS.md` rule 10 makes it a hard stop-gate: **never run `git tag` unless
`scripts/release-gate.sh --full` exits 0.**

The gate exists because a release is irreversible. A tag publishes an APK,
notices, and a changelog to GitHub, and users install it over their real
vault. Every gate below checks something the previous gates cannot see.

Evidence rules:

- Every gate run appends one row to the **Results log** in
  `docs/DEVICE_VERIFICATION.md` (date, build SHA or tag, device, rows
  passed, notes). A gate with no log row did not run.
- Record what you observed, not what you expect. A skipped row stays
  `skip`/`unverified` — never rewrite it to `pass`.
- Machine output lands in
  `${TMPDIR:-/tmp}/essencia-release-gate/release-gate-<sha>.md` (set
  `REPORT_DIR` to override) plus the per-check artifacts named in each
  gate. Attach or quote paths, not reconstructed numbers.

## Gate map

| Gate | What it proves | Automated | Owner |
| --- | --- | --- | --- |
| A | Host static correctness | `scripts/release-gate.sh --host` | script |
| B | Fresh debug install runs cleanly + every changed feature verified live | `scripts/adb-smoke.sh` + Gate B2 matrix | script + delegate agent |
| C | Android debug verify, lint, JVM tests, goldens (+ R8 release build) | `scripts/release-gate.sh` (Gate C) | script |
| D | Physical behaviour no tooling can reach | human finger/ear pass | maintainer |
| E | Docs and tag integrity | partial (`--tag`) | script + maintainer |
| F | Shipped APK survived R8 | post-CI check | maintainer |

`--full` runs A, C (debug verify + optional R8 `--release-build`), fresh
`.debug` install, and B (`adb-smoke`). **Before creating or pushing any
`vX.Y.Z` tag (before CI builds it), the delegate agent must also complete
Gate B2 (live on-device verification of every feature/fix since the prior
tag on `dev.essencia.mobile.debug`).** Gates D, E, and F finish release sign-off.

## Gate A — host static gates

Command:

```sh
scripts/release-gate.sh --host
```

Checks, each of which must exit 0:

| Check | Command |
| --- | --- |
| cargo-fmt | `cargo fmt --check` |
| cargo-check | `cargo check --workspace` |
| cargo-clippy | `cargo clippy --workspace --all-targets -- -D warnings` |
| cargo-clippy-core-nodeps | `cargo clippy -p essencia-core --no-default-features --all-targets -- -D warnings` |
| cargo-clippy-ffi | `cargo clippy -p essencia-mobile-ffi --all-targets -- -D warnings` |
| cargo-test-workspace | `cargo test --workspace` |
| cargo-test-core-nodeps | `cargo test -p essencia-core --no-default-features` |
| cargo-test-transport-iroh | `cargo test -p essencia-transport --features iroh` |
| notices-check | `python3 scripts/check-notices.py` |
| icons-check | `python3 scripts/gen_icons.py --check` |
| mascots-check | `python3 scripts/gen_mascots.py --check` |
| tokens-parity | `python3 scripts/gen_tokens.py --check` |
| ste100 | `python3 scripts/check-ste100-docs.py` |

Threshold: **zero** failures, zero clippy warnings (`-D warnings`). Never
silence a warning with `#[allow(...)]` to pass this gate (`AGENTS.md` rule 4).

`tokens-parity` fails when `theme/GeneratedTokens.kt` drifts from the
desktop `design/TOKENS.toml`. Fix it by regenerating, then mirror the
desktop change per the parity rule in `AGENTS.md`. The gate skips this
check with a `skip` row when the desktop sibling checkout
(`../essencia-desktop/design/TOKENS.toml`) is absent and
`ESSENCIA_DESKTOP_REPO` is unset; set `ESSENCIA_DESKTOP_REPO` to point
the check at another copy, and an invalid path fails loudly.

### STE100 gate state

The staged copy rewrite landed with `0` findings (`check-ste100-docs.py`).
`scripts/release-gate.sh` now enforces STE100 **strictly by default**
(exits non-zero on any finding). `--ste100-report-only` exists only for
draft diagnostics and may never be used to pass a pre-tag release gate.

## Gate B — device smoke (C1–C6)

Command:

```sh
scripts/adb-smoke.sh                      # C1, C2, C4, C5, C6
scripts/adb-smoke.sh --fixtures           # add C3 (llama.cpp suite)
scripts/adb-smoke.sh --suite litert       # C3 with the LiteRT-LM suite
scripts/adb-smoke.sh --serial SERIAL      # pick a device
scripts/adb-smoke.sh --pkg PKG            # default dev.essencia.mobile.debug
```

| Check | What it proves | Pass threshold |
| --- | --- | --- |
| C0-device | an adb device is attached | `adb get-state` = `device` |
| C0-package | the target package is installed | `pm path` non-empty |
| C1-launch | the app launches and survives | `pidof` non-empty after `am start` |
| C2-crash | no crash in logcat | 0 `FATAL EXCEPTION` / `AndroidRuntime` / `ANR in <pkg>` lines |
| C3-fixtures | the committed AI/pipeline harness passes | `run_fixtures.py` exit 0 (suite `llama` or `litert`) |
| C4-gfxinfo | frame pacing is acceptable | janky % ≤ `SMOKE_JANKY_PCT_MAX` (default 20) |
| C5-meminfo | memory is bounded | `TOTAL PSS` ≤ `SMOKE_MEM_PSS_KB_MAX` (default 1.5 GB) |
| C6-secrets | no secret-shaped log line | 0 matches (values are never printed) |

C3 reuses `tools/device_bench/run_fixtures.py`; C4 reuses
`scripts/device-perf.sh dump`. C4 skips when the app is idle (no framestats),
which is a `skip`, not a pass — drive the UI first, then re-run.

### Gate B2 — changed-feature on-device verification (mandatory pre-tag)

Automated launch/tab-switch smoke (`C0`–`C6`) catches crashes, jank, and
leaks — **not** broken buttons, wrong states, or regressions in new features.
Before creating or pushing any `vX.Y.Z` tag (before CI builds the release),
the delegate agent must:

1. **Enumerate the delta:** run `git log --oneline <prev-tag>..HEAD` and list
   every user-facing feature, UI flow, edge state, and bug fix added or
   changed in this release.
2. **Test the exact commit on `dev.essencia.mobile.debug`:** `--full` installs
   the freshly built `app-debug.apk` onto `*.debug` before `adb-smoke.sh`
   (never test a stale APK, and **never** uninstall, clear, or overwrite
   `dev.essencia.mobile`).
3. **Exercise every changed flow live on-device:** tap/drive each feature over
   ADB (including error/empty/cancel/revisit states and copy changes), capture
   UI dumps/screenshots or logcat lines as evidence, and record each row in
   `docs/DEVICE_VERIFICATION.md` (`pass`, `fail`, or `skip` with the exact
   reason). Launch smoke alone is **never** a substitute for testing changed
   features.
4. **Run AI harness when inference/core/routing changed:** if any commit since
   `<prev-tag>` touched `crates/essencia-inference/`, search/schema migrations,
   prompts, `LiteRtEngineDriver.kt`, `CaptureProcessor.kt`, `AskVault*`, or
   model routing, run `C3-fixtures` for **both** `llama.cpp`
   (`--full --fixtures --suite llama`) and `LiteRT-LM`
   (`scripts/adb-smoke.sh --pkg dev.essencia.mobile.debug --suite litert`).
5. **Stop on any `fail` or unapproved `skip`:** do **not** run `git tag` or
   push the tag to CI until every `fail` is fixed and re-verified, and any
   physically untestable `skip` is explicitly surfaced to the maintainer.

### Safety lock (do not weaken this)

`scripts/adb-smoke.sh` **never** runs `adb uninstall`, and runs `pm clear`
only when **both** hold:

1. `--pkg` ends with `.debug`, and
2. `--allow-clear` was passed.

`dev.essencia.mobile` (the signed release install, which holds the real
vault) therefore cannot be cleared or removed by any gate script. A
`--clear` without `--allow-clear` is a hard error, not a silent no-op.

## Gate C — Android build and tests

Runs inside `--full` / `--release-build`. Gradle always gets
`-PessenciaAbis=arm64-v8a`, and `-Dorg.gradle.java.home` when a JDK 21 is
configured (`$JAVA_HOME`, else `~/opt/jdk-21`).

Debug verification (always runs on `--full` and `--release-build`):

```sh
cd android && ./gradlew -PessenciaAbis=arm64-v8a \
  :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug
```

Release assemble (added when `--release-build` is passed; **never** replaces
the debug verification above):

```sh
cd android && ./gradlew -PessenciaAbis=arm64-v8a :app:assembleRelease
```

Threshold: zero errors, zero lint failures, all Paparazzi goldens match.
`verifyPaparazziDebug` is the screenshot golden gate (ADR-0009) — a changed
golden is a deliberate visual change and must be recorded, not accepted
blindly.

### R8 keep-rule parity (always runs, even without `--release-build`)

Cheap grep work, so `scripts/release-gate.sh` runs it on every invocation:

| Check | Rule |
| --- | --- |
| proguard-foreign-traits | every `#[uniffi::export(with_foreign)]` trait in `crates/` is listed |
| proguard-keep-uniffi | `-keep class uniffi.** { *; }` present |
| proguard-keep-com.google.ai.edge.litertlm | `-keep class com.google.ai.edge.litertlm.** { *; }` present |

Rust marks foreign traits with the attribute macro `#[uniffi::export(with_foreign)]`
— never `@uniffi`. Their generated Kotlin classes live under `uniffi.**`.
`litertlm-android` 0.21.0 ships no consumer `proguard.txt`, so v0.6.0 broke
until the LiteRT rule was added; that regression class is what these three
checks guard. The check fails only when a required keep rule is missing — it
never guesses class names, so it reports no false positives.

## Gate D — physical spot-check

Human pass over the rows in `docs/DEVICE_VERIFICATION.md` that adb cannot
reach: Essential Key gestures, composer feel, voice playback quality,
widget rendering, and thermal behaviour. adb keyevents do not reach the
accessibility key filter on Nothing OS, so these rows are physical by
necessity, not preference.

Threshold: every row in the touched feature area passes on the candidate
build. Record the row verdicts, dated, against the SHA.

## Gate E — docs and tag integrity

Partial automation:

```sh
scripts/release-gate.sh --tag v0.x.y
```

It checks that:
- the tag is **annotated** (`git cat-file -t` = `tag`) and its body carries
  grouped changelog sections (Features / Fixes / Refactors / CI-Docs / `### `)
  per `AGENTS.md` rule 7 (`tag-integrity`);
- `CHANGELOG.md` contains `## [<tag>]` (`changelog-heading`);
- `docs/releases/<tag>-whats-new.md` exists and passes
  `scripts/check-ste100-docs.py --file` (`whats-new-ste100`);
- `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` exists, stays
  `<= 500` bytes, and passes `check-ste100-docs.py --file`
  (`fastlane-changelog`).

The maintainer still confirms, by hand:

- `README.md`, `CONTRIBUTING.md`, `CHANGELOG.md`, `docs/DESIGN_SYNC.md`,
  `docs/DEVICE_VERIFICATION.md`, and `TASKS.md` reflect the actual diff
  (`AGENTS.md` rule 8).
- Every shared-contract change has a matching `docs/DESIGN_SYNC.md` +
  `TASKS.md` entry in the same commit (`AGENTS.md` rule 2).
- `docs/DEVICE_VERIFICATION.md` gained a Results log row for this build.

Threshold: annotated tag with a grouped changelog, and no doc drift.

## Gate F — post-CI R8 sanity

Run after the tag pushes and `.github/workflows/release.yml` finishes.
`isMinifyEnabled` + `isShrinkResources` are on for release, so R8 can strip
entry points that only the native side references.

Confirm in the published release:

1. The APK installs and launches on the target device.
2. UniFFI/JNA bindings load — capture, process, and sync all work.
3. The LiteRT-LM engine still initialises (the
   `com.google.ai.edge.litertlm.**` keep rule in `android/app/proguard-rules.pro`
   covers JNI-constructed members; a regression here shows up as lower MTP
   chunk counting).
4. Every `#[uniffi::export(with_foreign)]` trait in `crates/` still crosses
   the bridge. Their generated Kotlin lives under `uniffi.**`, which
   `-keep class uniffi.** { *; }` covers.

Threshold: all four hold. A failure here is a release blocker — do not
close it with a broad `-dontwarn`; add the narrow keep rule and re-run.

## Script reference

| Script | Purpose |
| --- | --- |
| `scripts/release-gate.sh` | Gate A/B/C wrapper, table, `${TMPDIR:-/tmp}/essencia-release-gate/release-gate-<sha>.md` |
| `scripts/adb-smoke.sh` | Gate B C1–C6 matrix |
| `scripts/check-ste100-docs.py` | STE100 copy linter (Gate A) |
| `scripts/device-perf.sh` | framestats snapshots (used by C4) |
| `scripts/gen_tokens.py` | token parity (Gate A) |
| `tools/device_bench/run_fixtures.py` | AI/pipeline harness (C3) |

`release-gate.sh` exits 0 only when every executed check passed. `skip` and
`unverified` rows do not fail the run — they must be resolved or recorded
before the tag, because they are not evidence of a pass.