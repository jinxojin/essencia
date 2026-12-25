#!/usr/bin/env bash
# Codified device perf snapshots (ADR-0078).
#
# Replaces the ad-hoc gfxinfo one-liners used during the composer
# motion work (ADR-0055..0064): grab framestats into a timestamped
# file and print the summary block. This script never launches the
# app and never injects input — entry/scroll actions are physical
# (see docs/DEVICE_VERIFICATION.md); run it before and after.
#
# Usage:
#   scripts/device-perf.sh check     device + package sanity
#   scripts/device-perf.sh entry     snapshot around a composer entry
#   scripts/device-perf.sh scroll    snapshot around a Library fling
#   scripts/device-perf.sh dump      framestats summary right now
#
# Snapshots land in ${TMPDIR:-/tmp}/essencia-perf/perf-<mode>-<timestamp>.txt
# (override with PERF_DIR). Requires adb on PATH.
set -euo pipefail

PKG="${ESSENCIA_PKG:-dev.essencia.mobile}"
PERF_DIR="${PERF_DIR:-${TMPDIR:-/tmp}/essencia-perf}"
mkdir -p "$PERF_DIR"

die() { echo "device-perf: $*" >&2; exit 1; }

require_device() {
    command -v adb >/dev/null || die "adb not on PATH"
    local state
    state="$(adb get-state 2>/dev/null || true)"
    [ "$state" = "device" ] || die "no adb device in 'device' state (got: ${state:-none})"
}

require_running() {
    if ! adb shell pidof "$PKG" >/dev/null 2>&1; then
        die "$PKG is not running; launch it first"
    fi
}

stamp() { date +%Y%m%d-%H%M%S; }

# gfxinfo summary: totals block only (per-frame rows are in the dump).
summary() {
    local file="$1"
    grep -E "Total frames rendered|Janky frames|Number of slow|Number of very slow|HISTOGRAM|50th percentile|90th percentile|95th percentile|99th percentile|Number Missed|Number of frame" "$file" || true
}

snapshot() {
    local mode="$1"
    require_device
    require_running
    local out="$PERF_DIR/perf-$mode-$(stamp).txt"
    adb shell dumpsys gfxinfo "$PKG" framestats >"$out"
    echo "== $mode snapshot: $out =="
    summary "$out"
    echo "(full framestats in the file; compare Total/Janky/percentiles)"
}

case "${1:-check}" in
    check)
        require_device
        echo "device: $(adb shell getprop ro.product.model | tr -d '\r')"
        echo "android: $(adb shell getprop ro.build.version.release | tr -d '\r')"
        if adb shell pidof "$PKG" >/dev/null 2>&1; then
            echo "package: $PKG running (pid $(adb shell pidof "$PKG" | tr -d '\r'))"
        else
            echo "package: $PKG not running (launch it, then re-run)"
        fi
        ;;
    entry)
        echo "Clearing stats; now open the composer with a physical Essential Key press…"
        require_device; require_running
        adb shell dumpsys gfxinfo "$PKG" reset >/dev/null
        read -r -p "Press Enter after the composer entry animation finishes… " _
        snapshot entry
        ;;
    scroll)
        echo "Clearing stats; now fling the Library up and down twice…"
        require_device; require_running
        adb shell dumpsys gfxinfo "$PKG" reset >/dev/null
        read -r -p "Press Enter when done scrolling… " _
        snapshot scroll
        ;;
    dump)
        snapshot dump
        ;;
    *)
        die "unknown mode: $1 (check|entry|scroll|dump)"
        ;;
esac
