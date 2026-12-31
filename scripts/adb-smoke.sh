#!/usr/bin/env bash
# On-device smoke checks for Essencia (release-gate Gate B).
#
# Runs the C1-C6 matrix over one attached device and prints a pass/fail
# line per check. C3 reuses the committed debug harness in
# tools/device_bench/run_fixtures.py; C4 reuses scripts/device-perf.sh
# framestats. Nothing here injects physical-key gestures — those stay
# in docs/DEVICE_VERIFICATION.md (adb keyevents do not reach the
# accessibility key filter on Nothing OS).
#
# SAFETY: this script never uninstalls a package and never runs
# `pm clear`. A clear is allowed only when --pkg ends in `.debug`
# AND --allow-clear is passed, so a signed release install
# (dev.essencia.mobile) can never lose the user's vault.
#
# Usage:
#   scripts/adb-smoke.sh                       # C1,C2,C4,C5,C6 (no fixtures)
#   scripts/adb-smoke.sh --fixtures            # add C3 (llama.cpp suite)
#   scripts/adb-smoke.sh --suite litert        # C3 with the LiteRT suite
#   scripts/adb-smoke.sh --serial SERIAL       # pick a device
#   scripts/adb-smoke.sh --pkg PKG             # default dev.essencia.mobile.debug
#   scripts/adb-smoke.sh --allow-clear         # needed to unlock --clear
#   scripts/adb-smoke.sh --clear               # clear data (.debug only)
#
# Tunables (environment):
#   SMOKE_JANKY_PCT_MAX   janky-frame ceiling for C4   (default 20)
#   SMOKE_MEM_PSS_KB_MAX  TOTAL PSS ceiling for C5     (default 1572864 = 1.5 GB)
#   SMOKE_TIMEOUT         per-fixture-case wait for C3 (default 180)
#   PERF_DIR              device-perf.sh output dir    (default ${TMPDIR:-/tmp}/essencia-perf)
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

PKG="dev.essencia.mobile.debug"
SERIAL=""
ALLOW_CLEAR=0
DO_CLEAR=0
RUN_FIXTURES=0
SUITE="llama"

JANKY_PCT_MAX="${SMOKE_JANKY_PCT_MAX:-20}"
MEM_PSS_KB_MAX="${SMOKE_MEM_PSS_KB_MAX:-1572864}"
FIXTURE_TIMEOUT="${SMOKE_TIMEOUT:-180}"
export PERF_DIR="${PERF_DIR:-${TMPDIR:-/tmp}/essencia-perf}"
# device-perf.sh defaults to the release package; hand it the package this
# run targets so C4 never snapshots the wrong app.
export ESSENCIA_PKG="$PKG"

RESULTS=()
FAILURES=0

die() { echo "adb-smoke: $*" >&2; exit 2; }

# --- check bookkeeping -----------------------------------------------------

record() {
    # record <name> <pass|fail|skip> <detail>
    local name="$1" status="$2" detail="$3"
    RESULTS+=("$name|$status|$detail")
    if [ "$status" = "fail" ]; then
        FAILURES=$((FAILURES + 1))
    fi
    printf '%-6s %-28s %s\n' "[$status]" "$name" "$detail"
}

adb_cmd() {
    if [ -n "$SERIAL" ]; then
        adb -s "$SERIAL" "$@"
    else
        adb "$@"
    fi
}

# --- argument parsing -------------------------------------------------------

while [ $# -gt 0 ]; do
    case "$1" in
        --fixtures)    RUN_FIXTURES=1; shift ;;
        --suite)       [ $# -ge 2 ] || die "--suite needs llama|litert"
                       SUITE="$2"; RUN_FIXTURES=1; shift 2 ;;
        --serial)      [ $# -ge 2 ] || die "--serial needs a value"
                       SERIAL="$2"; shift 2 ;;
        --pkg)         [ $# -ge 2 ] || die "--pkg needs a value"
                       PKG="$2"; shift 2 ;;
        --allow-clear) ALLOW_CLEAR=1; shift ;;
        --clear)       DO_CLEAR=1; shift ;;
        -h|--help)     sed -n '2,30p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *)             die "unknown argument: $1" ;;
    esac
done

# --- C0 guards: device, package, and the clear safety lock ------------------

command -v adb >/dev/null || die "adb not on PATH"

if [ -n "$SERIAL" ]; then
    STATE="$(adb -s "$SERIAL" get-state 2>/dev/null || true)"
    [ "$STATE" = "device" ] || die "serial '$SERIAL' is not in 'device' state (got: ${STATE:-none})"
