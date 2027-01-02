#!/usr/bin/env bash
# Essencia release gate (contract: docs/RELEASE_GATE.md).
#
# Wraps the host, Android-build, and on-device gates, prints a pass/fail
# table, and writes a Markdown report under REPORT_DIR (default:
# ${TMPDIR:-/tmp}/essencia-release-gate/release-gate-<sha>.md).
# Exits non-zero on any failed check, so it is safe to use as a hard
# stop-gate before `git tag`.
#
# Gates implemented here: A (host static), B (device smoke), C (Android
# build/tests). Gates D (physical spot-check), E (docs/tag integrity),
# and F (post-CI R8 sanity) are documented in docs/RELEASE_GATE.md; E is
# partially automated below via --tag, D and F stay human/CI.
#
# Usage:
#   scripts/release-gate.sh                 # Gate A only (fast)
#   scripts/release-gate.sh --host          # same as no flag
#   scripts/release-gate.sh --full          # A + B + C; auto-installs the
#                                           # fresh debug APK into *.debug
#   scripts/release-gate.sh --release-build # ADD release APK assemble on
#                                           # top of the debug verify
#   scripts/release-gate.sh --device        # add Gate B (needs adb)
#   scripts/release-gate.sh --pkg PKG       # package for Gate B
#   scripts/release-gate.sh --e2e-suites S  # device-e2e.py suites (default: smoke,ui,mcp,backup)
#   scripts/release-gate.sh --tag v0.x.y    # Gate E tag integrity
#   scripts/release-gate.sh --fixtures      # run C3 AI harness inside Gate B
#   scripts/release-gate.sh --suite SUITE   # C3 suite: llama | litert
#   scripts/release-gate.sh --signed-smoke  # note: signed install is physical
#   scripts/release-gate.sh --ste100-strict # enforce STE100 (default ON)
#   scripts/release-gate.sh --ste100-report-only # diagnostic override only
#
# STE100 policy: strict by default (0 findings at HEAD). Use
# --ste100-report-only only for draft diagnostics, never to pass a tag gate.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

MODE_HOST=0
MODE_DEVICE=0
MODE_RELEASE_BUILD=0
MODE_FULL=0
STE100_STRICT=1
RUN_FIXTURES=0
SUITE="llama"
PKG="dev.essencia.mobile.debug"
E2E_SUITES="smoke,ui,mcp,backup"
TAG=""
SIGNED_SMOKE=0

# Report destination: honour REPORT_DIR, then TMPDIR, then /tmp. The old
# hard-coded /tmp/opencode path belonged to one host only.
REPORT_DIR="${REPORT_DIR:-${TMPDIR:-/tmp}/essencia-release-gate}"
SHA="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
REPORT="$REPORT_DIR/release-gate-$SHA.md"

# Gate rows: "<name>|<status>|<detail>"
ROWS=()
FAILURES=0

mkdir -p "$REPORT_DIR"

log() { printf '  %s\n' "$*"; }

die() { echo "release-gate: $*" >&2; exit 2; }

# --- check bookkeeping ------------------------------------------------------

run_check() {
    # run_check <gate> <name> <command...>
    local gate="$1" name="$2"; shift 2
    local rc=0
    printf '  -> %s\n' "$name"
    if "$@"; then
        ROWS+=("$gate|$name|pass|")
        printf '     [pass] %s\n' "$name"
    else
        rc=$?
        ROWS+=("$gate|$name|fail|exit $rc")
        printf '     [fail] %s (exit %s)\n' "$name" "$rc"
        FAILURES=$((FAILURES + 1))
    fi
    return 0
}

note_row() {
    # note_row <gate> <name> <status> <detail>
    ROWS+=("$1|$2|$3|$4")
    printf '     [%s] %s — %s\n' "$3" "$2" "$4"
    if [ "$3" = "fail" ]; then
        FAILURES=$((FAILURES + 1))
    fi
}

# --- argument parsing -------------------------------------------------------

while [ $# -gt 0 ]; do
    case "$1" in
        --host)          MODE_HOST=1; shift ;;
        --device)        MODE_DEVICE=1; shift ;;
        --full)          MODE_FULL=1; MODE_HOST=1; MODE_DEVICE=1; shift ;;
        --release-build) MODE_RELEASE_BUILD=1; shift ;;
        --pkg)           [ $# -ge 2 ] || die "--pkg needs a value"; PKG="$2"; shift 2 ;;
        --e2e-suites)    [ $# -ge 2 ] || die "--e2e-suites needs a value"; E2E_SUITES="$2"; shift 2 ;;
        --tag)           [ $# -ge 2 ] || die "--tag needs a value"; TAG="$2"; shift 2 ;;
        --signed-smoke)       SIGNED_SMOKE=1; shift ;;
        --ste100-strict)      STE100_STRICT=1; shift ;;
        --ste100-report-only) STE100_STRICT=0; shift ;;
        --fixtures)           RUN_FIXTURES=1; shift ;;
        --suite)              [ $# -ge 2 ] || die "--suite needs a value"; RUN_FIXTURES=1; SUITE="$2"; shift 2 ;;
        -h|--help)       sed -n '2,32p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *)               die "unknown argument: $1" ;;
    esac
