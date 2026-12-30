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

## Pipeline behavior (2-stage Vision Gate + Extraction, Prompt v9)

1. **Transcribe first** when audio exists (Whisper native engine via
   `essencia-whisper-ffi`). Failure is swallowed to `None` and processing
   continues — never blocks the capture.
2. **Utterance** = typed text if non-blank, else trimmed transcript.
3. **Stage 1 — Vision Gate** (when an image is attached): thinking off + strict
   `VISION_GATE_JSON_SCHEMA` grammar classifies the screenshot. A deterministic
   Rust gate decides `keep_image` / `discard_reason`, with a mobile-only
   false-discard rescue guard when OCR holds a URL marker / dense prose or the
   scene names real app/web content. **Image-only captures are exempt** — an
   empty utterance forces `keep_image = true`.
4. **Stage 2 — Text Extraction** (strict `EXTRACTION_JSON_SCHEMA` grammar,
   Prompt v9): extracts `title`, `summary`, `tags`, and `extracted_tasks`.
   Reasoning is off by default (opt-in in Engine configuration → Advanced).
   Lite runs `llama.cpp` + `whisper.cpp` on CPU; Standard runs `LiteRT-LM`
   (Gemma 4 E2B, GPU + MTP) + `whisper.cpp` via the UniFFI `ExternalLlmDriver`
   bridge.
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
   (lowercased first, capped at 8 in core's `normalize_tags`).

## Prompting

`crates/essencia-inference/src/prompt.rs` defines **Prompt v9** (temperature
0.1), shared verbatim with desktop `src/integrations/ai/llm.rs`: strict
single-JSON extraction schema (`title`, `summary`, `tags`,
`extracted_tasks[{title, due_text}]`), Stage 1 Vision Gate handles image
relevance separately, rules for typo fixing, exact due-phrase preservation,
concrete verb+object task titles, multi-item list grouping, and worked
examples. Mobile *extra instructions* append locally and stay unsynced
(ADR-0084). Model replies are cleaned defensively before parsing: `<think>`
blocks stripped, markdown fences stripped, first `{`…last `}` span, and
narrator prefixes stripped.

## Tape Mode Map-Reduce (ADR-0111 Phase 1 + §9)

A capture tagged `tape` (legacy `meeting` read-compat), or any transcript
over 2400 characters, skips the single Stage 2 pass. It first runs one
classifier call (`TAPE_CLASSIFY_PROMPT` / `TAPE_CLASSIFY_JSON_SCHEMA`,
temperature 0.0, 24-token cap, grammar-enforced) over a marker-agnostic
excerpt (`classifier_transcript_excerpt` — inline stamps stripped, 1800
characters whole, else a ~1200 head + `\n...\n` + ~600 midpoint tail on
word boundaries). Any backend or parse failure degrades to
`TapeKind::General`, so a classifier hiccup never sinks the run. The kind
picks one of four Map and four Reduce prompt variants
(`tape_map_prompt` / `tape_reduce_prompt`), which share a single JSON
contract: Map `decisions` and Reduce `key_decisions` became `key_points`,
and the old spellings parse through serde aliases. The kind also picks
the summary heading (Key decisions / Key concepts / Key answers / Key
points). Map chunks stay context-sized (`map_chunk_char_budget` — 4500
characters at 4096 tokens, capped at 12000). A single chunk short-circuits
straight to Reduce. Audio over 45 s transcribes in 30 s windows (2 s
overlap) through the additive `essencia_whisper_transcribe_chunked` C
symbol with cancel/progress callbacks; silent windows are skipped, and the
previous window's tail seeds the next decode. Hard invariants: the user's
`[MM:SS]` body markers are never overwritten (the transcript travels in
its own field), the canonical `tape` tag always survives tag normalization
(`tape_tags` leads with it and drops the legacy spelling), and a cancelled
or failed run keeps the full transcript plus markers via the
deterministic fallback. Marker emphasis is pure: `markers_for_chunks`
assigns each user stamp to its chunk (15-second tolerance) and
`format_chunk_with_markers` prefixes a `Marked moments:` header, so raw
stamps stay out of Highlights (`dedupe_highlights`), the summary body, and
the multi-chunk Reduce input. Map/Reduce calls carry no retry ladder — one
failed chunk degrades to a raw excerpt instead of doubling decode cost.
Cancellation is cooperative: the observer is checked before every chunk and
LLM call, and Stop lands between units, never mid-write.

## Tape-Aware Ask Grounding (ADR-0113 Slice 1)

Ask Vault grounds tape questions on the turns that answer them. The pure
`essencia_core::tape_ask` module scores speaker-attributed `tape_segments`
turns against the question (exact token +3, prefix hit +1, speaker-label
word +4, or +6 with a content hit), renders the top 3 ±1-turn windows under
the summary header, and builds the prompt with `TAPE_ASK_SYSTEM_PROMPT`:
answer only from the tape context, cite inline `[MM:SS]`, name the speaker,
abstain plainly when the tape lacks the answer. The full verbatim transcript
stays when it fits `max_context_chars`, else up to 6 windows with `...`
between disjoint windows; the last 2 prior session turns ride along. Honesty
rule: an excerpt claims a seek anchor or speaker only when a real turn scored
above zero — unmatched tapes fall back to summary plus leading turns with
`None` anchors. `extract_cited_timestamps_ms` parses reply citations (unique,
first-appearance order; `[1]`, `[T2]`, `[99:99]` rejected). The Mobile Ask
Vault swaps the head-truncated tape transcript context for the excerpt and
taps `[n] Title · MM:SS` pills to seek the inspector player. Tape Prompt
v3.3, Guards A–C, and migrations `0009`/`0010` untouched; zero new deps.

## Deterministic fallback (no model needed)

Title from the first non-blank line with reminder prefixes stripped
("Remind me to …", "note: …"), capped at 80 chars; a due phrase of
≤4 words anywhere in the utterance becomes one task and is cut from
the title; summary = title; tags empty; every asset kept;
`ai_status = "fallback"`. This runs automatically whenever no model is
installed or inference fails.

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
