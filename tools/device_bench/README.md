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
  `CaptureProcessor.resolveSelection` pipeline. Engine routing is the
  single top-level `engineForModelFile(fileName)` helper (no duplicated
  extension checks): llama.cpp cases run
  `TransportHandle.processAndApplyCapture`; the experimental branch
  routes `.litertlm` bundles through a process-scoped
  `LiteRtEngineDriver` + `processAndApplyCaptureWithDriver` (compiled
  cache under `cacheDir/litert_cache`; warm across `stopSelfResult()`
  restarts, released only on `clear_cache`, engine switch, or process
  kill). The optional `model` extra accepts
  catalog GGUF ids, `gemma4-e2b-experimental`, or an installed
  `.litertlm` bundle name under `models/litert/`; a missing bundle is
  an honest error result, never a silent downgrade. Each case logs
  its pid (`logcat -s DebugCaptureService`) at start and per engine,
  so a "warm" case hitting the disk tier is distinguishable as an OS
  (LMKD) kill/restart (pid changed) vs an in-app unload bug (pid
  identical). Each result JSON
  carries `engine` (`llama.cpp` / `litert-lm`), `model`, real
  `wall_ms`, the Stage 1 gate fields on BOTH engines, honest
  `stage2_attempts` on BOTH engines (0 short-circuit / 1 fast path /
  2 grammar retry), and —
  llama.cpp only — prefill/decode/prefix telemetry summed across
  Stage 2 retries with Attempt 1's prefix tier preserved
  (LiteRT rows report null timings + `"n/a"` prefix source;
  `resetDebugRunTelemetry()` runs before every case so stale values
  never leak). Results are written atomically to app-owned
  `files/debug_harness/results/`, and temporary captures/blobs are
  cleaned up. `clear_cache` additionally calls `clearPrefixCache()`
  (the only caller of the disk-tier debug reset).
- `fixtures/fixtures.json` + PNGs — llama.cpp starter cases (7: five
  semantic cases plus the disk-prefix persistence pair; see
  `fixtures/README.md` for provenance and assertion semantics).
  `fixtures/fixtures_litert.json` — the same five core semantic cases
  for the experimental LiteRT-LM engine (Gemma 4 E2B via the `model`
  override, no llama-only prefix assertions) plus a
  `force_stop_before` cold-reload case.
- `run_fixtures.py` — stdlib-only Python 3 driver: stream fixtures →
  broadcast → poll → pull → assert → Markdown scoreboard. `--suite
  {llama,litert}` selects `fixtures.json` / `fixtures_litert.json`
  (default `llama`). The summary prints a prominent `engine: … | model:
  …` header; the scoreboard's `attempts` column shows Stage 2 call
  count (0/1/2, em dash when absent) and its `prefix_src` column shows the prefix tier
  (`ram`/`disk`/`miss`, `n/a` for LiteRT) and null timings render as
  em dashes, never `None`. Fixtures and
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
python3 tools/device_bench/run_fixtures.py --suite litert  # LiteRT-LM suite (fixtures_litert.json)
python3 tools/device_bench/run_fixtures.py --self-test  # offline assertion check, no device
python3 tools/device_bench/run_fixtures.py --help
```

Results land in `runs/<timestamp>/<run_id>.json`; the runner exits
non-zero when any case fails. Case order in the suite file is
meaningful (cold→warm prefix-cache pairs, including the
`disk_prefix_cold` → force-stop → `disk_prefix_warm_after_kill`
persistence pair), so the runner never reorders or parallelizes cases.

## Honesty notes

- Telemetry (`prefill_ms`, `decode_ms`, `prefix_cache_hit`,
  `prefix_cache_source` (`ram`/`disk`/`miss`), `stage2_attempts`,
  stage-1 gate fields)
  comes from the real native_llama/pipeline hooks via
  `lastDebugRunTelemetry()`; stages that did not run report `null`.
  Prefix-cache telemetry is llama.cpp-only: the harness creates
  `cacheDir/prefix_cache` before every case and the native engine now
  creates it lazily as well (defense in depth), while LiteRT-LM rows
  report `prefix_cache_hit: null` / `prefix_cache_source: "n/a"` with
  `wall_ms` as the only real timing.
- No `.wav` fixtures ship yet — voice stages report honest nulls;
  the starter note cases use the `text` extra instead of fabricated
  audio.