done

# A bare invocation must never produce an empty, vacuously-passing report:
# default to Gate A. Gate C alone is meaningless without the host gates.
if [ "$MODE_HOST" -eq 0 ] && [ "$MODE_DEVICE" -eq 0 ] && [ "$MODE_RELEASE_BUILD" -eq 0 ]; then
    MODE_HOST=1
fi

printf 'release-gate: sha=%s pkg=%s\n' "$SHA" "$PKG"
[ "$STE100_STRICT" -eq 1 ] && log "STE100: strict" || log "STE100: report-only (diagnostic override)"

# --- Gate A: host static gates ---------------------------------------------

gradle_java_args() {
    # Pass the JDK explicitly when one is configured or the repo default
    # exists, so a stray JAVA_HOME never silently picks the wrong JDK.
    local candidate="${JAVA_HOME:-$HOME/opt/jdk-21}"
    if [ -x "$candidate/bin/java" ]; then
        printf '%s' "-Dorg.gradle.java.home=$candidate"
    fi
}

run_gate_a() {
    printf '\n[Gate A] host static gates\n'
    run_check A "cargo-fmt" cargo fmt --check
    run_check A "cargo-check" cargo check --workspace
    run_check A "cargo-clippy" cargo clippy --workspace --all-targets -- -D warnings
    run_check A "cargo-clippy-core-nodeps" \
        cargo clippy -p essencia-core --no-default-features --all-targets -- -D warnings
    run_check A "cargo-clippy-ffi" \
        cargo clippy -p essencia-mobile-ffi --all-targets -- -D warnings
    run_check A "cargo-test-workspace" cargo test --workspace
    run_check A "cargo-test-core-nodeps" cargo test -p essencia-core --no-default-features
    run_check A "cargo-test-transport-iroh" cargo test -p essencia-transport --features iroh
    # Dot Matrix icon drawables regenerate from one script; the check
    # catches drift between the drawables and their generator (no
    # sibling-checkout dependency, always runs).
    run_check A "notices-check" python3 scripts/check-notices.py
    run_check A "icons-check" python3 scripts/gen_icons.py --check
    run_check A "mascots-check" python3 scripts/gen_mascots.py --check
    # gen_tokens.py needs the desktop sibling checkout. Skip cleanly when
    # neither ESSENCIA_DESKTOP_REPO nor the default sibling file exists —
    # same pattern as the CI hygiene job. An explicit ESSENCIA_DESKTOP_REPO
    # always runs the check, so an invalid path fails loudly.
    if [ -n "${ESSENCIA_DESKTOP_REPO:-}" ] || [ -f ../essencia-desktop/design/TOKENS.toml ]; then
        run_check A "tokens-parity" python3 scripts/gen_tokens.py --check
    else
        note_row A "tokens-parity" "skip" \
            "desktop sibling checkout absent (../essencia-desktop/design/TOKENS.toml)"
    fi

    if [ "$STE100_STRICT" -eq 1 ]; then
        run_check A "ste100" python3 scripts/check-ste100-docs.py
    else
        # Report-only until the staged rewrite lands (SKILL.md §6).
        python3 scripts/check-ste100-docs.py --report-only || true
        note_row A "ste100" "unverified" "report-only (strict mode disabled via --ste100-report-only)"
    fi
}

# --- Gate C: Android build, lint, JVM tests, Paparazzi ----------------------

run_gate_c() {
    printf '\n[Gate C] Android build + tests\n'
    local java_home_arg
    java_home_arg="$(gradle_java_args)"
    local gradle_args=()
    [ -n "$java_home_arg" ] && gradle_args+=("$java_home_arg")
    gradle_args+=(-PessenciaAbis=arm64-v8a)

    # The debug verify always runs (Gate C contract: assembleDebug +
    # lintDebug + testDebugUnitTest + Paparazzi). --release-build ADDS the
    # R8 assembleRelease pass — it never replaces the debug verify.
    run_check C "gradle-debug-verify" \
        env bash -c "cd android && ./gradlew ${gradle_args[*]} :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug"
    if [ "$MODE_RELEASE_BUILD" -eq 1 ]; then
        run_check C "gradle-assemble-release" \
            env bash -c "cd android && ./gradlew ${gradle_args[*]} :app:assembleRelease"
    fi
}

