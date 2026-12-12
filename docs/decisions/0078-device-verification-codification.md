# ADR-0078: Codify physical device verification

Status: accepted (2026-12-12)

## Context

A growing share of Essencia's behaviour can only be verified with
a physical finger on a real phone: Essential Key gestures and
hold-to-talk key lifts (adb-injected keyevents never reach the
accessibility key filter on Nothing OS), two-finger pinch in the
image viewer, synthetic drags on the composer cropper, and
feel-level judgements (meter gain, orbit speed, entry hitches).
These checks lived in session transcripts and `/tmp` one-liners,
so they were re-derived — or forgotten — every session. Several
were still open at the time of writing (power-button lift,
meter 3× saturation, viewer pinch, entry first-frame hitch).

## Decision

1. **`docs/DEVICE_VERIFICATION.md`** is the single checklist for
   physical-only verification, grouped by surface (gestures/
   composer, viewing/playback, paging/search/collections,
   themes/bars, performance, release builds) with a dated
   results log (build SHA/tag, device, rows passed). A check
   that gains an automated equivalent (host test, golden,
   emulator) moves out of the list in the same change.
2. **`scripts/device-perf.sh`** codifies the gfxinfo workflow
   (`check`/`entry`/`scroll`/`dump`): it resets frame stats,
   waits for the physical action, and snapshots the summary to
   a timestamped file. It never launches the app or injects
   input — physical actions stay physical.
3. **No benchmark dependency yet.** androidx.benchmark/
   Macrobenchmark would be a new dependency needing its own ADR;
   gfxinfo + the recorded baselines in the checklist are the
   honest measurement until a regression demands more.

## Consequences

- Physical-verification debt is visible and dated instead of
  tribal; release smoke rows (minified signed APK, ADR-0077)
  have a home.
- The checklist is only useful if sessions update the results
  log when they run rows — a stale log is worse than none, so
  rows are deleted as they become automated, never left to rot
  as "pending" without a date.
