# Device bench — headless adb capture harness

Debug-only automated fixture sweeps for the on-device capture
pipeline. Everything here is strictly tooling: the receiver lives in
`android/app/src/debug/` and never ships in release builds.

## Pieces

- `android/app/src/debug/AndroidManifest.xml` — registers
  `DebugCaptureReceiver` for action `dev.essencia.mobile.DEBUG_CAPTURE`
  (debug applicationId `dev.essencia.mobile.debug`).
- `android/app/src/debug/java/dev/essencia/mobile/debug/DebugCaptureReceiver.kt`
  — runs one case per broadcast through the real
  `CaptureProcessor.resolveSelection` +
  `TransportHandle.processAndApplyCapture` pipeline, writes an atomic
  JSON result, and cleans up the temporary capture/blobs.
- `fixtures/fixtures.json` + PNGs — starter cases (see
  `fixtures/README.md` for provenance and assertion semantics).
- `run_fixtures.py` — stdlib-only Python 3 driver: push fixtures →
  broadcast → poll → pull → assert → Markdown scoreboard.

## Usage

```sh
# Open the debug app once so the device identity exists, then:
python3 tools/device_bench/run_fixtures.py            # default pkg dev.essencia.mobile.debug
python3 tools/device_bench/run_fixtures.py --self-test  # offline assertion check, no device
python3 tools/device_bench/run_fixtures.py --help
```

Results land in `runs/<timestamp>/<run_id>.json`; the runner exits
non-zero when any case fails. Case order in `fixtures.json` is
meaningful (cold→warm prefix-cache pair), so the runner never
reorders or parallelizes cases.

## Honesty notes

- Telemetry (`prefill_ms`, `decode_ms`, `prefix_cache_hit`, stage-1
  gate fields) comes from the real native_llama/pipeline hooks via
  `lastDebugRunTelemetry()`; stages that did not run report `null`.
- No `.wav` fixtures ship yet — voice stages report honest nulls;
  the starter note cases use the `text` extra instead of fabricated
  audio.