else
    STATE="$(adb get-state 2>/dev/null || true)"
    if [ "$STATE" != "device" ]; then
        COUNT="$(adb devices | awk 'NR>1 && $2=="device"' | wc -l | tr -d ' ')"
        [ "$COUNT" -ge 1 ] || die "no adb device in 'device' state"
    fi
fi
record "C0-device" "pass" "adb device attached (serial=${SERIAL:-auto})"

if ! adb_cmd shell pm path "$PKG" >/dev/null 2>&1 || \
   [ -z "$(adb_cmd shell pm path "$PKG" 2>/dev/null | tr -d '\r')" ]; then
    record "C0-package" "fail" "$PKG is not installed"
    printf '\nadb-smoke: %d check(s) failed\n' "$FAILURES"
    exit 1
fi
record "C0-package" "pass" "$PKG installed"

# The only place this script may touch user data. Both gates must hold:
# a .debug package AND an explicit --allow-clear. A release install of
# dev.essencia.mobile therefore cannot be cleared, and --clear without
# --allow-clear is a hard error rather than a silent no-op.
if [ "$DO_CLEAR" -eq 1 ]; then
    case "$PKG" in
        *.debug) ;;
        *) die "refusing to clear '$PKG': only a .debug package may be cleared" ;;
    esac
    if [ "$ALLOW_CLEAR" -ne 1 ]; then
        die "refusing to clear '$PKG': pass --allow-clear to confirm"
    fi
    adb_cmd shell pm clear "$PKG" >/dev/null
    record "C0-clear" "pass" "cleared debug data for $PKG"
fi

# --- C1: launch and stay alive ---------------------------------------------

ACTIVITY="$(adb_cmd shell cmd package resolve-activity --brief "$PKG" 2>/dev/null \
    | tail -n 1 | tr -d '\r' || true)"
if [ -z "$ACTIVITY" ] || [ "$ACTIVITY" = "null" ]; then
    record "C1-launch" "fail" "no launchable activity for $PKG"
else
    adb_cmd logcat -c >/dev/null 2>&1 || true
    if adb_cmd shell am start -n "$ACTIVITY" >/dev/null 2>&1; then
        sleep 4
        PID="$(adb_cmd shell pidof "$PKG" 2>/dev/null | tr -d '\r' || true)"
        if [ -n "$PID" ]; then
            record "C1-launch" "pass" "launched $ACTIVITY (pid $PID)"
        else
            record "C1-launch" "fail" "activity started but $PKG is not running"
        fi
    else
        record "C1-launch" "fail" "am start failed for $ACTIVITY"
    fi
fi

# --- C2: no crash in logcat -------------------------------------------------

LOGCAT="$(adb_cmd logcat -d -v brief 2>/dev/null | tr -d '\r' || true)"
FATALS="$(printf '%s\n' "$LOGCAT" | grep -cE "FATAL EXCEPTION|AndroidRuntime: |Force finishing|ANR in $PKG" || true)"
if [ "${FATALS:-0}" -eq 0 ]; then
    record "C2-crash" "pass" "0 FATAL/ANR lines for $PKG"
else
    record "C2-crash" "fail" "${FATALS} crash/ANR line(s) in logcat"
fi

# --- C3: committed fixture suite (optional) ---------------------------------

if [ "$RUN_FIXTURES" -eq 1 ]; then
    FIXTURE_ARGS=(--pkg "$PKG" --suite "$SUITE" --timeout "$FIXTURE_TIMEOUT")
    [ -n "$SERIAL" ] && FIXTURE_ARGS+=(--serial "$SERIAL")
    if python3 tools/device_bench/run_fixtures.py "${FIXTURE_ARGS[@]}"; then
        record "C3-fixtures" "pass" "run_fixtures.py suite=$SUITE passed"
    else
        RC=$?
        if [ "$RC" -eq 2 ]; then
            record "C3-fixtures" "skip" "run_fixtures.py exit 2 (device/fixtures unavailable)"
        else
            record "C3-fixtures" "fail" "run_fixtures.py exit $RC (case failure)"
        fi
    fi
else
    record "C3-fixtures" "skip" "pass --fixtures or --suite to run"
fi

