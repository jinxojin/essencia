# Device bench — headless adb capture harness

Debug-only automated fixture sweeps for the on-device capture
pipeline. Everything here is strictly tooling: the receiver lives in
`android/app/src/debug/` and never ships in release builds.

## Pieces

- `android/app/src/debug/AndroidManifest.xml` — registers
  `DebugCaptureReceiver` for action `dev.essencia.mobile.DEBUG_CAPTURE`
  (debug applicationId `dev.essencia.mobile.debug`).
- `android/app/src/debug/java/dev/essencia/mobile/debug/DebugCaptureReceiver.kt`
  — validates the broadcast extras and hands them straight to
  `DebugCaptureService` (no `goAsync()` held across inference — that was
  the ~60 s broadcast ANR on dense cold cases).
- `android/app/src/debug/java/dev/essencia/mobile/debug/DebugCaptureService.kt`
  — foreground service (dataSync type) that runs each case strictly
  sequentially (FIFO mutex) through the real
  `CaptureProcessor.resolveSelection` +
  `TransportHandle.processAndApplyCapture` pipeline, writes an atomic
  JSON result to app-owned `files/debug_harness/results/`, and cleans
  up the temporary capture/blobs. `clear_cache` additionally calls
  `clearPrefixCache()` (the only caller of the disk-tier debug reset).
- `fixtures/fixtures.json` + PNGs — starter cases (see
  `fixtures/README.md` for provenance and assertion semantics).
- `run_fixtures.py` — stdlib-only Python 3 driver: stream fixtures →
  broadcast → poll → pull → assert → Markdown scoreboard. Fixtures and
  results live under the app's **owned** internal storage
  (`files/debug_harness/{fixtures,results}`) and are transferred with
  `adb exec-in/exec-out` + `run-as <pkg>` in raw binary mode, so there
  is no shell-owned `adb push` EACCES and no `chmod` hacks. Optional
  per-case fields: `force_stop_before` (kills the process with
  `am force-stop` + 2 s settle before broadcasting — proves the disk
  prefix tier survives process death) and, in `expect`,
  `expect_match_output_case` (stage-2 `title`/`summary`/`tasks` must
  equal the referenced case exactly) and `expect_prefix_cache_hit`
  (accepts `false` for cold seeds, not just `true`).

## Usage

```sh
# Open the debug app once so the device identity exists, then:
python3 tools/device_bench/run_fixtures.py            # default pkg dev.essencia.mobile.debug
python3 tools/device_bench/run_fixtures.py --self-test  # offline assertion check, no device
python3 tools/device_bench/run_fixtures.py --help
```

Results land in `runs/<timestamp>/<run_id>.json`; the runner exits
non-zero when any case fails. Case order in `fixtures.json` is
meaningful (cold→warm prefix-cache pairs, including the
`disk_prefix_cold` → force-stop → `disk_prefix_warm_after_kill`
persistence pair), so the runner never reorders or parallelizes cases.

## Honesty notes

- Telemetry (`prefill_ms`, `decode_ms`, `prefix_cache_hit`,
  `prefix_cache_source` (`ram`/`disk`/`miss`), stage-1 gate fields)
  comes from the real native_llama/pipeline hooks via
  `lastDebugRunTelemetry()`; stages that did not run report `null`.
- No `.wav` fixtures ship yet — voice stages report honest nulls;
  the starter note cases use the `text` extra instead of fabricated
  audio.