run_gate_proguard() {
    # R8 keeps what the native side references by name. Rust marks foreign
    # traits with `#[uniffi::export(with_foreign)]` (attribute macro syntax,
    # never `@uniffi`); their generated Kotlin lives under `uniffi.**`, and
    # litertlm-android 0.21.0 ships no consumer proguard.txt (v0.6.0 broke
    # without this rule). Fail only when a required keep rule is missing —
    # never guess at class names, so there are no false positives.
    printf '\n[Gate C] R8 keep-rule parity\n'
    local rules="android/app/proguard-rules.pro"
    if [ ! -f "$rules" ]; then
        note_row C "proguard-rules" "fail" "$rules is missing"
        return
    fi

    local traits
    traits="$(grep -rhA3 'uniffi::export(with_foreign)' crates/ --include='*.rs' 2>/dev/null \
        | grep -oE 'pub trait [A-Za-z0-9_]+' | awk '{print $3}' | sort -u || true)"
    local count
    count="$(printf '%s\n' "$traits" | grep -c . || true)"
    note_row C "proguard-foreign-traits" "pass" \
        "${count} with_foreign trait(s): $(printf '%s ' $traits)"

    local required=("uniffi." "com.google.ai.edge.litertlm.")
    local needle
    for needle in "${required[@]}"; do
        if grep -q -- "-keep class ${needle}" "$rules"; then
            note_row C "proguard-keep-${needle%.}" "pass" "keep rule present"
        else
            note_row C "proguard-keep-${needle%.}" "fail" \
                "missing -keep class ${needle}**"
        fi
    done
}

# --- Gate B: on-device smoke ------------------------------------------------

run_gate_b() {
    printf '\n[Gate B] device smoke\n'
    if ! command -v adb >/dev/null; then
        note_row B "adb-smoke" "fail" "adb not on PATH"
        return
    fi
    # Fresh-install guard (hard safety): only *.debug packages ever get an
    # auto-install, so a signed dev.essencia.mobile install is never
    # touched. Gate C just built this APK, so installing it first makes
    # the smoke test the exact commit being gated.
    if [ "$MODE_FULL" -eq 1 ] && [ "$MODE_DEVICE" -eq 1 ]; then
        case "$PKG" in
            *.debug)
                local apk="android/app/build/outputs/apk/debug/app-debug.apk"
                if [ -f "$apk" ] && adb install -r "$apk"; then
                    note_row B "debug-install" "pass" \
                        "installed $apk into $PKG"
                else
                    note_row B "debug-install" "fail" \
                        "could not install $apk into $PKG"
                fi
                ;;
            *)
                note_row B "debug-install" "unverified" \
                    "PKG is not *.debug — auto-install skipped (never touch a signed install)"
                ;;
        esac
    fi
    local smoke_args=(--pkg "$PKG")
    if [ "$RUN_FIXTURES" -eq 1 ]; then
        smoke_args+=(--suite "$SUITE")
    fi
    if ! scripts/adb-smoke.sh "${smoke_args[@]}"; then
        note_row B "adb-smoke" "fail" "adb-smoke.sh exited non-zero"
    else
        note_row B "adb-smoke" "pass" "C1-C6 passed"
    fi
    case "$PKG" in
        *.debug)
            if ! python3 scripts/device-e2e.py --pkg "$PKG" --suites "$E2E_SUITES"; then
                note_row B "device-e2e" "fail" "device-e2e.py ($E2E_SUITES) exited non-zero"
            else
                note_row B "device-e2e" "pass" "suites=$E2E_SUITES passed"
            fi
            ;;
        *)
            note_row B "device-e2e" "unverified" \
                "PKG is not *.debug — device-e2e.py skipped (never touch a signed install)"
            ;;
    esac
    if [ "$SIGNED_SMOKE" -eq 1 ]; then
        note_row B "signed-smoke" "unverified" \
            "signed release install is physical (docs/RELEASE_GATE.md Gate D)"
    fi
}

# --- Gate E: docs + tag integrity (partial) ---------------------------------

