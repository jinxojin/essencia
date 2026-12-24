# AI_PROCESSING.md — desktop parity study for on-device processing

How Essencia Desktop processes captures with local AI, and how mobile
mirrors it (ADR-0008). Sources studied 2026-12-11:
`essencia-desktop/src/integrations/ai/{llm,whisper,catalog}.rs`,
`essencia-desktop/src/services/ai.rs`, `…/services/datetime.rs`.
The X0D4N fork referenced in early planning is not available locally;
desktop is the behavioral reference (same product, same prompts).

## Capture modes

Desktop quick-capture combines whichever inputs were gathered; the
pipeline sees presence flags only:

| Mode | Text | Audio | Image | Utterance for the model |
|---|---|---|---|---|
| TextOnly | typed | – | – | typed text |
| VoiceOnly | – | WAV | – | transcript |
| ImageOnly | – | – | PNG | empty (image describes itself) |
| TextVoice | typed | WAV | – | typed text (transcript appended to body) |
| TextImage | typed | – | PNG | typed text + relevance gate on image |
| VoiceImage | – | WAV | PNG | transcript + relevance gate |
| TextVoiceImage | typed | WAV | PNG | typed text + gate |

Mobile `CaptureMode::from_input(has_text, has_audio, has_image)` is
the same table (`essencia-inference/src/pipeline.rs`).

## Pipeline behavior (desktop `LocalAiProcessor`, ported 1:1)

1. **Transcribe first** when audio exists (Whisper server → CLI
   fallback on desktop). Failure is swallowed to `None` and processing
   continues — never blocks the capture.
2. **Utterance** = typed text if non-blank, else trimmed transcript.
3. **Extract** with a degraded retry ladder, retrying only on
   HTTP 400/500-class rejections: extended payload (thinking off +
   strict JSON) → plain → text-only (drops the image). Any other
   failure, or bad JSON, goes straight to the fallback.
4. **Apply the `keep_image` gate**: screenshots judged irrelevant
   (lockscreen, homescreen, the Essencia window, unrelated app) are
   deleted (`ai_discarded_image = true`); when in doubt models are
   told to discard. **Image-only captures are exempt** — an empty
   utterance forces `keep_image = true` even if the model disagrees.
5. **Voice-no-speech**: audio present + no transcript + no typed text
   → title/summary are the honest label `Voice memo (no speech
   detected)`, never a screenshot description.
6. **Defaults**: empty model title → deterministic fallback title;
   empty summary → title. Body = typed text, plus
   `\n\nTranscript: …` when both exist.
7. **Tasks**: candidates resolve due hints through the shared
   natural-language datetime parser (`today 14:35`, `tomorrow`,
   weekdays with optional `next`, 12h/24h, bare times rolled forward,
   ISO) into `due_at` + relative label + upcoming/overdue; unresolvable
   hints keep their raw text as the label; missing due → `No due date`.
   Bare-verb titles ("attend") are enriched from context
   ("Attend annual meeting"); split shopping/packing lists sharing a
   verb + due key collapse into one combined task.
8. **Statuses**: `processing` while running, then `completed`
   (model) or `fallback` (deterministic). Tags are normalized
   (lowercased in desktop's helper; mobile core's `normalize_tags`
   caps at 8 and keeps first-seen spelling, so the mobile pipeline
   lowercases first — same stored result, cap difference noted).

## Prompting

One system prompt (desktop `llm.rs`, temperature 0.1): strict
single-JSON schema (`keep_image`, `discard_reason`, `title`,
`summary`, `tags`, `extracted_tasks[{title, due_text}]`), the
relevance gate with "when in doubt discard", image-only description
rules, typo fixing, exact due-phrase preservation, concrete
verb+object task titles, and multi-item list grouping. Mobile keeps
the text verbatim except the model-name clause (Qwen 3.5 packs).
Model replies are cleaned defensively before parsing: `<think>`
blocks stripped, markdown fences stripped, first `{`…last `}` span.

