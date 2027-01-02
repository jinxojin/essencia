# ADR-0109: Local-Only Hybrid Semantic Search & Search-Tab Ask Vault

Status: accepted (2026-12-22)
Related: ADR-0008 (model packs & shared schema), ADR-0011 (engine
warm/unload & RAM discipline), ADR-0016 (Search dock mode), ADR-0076
(whole-workspace search & paging), ADR-0105/0106 (Local API)

## Context

Two search gaps limit Essencia Mobile once a vault grows past a few
dozen captures:

1. **Keyword & index gaps:** `captures_fts` (`0001_initial.sql`)
   currently indexes only capture core columns, omitting `transcript`
   and `capture_tags`. `SearchScreen.kt` works around this by merging
   in-memory `captureMatchesQuery` over loaded Library pages, meaning
   voice transcripts and tags beyond page 1 are invisible to Search.
   Pure lexical matching also misses paraphrases and cross-lingual
   queries (e.g., searching "dentist" when the note says "root canal
   filling").
2. **No fast on-device synthesis in Search:** Local API v2 (ADR-0105/
   0106) lets desktop agents query the vault over MCP, but on the
   phone itself there is no one-tap way to ask a quick question across
   multiple captures and tasks while out and about.

Repo facts verified before design:
- `essencia-core/src/store.rs` is at schema version `8`
  (`0001..0007` desktop verbatim + `0008_sync_columns.sql`), with
  read-only `_sqlx_migrations` floor detection for desktop DBs.
- `crates/essencia-inference` already links `llama-cpp-2 = "0.1.161"`
  (which supports GGUF embedding pooling natively—zero new C++
  runtimes or APK bloat).
- `AndroidLiteRtSession` (`LiteRtEngineDriver.kt`) already exposes
  token-streaming via `sendMessageStream`, and both engines enforce
  strict RAM mutual exclusion (`ExternalLlmDriver::release()` /
  `unloadProcessingEngine()`) so two models never co-reside on an
  8 GB phone.
- `BottomBar.kt` (`SearchDockInput`, ADR-0016/0019) renders a 64 dp
  floating stadium dock with `[Back 48dp] [EssenciaTextField] [48dp
  trailing slot]` that rises with `imePadding`.

## Decision

### 1. Local-Only Schema Upgrade (`0009_local_search_index.sql`)
Add one shared migration that touches **zero** synced entity columns
or `sync_events` wire formats (`PRINCIPLES §4`):

- **Expanded `captures_fts` (FTS5):** Rebuild `captures_fts` to carry
  `capture_id UNINDEXED`, `title`, `summary`, `body`, `transcript`,
  `image_caption`, `tags`, and `links` (`tokenize = 'unicode61
  remove_diacritics 2'`). Maintain it synchronously inside
  `Database::upsert_capture_on` (after `capture_tags` and
  `capture_links` are rewritten in the same transaction) and on
  delete/tombstone, avoiding fragile multi-table SQLite triggers
  across `captures` + `capture_tags`.
- **Local-only `capture_embeddings` table (never synced, never
  exported in `backup.json`):**
  ```sql
  CREATE TABLE IF NOT EXISTS capture_embeddings (
      capture_id   TEXT PRIMARY KEY
                   REFERENCES captures(capture_id) ON DELETE CASCADE,
      model_id     TEXT NOT NULL,
      content_hash TEXT NOT NULL,
      dims         INTEGER NOT NULL,
      vec          BLOB NOT NULL,
      updated_at   TEXT NOT NULL DEFAULT (datetime('now'))
  );
  CREATE INDEX IF NOT EXISTS idx_capture_embeddings_model
      ON capture_embeddings(model_id);
  ```

- `vec` stores L2-normalized `f32` little-endian bytes (`dims * 4`).
  At 256 dims (MRL), 5,000 captures occupy ~5.1 MB on disk.
- Embedding vectors are validated before storage and during cosine
  scans: empty, all-zero, non-finite, norm-overflowing, or
  over-limit (`> 4096` dims) vectors are rejected on upsert/query
  and ignored as corrupt stored rows; a stored blob whose `dims`
  metadata disagrees with its byte length never compares.
- `content_hash` is the BLAKE3 hash of the canonical embedding text
  (`title + summary + body + transcript + tags + image_caption`).
  When a capture is edited, enriched by AI, or arrives via sync, a
  hash mismatch marks it stale for lazy background re-embedding.

### 2. Optional Multilingual GGUF Embedder via Existing `llama.cpp`

- Add `ModelTask.EMBEDDING` to `ModelCatalog` as an **opt-in**
  download (separate from Lite/Standard packs, ~150–300 MB; hybrid
  search degrades cleanly to expanded FTS5 when absent).
- **Default catalog candidate:**
  - Primary target: **EmbeddingGemma 2 (270M text GGUF, Apache-2.0,
    100+ languages, MRL 256/512/768 dims, mean pooling)** or
    **`multilingual-e5-small` (384 dims, mean pooling, Q8_0)** if
    the pinned `llama.cpp` submodule predates EmbeddingGemma 2
    architecture support.
  - **Explicit GGUF verification rule:** If evaluating
    `embeddinggemma-300m`, only accept GGUFs converted with
    `--sentence-transformers-dense-modules` (baking `dense_2` /
    `dense_3` projections) and verify cosine parity >= 0.99 against
    upstream before pinning SHA-256 in `ModelCatalog`.
- **Asymmetric prompt formatting:** Apply model-declared query vs.
  document prefixes (`query: ` / `passage: ` for E5; `SearchQuery` /
  `Document` for EmbeddingGemma) inside `essencia-inference`, truncate
  to `target_dims`, and L2-normalize after truncation.
- **No external vector DB extension (`sqlite-vec` / HNSW):** At
  personal-vault scale (<= 10,000 captures), an exact brute-force
  Rust dot-product loop over L2-normalized `f32` slices scans 5,000
  256-dim vectors in < 3 ms on arm64 with zero C extensions and zero
  index corruption risk.

### 3. Hybrid Ranking via Reciprocal Rank Fusion (RRF)

Expose `Database::search_hybrid(query, query_vec, limit)` and
`CoreHandle::search_captures_hybrid`:

- Run FTS5 BM25 (top `K_CANDIDATES = 40`) over active non-trashed
  captures.
- When `query_vec` is present for the active `model_id`, score active
  non-trashed `capture_embeddings` via dot product, filtering below a
  cosine floor (`MIN_COSINE = 0.35`) so unrelated queries never return
  semantic noise, taking top `K_CANDIDATES = 40`.
- Fuse by RRF (`k = 60`):
  `score(id) = (1.0 / (60 + rank_fts)) + (1.0 / (60 + rank_vec))`
  (omitting terms where a capture is absent from that leg; lexical
  exact matches naturally rank above single-leg weak hits).
- Fall back transparently to expanded FTS5 when no embedding model
  is installed or no embeddings exist for the active `model_id`.

### 4. RAM Mutual Exclusion & Background Indexing Discipline

Preserve ADR-0011's single-resident-model invariant:

- Serialize all inference work (capture enrichment, embedding
  backfill, query embedding, Ask Vault generation) behind one
  process-scoped coordinator so two engines never allocate model RAM
  concurrently.
- **Background indexing:** Runs only while foreground,
  `processingNoteId == null`, `!recording`, and `!askGenerating`.
  Processes stale/missing captures in small batches (e.g., 8 per
  pass), yielding immediately if a new capture enters the queue.
- **Engine handoff:** Unload the small embedding context before
  loading LiteRT-LM (Gemma 4 E2B) or running Ask Vault generation;
  release LiteRT-LM before running an embedding backfill burst.
  Unloads the embedder after a short idle window (45 s).

### 5. Search-Tab "Ask Vault" Conversation Bubble

Extend the Search tab (`ADR-0016`) with an opt-in grounded Q&A mode
toggled from the bottom search dock:

- **Dock affordance (`BottomBar.kt`):**
  - **Find mode (default):** `[Back 48dp] [Search field] [Clear 48dp when non-empty] [Ask bubble 48dp (ic_ask)]`. Tapping the Ask
    bubble with a non-empty query carries that query straight into
    Ask mode and submits it immediately.
  - **Ask mode (`askMode = true`):** `[Back 48dp (returns to Find)] [Ask field ("Ask your vault…", ImeAction.Send)] [Send / Stop 48dp (highlightFill / highlightInk)]`. Dock height stays locked
    at 64 dp (ADR-0019).
- **Grounded RAG contract (short 1–3 turn lookups, never a general
  chatbot):**
  - Retrieve top 5 captures via hybrid search (or FTS5 fallback) plus
    top 5 matching/upcoming tasks.
  - Format compact numbered context blocks (`[1] Title (date)\n...`)
    within a strict prompt budget (`<= 1,600` context tokens on
    Standard / Gemma 4 E2B, `<= 900` on Lite / Qwen 3.5 0.8B).
  - System prompt pins strict grounding: answer *only* from the
    provided vault items, cite sources inline as `[1]`, `[2]`, and
    explicitly state when the vault does not contain the answer.
  - Render streamed markdown/plain reply plus tappable **Sources**
    chips below each answer that open the exact `CaptureInspector`
    (or highlight the task).
  - Cap conversation memory at the last 3 turns (with a one-tap
    **New question** reset) to stay within mobile KV budgets.
- **Ephemeral history (local-only, unsynced):** Ask turns live in
  in-memory UI state for the session (cleared on process death or
  **New question**). No new synced table, no sync events, no schema
  coupling.
- **No model installed:** Tapping Ask when no text model is installed
  shows a calm inline empty state with a one-tap button to
  *Settings > Local Models* (never a fake answer).

## Alternatives Considered

- **`sqlite-vec` / HNSW native extension:** Rejected — adds a third
  native C build to Android/desktop toolchains and risks index drift,
  while brute-force Rust cosine over <= 10k 256-dim vectors is < 3 ms.
- **Syncing embeddings across devices:** Rejected — vectors are
  model-specific derived artifacts; syncing 1 KB+ blobs per capture
  would bloat `sync_events` and break when phone and desktop pick
  different embedding models.
- **Persisting synced chat threads:** Rejected — breaks PRINCIPLES
  §4 minimalism and adds conflict semantics for ephemeral Q&A.
- **Using the generative LLM (`Qwen3.5-0.8B` / `Gemma 4`) directly
  for embeddings:** Rejected — causal decoders produce poor retrieval
  embeddings without dedicated contrastive training and cost 3–10x
  more RAM/latency than a 120–300M encoder.

## Consequences

- **Positive:** Whole-vault Search immediately gains `transcript`
  and `tags` coverage in Phase 1 before any embedding model is
  downloaded; adding the optional GGUF embedder unlocks cross-lingual
  semantic search and accurate retrieval for Ask Vault with zero new
  native runtimes or sync protocol changes.
- **Negative:** One new SQLite migration (`0009`, backward-compatible
  with sync wire format), one optional ~150–300 MB catalog download,
  and a streaming generation callback across `essencia-mobile-ffi`
  and `LiteRtEngineDriver`.

## Implementation record (2026-12-22)

Implemented (Phases 1–5) and live USB-verified on Nothing Phone 3a
(expanded FTS5, `6/6` E5 embeddings, hybrid search, and Ask Vault
streaming on both llama.cpp `Qwen 3.5 0.8B Q6_K` and LiteRT-LM
`Gemma 4 E2B`; R8 arm64 release APK verified unsigned locally, signed
by tag CI on `v0.6.0`). Deviations from the proposal above, recorded
here:

- **Embedder:** shipped the opt-in `ModelCatalog.EMBEDDING_MODEL` as
  `TwinSunsLLC/multilingual-e5-small-gguf` (Q8_0, 384 dims, E5
  `query: ` / `passage: ` prefixes) — the proposal's fallback branch;
  EmbeddingGemma 2 was not adopted.
- **Cosine floor:** calibrated `MIN_COSINE = 0.79` in
  `store_embeddings.rs` (not the proposal's 0.35): Mongolian
  `"шүдний эмч"` → `"Clinic visit"` scores 0.7901 and English
  `"dentist"` scores 0.8256, while `"dentist"` negatives cap at 0.7883.
- **Grounding text:** `askCaptureContextText` (Kotlin) joins distinct
  non-blank `summary` / `body` / `transcript` / `imageCaption` lines
  per capture, so dates/times/details in body or voice transcripts
  reach the prompt (Rust caps each block inside `build_ask_prompt`).
- **Task due text:** `askTaskDueText` renders the structured due as
  `YYYY-MM-DD HH:mm` (timed) / `YYYY-MM-DD` (all-day or bare date),
  falling back to the free-text `dueLabel` — never the case-insensitive
  "No due date" sentinel.
- **Engine serialization (review bug 4):** Ask generation waits behind
  in-flight capture processing (bounded 60 s, cancellable with early
  return so a Stop during the wait never loads an engine or calls
  `beginAskTurn()`, `finally`-cleared "Waiting for capture processing…"
  status), releases the competing engine before each generation branch
  (synchronous `LiteRtDriverHolder.releaseNow()` on the IO worker for
  the llama.cpp path; the embedder for both), gates the auto-process
  queue and the manual Process button behind a generating turn, and
  re-arms the 120 s idle unload after every turn (`scheduleIdleUnload`)
  so no streaming engine is ever dropped mid-answer.
- **LiteRT-LM stop (review bug 2 + live USB fix):**
  `AndroidLiteRtSession.generateStream` polls in `100 ms` slices
  (`AtomicBoolean` + thread-safe `StringBuffer`), invokes
  `Conversation.cancelProcess()` strictly from the executor thread
  (never `close()` inside `MessageCallback.onMessage`, which deadlocks
  `litertlm-android` on the next turn), waits a bounded `10 s` grace
  window for `onDone`/`onError`, and closes the conversation once in
  `finally`. Live-verified on Nothing Phone 3a (2026-12-22): Stop
  returned in `2.78 s` with partial text kept, and the immediate warm
  follow-up completed in `6.50 s` (cold `"What is due this week?"`:
  `29.56 s`).
- **Retrieval hygiene:** trashed captures' tasks are filtered from Ask
  task retrieval/search (same rule as the Search TASKS list); the
  empty-retrieval refusal renders as a turn card (never a blank
  screen); stopping before token 1 keeps `Stopped` without appending an
  empty `AskTurn` to session history; stale source chips clear when a
  new turn starts generating; the conversation shows a mono "Thinking…"
  line and auto-scrolls on `(itemCount, answer.length)` so trailing
  source chips and error banners stay in view; deleting the embedding
  model unloads the resident embedder and clears the query-vector LRU.