# --- C4: gfxinfo janky frames (scripts/device-perf.sh) ----------------------
# Reset cold-launch startup frames first, then drive one pass across the
# four bottom tabs so C4 measures real interaction jank (RELEASE_GATE C6)
# instead of one-time cold shader/class-init frames.
adb_cmd shell dumpsys gfxinfo "$PKG" reset >/dev/null 2>&1 || true
SIZE_LINE="$(adb_cmd shell wm size 2>/dev/null | tr -d '\r' | tail -n 1 || true)"
SCR_W="$(printf '%s' "$SIZE_LINE" | grep -oE '[0-9]+x[0-9]+' | cut -d x -f 1 || true)"
SCR_H="$(printf '%s' "$SIZE_LINE" | grep -oE '[0-9]+x[0-9]+' | cut -d x -f 2 || true)"
if [ -n "${SCR_W:-}" ] && [ -n "${SCR_H:-}" ] && [ "$SCR_W" -gt 0 ] && [ "$SCR_H" -gt 0 ]; then
    TAB_Y=$(( SCR_H * 956 / 1000 ))
    for pct in 38 83 17; do
        adb_cmd shell input tap $(( SCR_W * pct / 100 )) "$TAB_Y" >/dev/null 2>&1 || true
        sleep 0.6
    done
fi

mkdir -p "$PERF_DIR"
PERF_OUT="$(mktemp "${PERF_DIR%/}/smoke-gfxinfo-XXXXXX.txt")"
if scripts/device-perf.sh dump >"$PERF_OUT" 2>&1; then
    TOTAL="$(grep -oE "Total frames rendered:[[:space:]]*[0-9]+" "$PERF_OUT" \
        | grep -oE "[0-9]+" | head -n 1 || true)"
    JANKY="$(grep -oE "Janky frames:[[:space:]]*[0-9]+" "$PERF_OUT" \
        | grep -oE "[0-9]+" | head -n 1 || true)"
    if [ -n "${TOTAL:-}" ] && [ -n "${JANKY:-}" ] && [ "$TOTAL" -gt 0 ]; then
        # Integer percentage: janky * 100 / total, no floating point needed.
        PCT=$(( JANKY * 100 / TOTAL ))
        if [ "$PCT" -le "$JANKY_PCT_MAX" ]; then
            record "C4-gfxinfo" "pass" "${JANKY}/${TOTAL} janky (${PCT}% <= ${JANKY_PCT_MAX}%) -> $PERF_OUT"
        else
            record "C4-gfxinfo" "fail" "${JANKY}/${TOTAL} janky (${PCT}% > ${JANKY_PCT_MAX}%) -> $PERF_OUT"
        fi
    else
        record "C4-gfxinfo" "skip" "no framestats totals (app idle?)"
    fi
else
    record "C4-gfxinfo" "skip" "device-perf.sh dump unavailable"
fi

# --- C5: memory PSS ---------------------------------------------------------

MEMINFO="$(adb_cmd shell dumpsys meminfo "$PKG" 2>/dev/null | tr -d '\r' || true)"
# "TOTAL PSS:" is one field, so pick the first purely-numeric field on the line.
PSS_KB="$(printf '%s\n' "$MEMINFO" \
    | awk '/TOTAL PSS:/ {for (i=1; i<=NF; i++) if ($i ~ /^[0-9]+$/) {print $i; exit}}' || true)"
if [ -n "${PSS_KB:-}" ] && [ "$PSS_KB" -gt 0 ] 2>/dev/null; then
    if [ "$PSS_KB" -le "$MEM_PSS_KB_MAX" ]; then
        record "C5-meminfo" "pass" "TOTAL PSS ${PSS_KB} KB (<= ${MEM_PSS_KB_MAX} KB)"
    else
        record "C5-meminfo" "fail" "TOTAL PSS ${PSS_KB} KB (> ${MEM_PSS_KB_MAX} KB)"
    fi
else
    record "C5-meminfo" "skip" "no TOTAL PSS line in dumpsys meminfo"
fi

# --- C6: secret scan (count only, never print a secret) ---------------------

SECRETS="$(printf '%s\n' "$LOGCAT" \
    | grep -cEi "authorization:[[:space:]]*bearer|bearer[[:space:]]+[A-Za-z0-9_-]{20,}|api[_-]?key[[:space:]]*[=:]|sk-[A-Za-z0-9]{20,}|vault[_-]?key|device[_-]?secret" || true)"
if [ "${SECRETS:-0}" -eq 0 ]; then
    record "C6-secrets" "pass" "0 secret-shaped lines in logcat"
else
    record "C6-secrets" "fail" "${SECRETS} secret-shaped line(s) in logcat (values withheld)"
fi

# --- summary ----------------------------------------------------------------

printf '\nadb-smoke summary (%s):\n' "$PKG"
for row in "${RESULTS[@]}"; do
    IFS='|' read -r name status detail <<<"$row"
    printf '  %-14s %-6s %s\n' "$name" "$status" "$detail"
done

if [ "$FAILURES" -ne 0 ]; then
    printf '\nadb-smoke: %d check(s) failed\n' "$FAILURES"
    exit 1
fi
printf '\nadb-smoke: all checks passed\n'