## Deterministic fallback (no model needed)

Title from the first non-blank line with reminder prefixes stripped
("Remind me to …", "note: …"), capped at 80 chars; a due phrase of
≤4 words anywhere in the utterance becomes one task and is cut from
the title; summary = title; tags empty; every asset kept;
`ai_status = "fallback"`. This path runs on mobile **today** through
`UnavailableBackend` — tapping Process on a note already produces
real titles and due tasks, honestly labeled `fallback`, until the
native runtimes land (ADR-0008 slice 1 spike).

## Mobile differences (deliberate)

- The engine check calibrates **split decode/prefill threads** on
  mobile (llama.cpp only): symmetric `[1,2,4]` runs, then one empirical
  split candidate when best-decode and best-prefill counts disagree;
  winners persist per config as `Nd/Mp` and feed every subsequent
  generation (vision encoder + Whisper use `max(batch, decode)`).
  Desktop has no local calibration (HTTP servers).
- Synchronous native backend trait instead of HTTP servers; the
  ladder's `extended` flag maps to llama.cpp thinking-off/JSON-mode.
- Discard is *reported* (`ai_discarded_image`); the bridge deletes
  the blob file and clears `image_asset` via the user-field save.
- AI-group fields (summary/transcript/caption/status) apply via
  `enrich_capture` (ADR-0005 dual stamp, this device as AI writer);
  title/body/tags/image_asset via the normal stamped save.
- Screenshot captures also mirror summary into `image_caption`.

## SYSTEM_PROMPT prefix cache (3 tiers, invisible)

Every Stage 2 extraction prompt shares the same ChatML system block, so
`native_llama` (the `native_llama/` module: `cache`/`prefix_disk`) caches
the prefix's full sequence state (KV cache +
Qwen 3.5 recurrent GatedDeltaNet state, `LlamaStateSeqFlags::empty()`)
and prefills only the user suffix on a hit. Three tiers, all automatic —
no UI toggle, no capture-logic change, fail-open at every step:

1. **RAM** — single-entry `ENGINE_CACHE.prefix` snapshot (`Arc<SeqState>`,
   refcount-bump restore). Dropped by `unload_text_engine()` (the 120 s
   idle unload is RAM-only by design).
2. **Disk** — `cacheDir/prefix_cache/<key>.bin`, written with the safe
   llama-cpp-2 0.1.161 file APIs (`state_seq_save_file` → atomic
   `<key>.bin.tmp` + rename; `state_seq_load_file` with strict
   `loaded == prefix_tokens` verification). The key is a deterministic
   dual-seed 64-bit FNV-1a (128-bit hex) over the schema tag
   `PREFIX_DISK_SCHEMA_V1`, the pinned `llama-cpp-2` version tag, model
   path + length + mtime, `gpu_layers`, `n_ctx`, and the exact prefix
   token slice — any drift invalidates the snapshot by construction.
   A hit promotes back to RAM; a corrupt/truncated/mismatched file is
   deleted and falls through to Tier 3. Only the 2 most recent `.bin`
   files survive pruning after each save.
3. **Cold miss** — full prefix prefill, snapshot captured to both RAM and
   disk, suffix prefill continues (same token stream as a full prefill).

Debug reset: `clearPrefixCache()` (UniFFI) wipes both tiers — called only
by the DEBUG_CAPTURE harness on `clear_cache`. The shell points the
native engine at `File(context.cacheDir, "prefix_cache")` once per run
(`setPrefixCacheDir`). Telemetry reports `prefix_cache_hit` plus
`prefix_cache_source` (`"ram"` / `"disk"` / `"miss"`), surfaced in the
device-bench JSON. Desktop has no equivalent (managed HTTP servers);
this is a mobile-only performance mechanism (DESIGN_SYNC "Local AI
delivery" row).
