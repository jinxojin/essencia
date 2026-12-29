# Device bench fixtures

Starter cases for the headless adb capture harness
(`tools/device_bench/run_fixtures.py`).

## Image provenance (verified, not guessed)

Both PNGs are copied verbatim from `scripts/prompt_bench_images/` and
their on-image text was verified against
`scripts/generate-prompt-bench-images.py`:

- `bench_reddit_dense.png` — dark mobile Reddit thread:
  - URL bar: `forum.dev/r/systemsdev/bramble_09`
  - header: `r/systemsdev`, `Posted by u/bramble_team • 3h ago`
  - title: `Bramble 0.9 released — zero-GC systems language with
    deterministic builds`
  - comments include `u/k_halvorsen` / `p99 dropped from 18ms to 2.4ms`
- `bench_lockscreen.png` — lock screen: clock `12:30`,
  `SAT, 12 DEC`, `Heavy rain 15 deg`, four app-icon tiles.

## Case semantics

Order in `fixtures.json` matters:

1. `reddit_dark_cold` — reddit image with `clear_cache: true`: the
   receiver unloads the resident engine (and the prefix snapshot)
   first, so prefill is a full cold prefill.
2. `reddit_dark_warm` — same image, engine left resident by case 1:
   the Stage 1/Stage 2 SYSTEM_PROMPT prefix snapshot restores, so
   `expect_prefix_cache_hit: true` and prefill must beat the cold
   run (`expect_prefill_lt_case: reddit_dark_cold`).
3. `lockscreen_negative` — lockscreen image: Stage 1 must discard it
   (`expect_discarded: true`) and the report must not leak lock-screen
   chrome (`12:30`, `rain`).
4. `unrelated_note_a` — dentist note + unrelated lockscreen image:
   the image is discarded, the note survives (`dentist` present,
   lock-screen chrome absent). Mirrors the pipeline's
   `unrelated_note_does_not_override_discard` behavior.
5. `unrelated_note_b` — pure text note (no image, no audio): the
   honest text-only path (`plants` present, no narrator meta-talk).

## LiteRT-LM suite (`fixtures_litert.json`)

`--suite litert` runs `fixtures_litert.json`: the same five core
semantic cases (`reddit_dark_cold`, `reddit_dark_warm`,
`lockscreen_negative`, `unrelated_note_a`, `unrelated_note_b`) against
the experimental LiteRT-LM engine — every case pins
`"model": "gemma4-e2b-experimental"` so the sweep is deterministic
regardless of the persisted engine — plus `gemma4_cold_reload`
(`force_stop_before: true`: kills the process, then cold-reloads the
Gemma 4 E2B bundle). The llama.cpp-only `expect_prefix_cache_hit` /
`expect_prefill_lt_case` assertions are deliberately absent (the
LiteRT-LM bridge exposes no prefix telemetry; rows report
`prefix_cache_hit: null` + `prefix_cache_source: "n/a"`). Requires the
Gemma 4 E2B bundle to be downloaded (Settings > Local Models); a
missing bundle is an honest error result.

## Audio honesty

No `.wav` fixtures ship in git — nothing here fabricates audio. The
tape suite (`fixtures_tape.json`) is transcript-fed: committed
`transcripts/tape_*.txt` files replace generated recordings, forwarded
through the `transcript` extra and seeded onto the capture before
processing, so the pipeline reuses the stored transcript and Whisper
never runs (`whisper.transcript` carries the stored text,
`whisper.audio: false`). The image starter cases (`unrelated_note_a/b`)
use the `text` extra instead.

## Assertion semantics (runner)

- `expect_discarded`: `stage2_output.ai_discarded_image` equals the
  boolean.
- `expect_contains` / `expect_not_contains`: case-insensitive
  substring checks over the joined report text (title, summary,
  body, image caption, transcript, tags, task titles).
- `expect_prefix_cache_hit`: `timings.prefix_cache_hit` is `true`.
- `expect_prefill_lt_case`: this run's `timings.prefill_ms` is
  strictly lower than the referenced run's (that run must have
  completed in the same sweep).