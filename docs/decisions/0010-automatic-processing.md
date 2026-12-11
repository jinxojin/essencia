# ADR-0010: Automatic on-device processing on capture completion

- **Status:** Accepted (2026-12-11, maintainer direction after on-device
  voice Process verified working)
- **Supersedes:** the manual-only trigger clause of ADR-0008
  ("manual per-capture trigger only"). All other ADR-0008 decisions
  (packs, calibration, dual-stamp results, foreground-only engines,
  checksum-verified downloads) stand.

## Decision

Captures are processed **automatically, in the foreground, as soon as the
capture completes** — typed note saved, voice recording stopped, or
share-sheet text imported:

1. **Capture never waits.** The save returns immediately (unchanged
   invariant); processing is enqueued after the save, never during it.
2. **Persistent local queue.** Capture ids are held FIFO in local
   preferences (`essencia_autoprocess`). The queue drains sequentially
   while the app is in the foreground, both on enqueue and on launch
   (resume after the app was killed mid-process). No background service,
   no wake locks — closing the app pauses the queue, next launch resumes.
3. **Engine lifecycle per process:** the native engine loads at process
   start, produces the result through the existing pipeline/ladder, and
   unloads (drops) immediately after — the same load-per-call construction
   the engines already use. A warm-resident engine/session cache is a
   measured follow-up, not part of this slice.
4. **Manual Process stays.** The per-note Process button remains for
   reprocessing and for when auto-processing is off; both paths share one
   `processNote` routine and the per-note busy state.
5. **Opt-out.** A switch on the Models screen ("Process captures
   automatically", default on) restores ADR-0008 manual behavior.
   Turning it on does not retro-enqueue historical captures.
6. **Failure honesty.** A failed attempt surfaces the existing copyable
   error banner and leaves the capture for manual retry; its queue entry
   is removed after the attempt (no retry loop on a poison capture).
   Fallback results (no model installed / CPU gate) flow through the same
   pipeline as manual processing — automatic does not mean fake.

## Consequences

- `AGENTS.md` rule 6 and the mobile-ui skill's state/pattern sections are
  amended to match (auto-enqueue on capture finish; queued/processing
  states; engine load→process→unload).
- Desktop parity improves: desktop captures are AI-processed as they
  arrive; phone captures now behave the same while the app is open, and
  results remain interchangeable via the ADR-0005 dual-stamp merge.
- Battery/privacy invariants unchanged: foreground only, no polling, no
  network in the processing path.
