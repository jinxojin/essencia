# Release gate contract

This document is the binding pre-tag contract for a Essencia Mobile release.
`AGENTS.md` rule 9 makes it a hard stop-gate: **never run `git tag` unless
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
- Machine output lands in `/tmp/opencode/release-gate-<sha>.md` plus the
  per-check artifacts named in each gate. Attach or quote paths, not
  reconstructed numbers.

## Gate map

| Gate | What it proves | Automated | Owner |
| --- | --- | --- | --- |
| A | Host static correctness | `scripts/release-gate.sh --host` | script |
| B | The app runs and stays clean on a device | `scripts/adb-smoke.sh` | script |
| C | Android build, lint, JVM tests, screenshot goldens | `scripts/release-gate.sh` (Gate C) | script |
| D | Physical behaviour no tooling can reach | human finger/ear pass | maintainer |
| E | Docs and tag integrity | partial (`--tag`) | script + maintainer |
| F | Shipped APK survived R8 | post-CI check | maintainer |

`--full` runs A, B, and C. Gates D, E, and F are not in `--full` because
they need a human or a CI run: D needs a finger, F needs the pushed tag.
A tag may only be cut after D, E, and F are also satisfied.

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
| tokens-parity | `python3 scripts/gen_tokens.py --check` |
| ste100 | `python3 scripts/check-ste100-docs.py` |

Threshold: **zero** failures, zero clippy warnings (`-D warnings`). Never
silence a warning with `#[allow(...)]` to pass this gate (`AGENTS.md` rule 3).

`tokens-parity` fails when `theme/GeneratedTokens.kt` drifts from the
desktop `design/TOKENS.toml`. Fix it by regenerating, then mirror the
desktop change per the parity rule in `AGENTS.md`.

### STE100 gate state (read this before flipping it)

The staged copy rewrite is **not** complete. Until it lands, the script runs
the linter with `--report-only`: findings print, and the gate still passes.
That is deliberate — a strict gate on an unfinished rewrite would block every
release for a reason unrelated to code health.

Pass `--ste100-strict` to make STE100 findings fail Gate A. Flip it in
**Commit 4** of the rewrite plan (`.agents/skills/essencia-ste100-copy/SKILL.md`
§6), when the finding count reaches zero. Do not flip it earlier.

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

Debug verification (default):

```sh
cd android && ./gradlew -PessenciaAbis=arm64-v8a \
  :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug
```

Release assemble (`--release-build`):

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

It checks that the tag is **annotated** (`git cat-file -t` = `tag`) and that
its body carries grouped changelog sections (Features / Fixes / Refactors /
CI-Docs) per `AGENTS.md` rule 6.

The maintainer still confirms, by hand:

- `README.md`, `CONTRIBUTING.md`, `CHANGELOG.md`, `docs/DESIGN_SYNC.md`,
  `docs/DEVICE_VERIFICATION.md`, and `TASKS.md` reflect the actual diff
  (`AGENTS.md` rule 7).
- Every shared-contract change has a matching `docs/DESIGN_SYNC.md` +
  `TASKS.md` entry in the same commit (`AGENTS.md` rule 1).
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
| `scripts/release-gate.sh` | Gate A/B/C wrapper, table, `/tmp/opencode/release-gate-<sha>.md` |
| `scripts/adb-smoke.sh` | Gate B C1–C6 matrix |
| `scripts/check-ste100-docs.py` | STE100 copy linter (Gate A) |
| `scripts/device-perf.sh` | framestats snapshots (used by C4) |
| `scripts/gen_tokens.py` | token parity (Gate A) |
| `tools/device_bench/run_fixtures.py` | AI/pipeline harness (C3) |

`release-gate.sh` exits 0 only when every executed check passed. `skip` and
`unverified` rows do not fail the run — they must be resolved or recorded
before the tag, because they are not evidence of a pass.