run_gate_e() {
    printf '\n[Gate E] docs / tag integrity\n'
    if [ -z "$TAG" ]; then
        note_row E "tag-integrity" "unverified" "pass --tag to check the annotated tag"
        return
    fi
    local obj_type
    obj_type="$(git cat-file -t "$TAG" 2>/dev/null || echo missing)"
    if [ "$obj_type" != "tag" ]; then
        note_row E "tag-integrity" "fail" "'$TAG' is not an annotated tag"
        return
    fi
    local message
    message="$(git tag -l --format='%(contents)' "$TAG")"
    if [ -z "${message// }" ]; then
        note_row E "tag-integrity" "fail" "'$TAG' has no changelog body (AGENTS.md rule 6)"
        return
    fi
    if printf '%s' "$message" | grep -qiE "features|fixes|refactor|ci|docs|^### "; then
        note_row E "tag-integrity" "pass" "annotated with grouped changelog"
    else
        note_row E "tag-integrity" "fail" "changelog lacks Features/Fixes/Refactors/CI groups"
    fi

    if [ -f "CHANGELOG.md" ] && grep -qE "^## \[${TAG}\]" "CHANGELOG.md"; then
        note_row E "changelog-heading" "pass" "CHANGELOG.md contains ## [$TAG]"
    else
        note_row E "changelog-heading" "fail" "CHANGELOG.md missing ## [$TAG]"
    fi

    local whats_new="docs/releases/${TAG}-whats-new.md"
    if [ -f "$whats_new" ]; then
        if python3 scripts/check-ste100-docs.py --file "$whats_new"; then
            note_row E "whats-new-ste100" "pass" "$whats_new passed STE100"
        else
            note_row E "whats-new-ste100" "fail" "$whats_new failed STE100"
        fi
    else
        note_row E "whats-new-ste100" "fail" "missing $whats_new"
    fi

    if [[ "$TAG" =~ ^v([0-9]+)\.([0-9]+)\.([0-9]+)(-[0-9A-Za-z.-]+)?$ ]]; then
        local major="${BASH_REMATCH[1]}" minor="${BASH_REMATCH[2]}" patch="${BASH_REMATCH[3]}"
        local code=$(( 10000 + 10#$major * 10000 + 10#$minor * 100 + 10#$patch ))
        local fastlane="fastlane/metadata/android/en-US/changelogs/${code}.txt"
        if [ -f "$fastlane" ]; then
            local bytes
            bytes="$(wc -c < "$fastlane" | tr -d ' ')"
            if [ "$bytes" -le 500 ] && python3 scripts/check-ste100-docs.py --file "$fastlane"; then
                note_row E "fastlane-changelog" "pass" "$fastlane (${bytes}B <= 500B, STE100 ok)"
            else
                note_row E "fastlane-changelog" "fail" "$fastlane (${bytes}B or STE100 failed)"
            fi
        else
            note_row E "fastlane-changelog" "fail" "missing $fastlane"
        fi
    else
        note_row E "fastlane-changelog" "fail" "could not derive versionCode from '$TAG'"
    fi
}

# --- run --------------------------------------------------------------------

[ "$MODE_HOST" -eq 1 ] && run_gate_a
# Gate C runs for --full AND --release-build alike: the debug verify is
# the gate contract, --release-build only adds the R8 pass on top.
if [ "$MODE_FULL" -eq 1 ] || [ "$MODE_RELEASE_BUILD" -eq 1 ]; then
    run_gate_c
fi
[ "$MODE_DEVICE" -eq 1 ] && run_gate_b
# The keep-rule parity check is cheap grep work, so it always runs — it is
# the only automated guard against the R8 class of release regression.
run_gate_proguard
[ -n "$TAG" ] && run_gate_e

# --- report -----------------------------------------------------------------

{
    printf '# Release gate report\n\n'
    printf -- '- SHA: `%s`\n' "$SHA"
    printf -- '- Package: `%s`\n' "$PKG"
    printf -- '- STE100: %s\n' \
        "$([ "$STE100_STRICT" -eq 1 ] && echo strict || echo report-only)"
    printf -- '- Result: %s\n\n' \
        "$([ "$FAILURES" -eq 0 ] && echo pass || echo fail)"
    printf '| Gate | Check | Status | Detail |\n| --- | --- | --- | --- |\n'
    for row in "${ROWS[@]}"; do
        IFS='|' read -r gate name status detail <<<"$row"
        printf '| %s | %s | %s | %s |\n' "$gate" "$name" "$status" "$detail"
    done
} >"$REPORT"

printf '\nrelease-gate table:\n'
printf '  %-6s %-26s %-11s %s\n' "GATE" "CHECK" "STATUS" "DETAIL"
for row in "${ROWS[@]}"; do
    IFS='|' read -r gate name status detail <<<"$row"
    printf '  %-6s %-26s %-11s %s\n' "$gate" "$name" "$status" "$detail"
done

printf '\nreport: %s\n' "$REPORT"
if [ "$FAILURES" -ne 0 ]; then
    printf 'release-gate: %d check(s) failed\n' "$FAILURES"
    exit 1
fi
printf 'release-gate: all checks passed\n'