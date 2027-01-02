# DESIGN_SYNC.md — mobile ↔ desktop parity register

Living register (created 2026-12-13, ADR-0087) for what must be the
**same** on mobile and desktop, what may **differ in form**, and
what is deliberately **platform-only**. Update the table in the
same commit as any feature that changes a row. A sanctioned
divergence needs an ADR; an unsanctioned one is an **open gap**
(tracked in `TASKS.md`, not here as accepted state).

Companions: `PRINCIPLES.md` (framework + coordination protocol),
`DESIGN_SYSTEM.md`/`COMPONENTS.md` (mobile tokens/components),
`DESKTOP_HANDOFF.md` (D1–D12 asks), `SYNC_PROTOCOL.md` (wire),
desktop `docs/PRODUCT.md` + `TASKS.md` (desktop feature truth —
read there, never restate from memory).

## The rules

1. **Data semantics are identical, always.** Same core, same
   schema, same HLC/dual-stamp rules (ADR-0005), same migrations
   (desktop-owned sequence), same tombstones. Anything both
   platforms *compute* (smart rules, related ranking, tag
   normalization, due derivation) lives **once in
   `essencia-core::derive`/domain** and is called by both shells
   (HANDOFF D2) — never re-implemented per platform. If the two
   apps would visibly disagree about the same record, it's a bug,
   not a platform choice.
2. **Tokens and copy honesty are identical.** Desktop
   `TOKENS.toml` is canonical; palettes, Execute-1 rule, red-as-
   signal, type budgets, and status honesty (`LOCAL`, honest
   degradation, copyable errors) apply verbatim on mobile.
   Page-level density exceptions are named systems (ADR-0083),
   not drift.
3. **Same content, different form is the default for UI.**
   Desktop panels/sidebar/modals ↔ mobile sheets/dock/drill-downs:
   the *information and actions* should match; the *chrome* follows
   platform anatomy (mobile-ui skill). Cutting a block entirely
   on mobile is a divergence (needs ADR), not a form choice.
4. **Platform-only features stay platform-only — and stay honest.**
   Nothing MCP, external AI servers, CLI triggers, and compositor
   hotkeys are desktop-only (mobile has no MCP client and never
   syncs `mcp:*` rows, HANDOFF D6). Essential Key gestures, the
   capture composer, hold-to-talk, QS tile/share intake, and
   embedded packs are mobile-only forms of jobs desktop does with
   hotkeys/modals/servers. Platform-only ≠ invented capability:
   unknown = recorded unknown (PRINCIPLES §1).
5. **Deliberate divergences are recorded, dated, and reversible.**
   Each one names its ADR and the condition that would revisit
   it. "We'll maybe do it later" without an ADR is an open gap.
6. **Desktop ADR wins by default.** Where a desktop ADR and this
   register disagree, the desktop ADR wins until a mobile ADR
   records the divergence (mobile `AGENTS.md`).
7. **Bidirectional lockstep.** Whenever either desktop or mobile
   ships a change to a shared contract (tokens, schema/migrations,
   core/transport, AI extraction prompt/presets, backup, reminders,
   or parity features), the sibling repo must either mirror it in
   the same session or record an explicit follow-up row here and in
   `TASKS.md` in the same commit — no silent drift.

## Decision checklist (run before building any cross-platform feature)

1. Same underlying record/data? → core change + shared tests.
2. Same derivation? → put it in `derive`/domain **once**; both
   shells call it (desktop may need a coordination item, §M4).
3. Same user outcome, different chrome? → form difference, note
   the row as DIFFERENT FORM; no ADR needed unless content drops.
4. Content dropped on one platform? → divergence: mobile ADR +
   this register, with revisit condition.
5. Platform capability involved (hardware key, compositor, MCP,
   server binaries)? → platform-only row; verify it's real on
   that platform, never assumed from the other.
6. Tokens/copy touched? → canonical tokens only; honesty rules
   apply unchanged.

## Parity register

| Area | Desktop | Mobile | Rule |
|---|---|---|---|
| Domain records, schema, migrations | Owner (`0001`–`0010`, allocates numbers) | Byte copies (`0001`–`0010`); desktop adopted `0009_local_search_index.sql` 2026-12-28 (`JOIN captures` FTS5 + `capture_embeddings`) and owns `0010_tape_speakers.sql` (2026-12-30, `speaker_profiles` + `tape_segments`); rusqlite migration runner hardened 2026-12-31 (per-migration transaction incl. `user_version` stamp, `busy_timeout` 5000 ms, newer-schema downgrade guard, per-column legacy v5-sync fix-up in one transaction) — schema bytes and wire format unchanged | **Same** `0001`–`0010` (PRINCIPLES §4); **closed 2027-01-01:** desktop SQLx runner parity confirmed — `busy_timeout` 5000 ms beside WAL/`foreign_keys` (`src/database/mod.rs`), newer-schema downgrade guard (`DbError::UnsupportedSchemaVersion`, database untouched), and atomic bounded backups shipped in Desktop `46a14eb` (tree verified at `f2f3d97`); no gap remains |
| HLC, dual stamps, tag/link group ownership | ADR-0005; remote-drift bound + stale validation mirrored (`46a14eb`): `validate_remote_hlc_at` rejects a header `hlc`/`ai_hlc` more than the shared-core `MAX_REMOTE_HLC_DRIFT_MS` (24 h) ahead before any DB read/write, payload open, or `observe_sync_clock` — saturating limit, exactly at the bound accepted, both stamp groups pinned by `peer_sync_tests.rs`; non-capture sealed payloads decoded + header/payload-id verified before the transaction, stamp, or log write | ADR-0005 + ingest hardening (2026-12-31): header `hlc`/`ai_hlc` more than `MAX_REMOTE_HLC_DRIFT_MS` (24 h) ahead of the receiver wall clock rejected unlogged with the clock unadvanced; stale non-capture events opened + payload-validated before the stale log append, so a tampered/wrong-vault event cannot poison its `event_id`; HLC `bump` saturates at `(u64::MAX, u32::MAX)` | **Same** wire (receiver-side only, no wire change); **closed 2027-01-01:** desktop `46a14eb` mirrors both clauses — the bound is the shared-core constant itself (`crates/essencia-core/src/hlc.rs:29`, path-depended by desktop), stale/malformed events rejected without a stamp or log row, tree verified at `f2f3d97`; no gap remains |
| Sync protocol, pairing, sealing, tombstones | Peer sync (Phase A/B); `apply_peer_batch` + `peer_transport.rs` ACK-past pinned in `5bde4e0` (`poison_event_in_multi_event_batch_does_not_block_valid_batch_mates`, `poison_event_in_live_batch_applies_mates_and_acks_past_batch`) | Peer sync; per-event failures (incl. far-future HLC) collected in `BatchOutcome::failed`, batch-mates still apply, ACK-past | **Same** wire; UI placement differs; **closed 2027-01-02:** poison-event isolation converged on Desktop (`5bde4e0`) |
| Backup format (`backup.json` + Markdown files, core-rendered) | Export (records-only) | Export via SAF + **import merge** (mobile-only, ADR-0075) + optional **`media/<hash>` sidecar** (default on, ADR-0096) | **Same JSON schema**; converged — desktop adopted media sidecar + import-merge in Phase 6b (`8217833`). Mobile hardening (2026-12-31, schema unchanged): export writes Markdown + `media/` first and `backup.json` last as commit marker, truncated media copies count as missing, import caps `backup.json` at 64 MiB and each media blob at 256 MiB, a corrupt existing blob is hash-checked and replaced instead of trusted, and the core (`BackupSnapshot::from_json` + `engine.import_backup`) rejects unsupported versions — **closed 2027-01-01:** desktop `46a14eb` mirrors all three; **Batch 4b (2027-01-02):** `backup.json` stays version `1` with additive `#[serde(default)]` `speaker_profiles` (compact `embedding_b64`, legacy `embedding_blob` accepted on import) and `Capture.tape_segments`, profiles restore before captures to keep `speaker_profile_id` FKs intact, legacy v1 backups without segments preserve local `tape_segments`, and Markdown exports stay clean of raw vectors/segment JSON |
| Trash (30-day purge + empty) | Yes | Yes | **Same** semantics |
| AI extraction contract (built-in prompt, JSON schema, fallback honesty) | **Prompt v9** (`src/integrations/ai/llm.rs`): 2-stage pipeline — Stage 1 Vision Gate (thinking OFF + strict `vision_gate` json_schema) → deterministic Rust keep/discard gate → Stage 2 text extraction (strict `capture_extraction` json_schema); rules-only language/voice/accuracy/task rules + four worked examples; reasoning OFF by default (opt-in `reasoning_effort: "low"`); Quality preset = Qwen 3.5 4B Q4_K_M + `mmproj-Qwen3.5-4B-F16` + Whisper large-v3-turbo-q8_0 (~4.25 GB) | **Prompt v9** (`crates/essencia-inference/src/prompt.rs`): identical rules + 2-stage Vision Gate (strict `VISION_GATE_JSON_SCHEMA` / `EXTRACTION_JSON_SCHEMA` grammars); reasoning OFF by default (Engine configuration → Advanced mode), always OFF for Lite; mobile *extra instructions* append locally, unsynced (ADR-0084); 62-case bench (`38` baseline + `24` hardened, `scripts/prompt-bench.py`); **mobile-only Stage-1 false-discard rescue** (2026-12-20): lockscreen/homescreen labels override to useful_content when OCR holds a URL marker / dense prose or the scene names real app/web content — protects the small Lite model's mislabels, desktop gate unchanged | **Same** (Prompt v9 parity); mobile-only rescue-guard divergence |
| AI field ownership on save/enrich | ADR-0005 | ADR-0005 | **Same** |
| Smart-collection rules + related ranking | `derive` (source of policy) | Same `derive` via FFI | **Same** semantics (D2) |
| Collections UI | Dedicated view, live counts, browse members; right-press Share (plaintext/Markdown) + delete; no rename | Manual + smart rows on the **Collections sub-tab** (list view first — collections only, no captures until one is picked; smart via core-derived `smart_collection_members`; the second toggle-pill row was removed 2026-12-22 — list rows + floating New cover it, Share pill moved to the top row, system Back walks the sub-tab) + inspector smart rows; create from the create-only New sheet (floating **New** button above the dock in list view); **rename/delete by swiping list rows** (right = rename, left = delete, snap-back + confirm sheets; `rename_collection` FFI stamped+logged like delete); **live member counts on every list row** (workspace-wide via new `collection_member_counts` FFI — manual = stored membership, smart = rule-derived, trashed excluded; refreshed on toggle/trash/restore/sync); **complete member browsing** (paging stops once loaded members match the workspace count — no page-1-only filtering, no workspace drain); **per-kind empty-state guidance** (smart: rule-driven copy, manual: toggle-from-inspector — desktop wording) | **Parity reviewed 2026-12-21** (ADR-0079/0086): counts/browsing/empty-states closed. Deliberate form differences: compact `auto` + bare count on smart rows (full rule text lives in the inspector row), mobile-only rename (desktop has none), delete always offered (mobile has no MCP-client-connected state to gate on). **Converged 2026-12-21 + share landed:** counts/browsing/empty-states closed; **Markdown Collection Share** now shipped in shared core (patch 2026-12-21): `render_collection_markdown` renders one collection text-only (smart rule subtitle, trashed excluded, linked tasks, "No due date" omitted) behind a compact Share pill → preview sheet (inline `ACTION_SEND` ≤ 64 KiB, FileProvider `.md` above, SAF Save) — desktop's plaintext variant stays desktop-only |
| Inspector content | Links, linked tasks, related, collections, edit | Links, linked tasks, smart rows, edit; **related cut** (ADR-0086 note); **manual task due-date/time editing** (set/change/clear a linked task's due — floating-local `YYYY-MM-DDTHH:MM:SS` stamp + human label snapshot matching Local API v2 `update_task`; reminders/widget/AutoSync refresh); **structured summary typography** (bold Tape headings, hanging-indent bullets), **collapsed-by-default Show/Hide transcript toggle**, **TAPE export badge** (`tape`-tagged voice captures; legacy `meeting` read-compat), **legacy duplicate-marker display dedup** (one pill per formatted second, stored body untouched) — all 2026-12-30; **Option A pinned player + Overview | Ask tabs**, **seek-only marker pills + long-press label sheet** (Pass 1, 2026-12-30) | **Converged** (2026-12-21 + 2026-12-30): task dues closed the earlier gap; structured summary blocks, collapsed transcript toggle, TAPE badge, and legacy marker dedup converged across both repos 2026-12-30 |
| Inspector form | Right panel, section headers; structured summary typography + collapsed-by-default Show/Hide transcript toggle (2026-12-30) | Bottom sheet, bare blocks (ADR-0027); flush status-bar `EssenciaModalSheet` with 0.72 black scrim, 1:1 8×8dp pill grids, structured summary typography + collapsed-by-default Show/Hide transcript toggle (2026-12-30); **Option A pinned top — header + voice player + Overview | Ask tab bar above the scrolling body** (Pass 1, 2026-12-30) | **Different form** (bottom sheet ↔ right panel); both share the summary typography + transcript toggle |
| Local AI processing cancel | Stop (Close icon) / Process (Brain icon) Local AI action in `src/ui/views/inspector.rs` gated by `ai_status`; Stop resets to `idle` immediately (HLC tick + sealed sync event), cancels the worker cooperatively via a shared `Arc<AtomicBool>`, and commits under a single guarded write checking `cancelled \|\| deleted \|\| trashed_at.is_some()`; the all-caps header badge and the action-bar Stop are retired for the pinned-band telemetry strip card (`processing_telemetry_card`, one Stop affordance, 2027-01-01) | The inspector's processing telemetry strip card (`EssenciaProcessingCard`) carries the stage, the honest hairline, and the calm monochrome Stop while the capture is queued or processing (the single Execute stays spent at rest); it dequeues, cancels the job, halts llama.cpp decode cooperatively, discards the LiteRT-LM late reply, and commits capture + enrichment + extracted tasks under one guarded workspace lock checking `cancelled()`, `stamp.deleted`, and `trashed_at.is_some()` | **Converged** (2026-12-27; telemetry strip card parity 2027-01-01) |
| Events + Today's Schedule | Removed from For You (2026-12-16 parity rework); underlying `todays_schedule` helper retained for internal tests | **Discarded** (ADR-0070) | **Same** (removed from For You on both platforms) |
| For You | **6** pinned superscript-count filter pills (`Overdue`, `Today`, `Tomorrow`, `Future`, `No date`, `Past`), Pending hero (`{n} pending tasks` + `{n} overdue` / `Nothing open right now.`), `OVERDUE TASKS` / `TODAY'S TASKS` / `UPCOMING TASKS` / `NO DATE` partitions + single-bucket empty states; no schedule or recent strip | Pending hero + **6** filter pills (`Overdue`, `Today`, `Tomorrow`, `Future`, `No date`, `Past`) + overdue/today/upcoming/no-date partitions; no recent strip (ADR-0017/0070) | **Same** (desktop added `No date` in `e4d7e00`) |
| Search | Captures **+ tasks** (Spotlight) | Captures **+ tasks** (FTS + loaded-page transcript/tags + core `search_tasks` over active tasks, rendered under `TASKS` above `CAPTURES` using `DueTaskRow`) | **Same** (task hits landed 2026-12-21) |
| Ask Vault tape grounding (ADR-0113) | Slice 1 plumbing landed (desktop ADR-0012, 2026-12-30): `tape_ask` re-exported through Layer 5, `CaptureMessage::SelectCaptureAt` citation seek (marker-open path, no audio-startup race), `build_tape_ask_prompt` store delegation over real `tape_segments` (`6f43a25`) delegating excerpt selection, budgeting, and the honesty rule to the pure `essencia_core::tape_ask` contract (wired at `ai_runtime.rs`, 6,400-char budget, pinned by `store_tests.rs`); inline inspector Tape Ask tab (`5c65de6`) + edge-faded citation rail (`26d4ef1`) | Targeted tape excerpts replace the head-truncated transcript context in the Ask prompt; `[n] Title · MM:SS` source pills seek the inspector player on tap (Slice 1, 2026-12-30) | **Converged** (2027-01-01): desktop mirrors the tape-grounded Ask Vault end to end — excerpt-grounded prompt via the shared pure contract, inline Tape Ask tab (the inspector entry that asks one tape; mobile `d6dc891`), citation rail + `SelectCaptureAt` seek handler; tree verified at `f2f3d97`; no gap remains |
| Capture entry | Hotkeys, `--trigger` CLI, in-app modal | Essential Key/volume/assistant/share/QS; **no in-app capture** (ADR-0017) | **Different form** (platform) |
| Hold-to-talk | Hold = voice (hotkey) | Hold-to-submit latch (ADR-0065) | Same job, mobile form |
| Local AI delivery | Managed localhost servers, auto-installed binaries, External mode, GPU/CPU target, hardware probe + presets (`Lite` Qwen 3.5 0.8B Q6_K, `Standard`/`Balanced` Qwen 3.5 2B Q4_K_M on `llama.cpp` GPU, `Quality` Qwen 3.5 4B Q4_K_M) | Embedded engines, `Lite` (`llama.cpp` CPU, Qwen 3.5 0.8B Q6_K) / `Standard` (`LiteRT-LM` GPU + MTP, Gemma 4 E2B), custom imports/presets, CPU engine-check, Engine configuration; **mobile-only** invisible 3-tier `SYSTEM_PROMPT` prefix cache (RAM snapshot → disk `cacheDir/prefix_cache/<key>.bin` → cold prefill; survives process death + RAM-only 120 s idle unload; `prefix_cache_source` telemetry) | **Intentional GPU split** — desktop runs `llama.cpp` GPU effectively; mobile uses `LiteRT-LM` (GPU + MTP) for Standard while keeping `llama.cpp` CPU for Lite |
| Inference engine selector | llama.cpp only (single engine, no selector; GPU offload via Vulkan/CUDA) | llama.cpp (Stable, default for Lite) vs LiteRT-LM (GPU + MTP for Standard Gemma 4 E2B `.litertlm` bundle under `models/litert/`), routed through the same pipeline.rs/extraction.rs stages via the UniFFI `ExternalLlmDriver` bridge; whisper stays the universal audio engine | **Intentional platform split** (desktop has no LiteRT-LM path); extraction contract identical |
| Custom OpenAI-compatible AI endpoint | External AI mode (`src/integrations/ai/llm.rs`, `src/integrations/ai/mod.rs`, `src/ui/views/settings/local_models.rs`): custom base URL, model, and optional masked Bearer API key (never logged or exported in backups) | Custom endpoint (`CustomEndpointDriver.kt`, `CustomEndpointConfig.kt`, `CustomEndpointForm.kt`, `network_security_config.xml`): HTTPS + private LAN/Tailscale HTTP, Keystore-encrypted optional Bearer API key, optional Vision, in Settings and Onboarding Step 1 | **Converged** (2026-12-27) |
| Nothing Essential MCP | Removed 2026-12-24: cloud MCP integration deleted from desktop (see Log) | None; `mcp:*` rows never sync (D6). Mobile *exposes* an MCP + HTTP **server** (ADR-0105 Local API; ADR-0106 adds opt-in `write`/`update`/`delete` scopes, all default OFF = read-only; LAN bind accepts only loopback/RFC 1918/CGNAT/link-local peers, Settings warns the token and vault responses cross the network unencrypted even read-only, and stop/rotate drains then revokes keep-alive connections), unaffected | **Desktop removed its client**; mobile-only server surface |
| Peer-sync UI | Settings peer-sync surface (D11); ESSA2 code + scannable QR, paste-to-pair (Phase 6b); cards Paired devices → Sync options → Vault key → Pairing & network | Settings > Sync + pairing; QR + copyable text + paste entry (ADR-0088); cards Paired devices → Sync options → Vault key → This device | **Converged** (2026-12-16): both directions of code transfer live; real phone↔desktop LAN pairing + sync convergence verified 2026-12-13 (108 captures / 37 tasks, TASKS §M3) |
| Pairing payload format | ESSA2 compact binary via shared core (v1 decode retained, Phase 6b) | ESSA2 compact binary via shared core; v1 decode retained (ADR-0091) | **Same codec** (core-owned); converged — desktop ships ESSA2 encode + QR |
| Vault adoption on conflict | Merge / two-step erase offer (ADR-0090, Phase 6b) | Merge (core `rewrap_vault` re-seals phone log to peer vault) or erase-phone choice (ADR-0090) | **Same** (converged 2026-12-16: desktop ships the mirror merge/erase offer) |
| Vault-key recovery envelope (ESSAKEY1) | Desktop Phase 6c 2026-12-28: `tests/vault_recovery_vectors.rs`, `src/services/peer_sync.rs`, `src/platform/file_picker.rs`, `src/ui/views/settings/peer_sync.rs` | **Core codec shipped 2026-12-28** (Step 2b-1: `essencia_core::vault_envelope` + the three FFI functions) + **Settings/onboarding UI shipped 2026-12-28** (Step 2b-2: `settings/VaultKeyBackup.kt` — Settings > Sync "Vault key" group with three action rows: Export key (passphrase sheet with live entropy meter + SAF `.essencia-key`), Restore key (ADR-0090 merge/erase choice), Rotate key (caveat + re-seal + paired-device removal) and the onboarding Step 3 restore entry) | **Converged** (2026-12-28): same format, both repos run the shared golden vector (ADR-0110 §3/§5.6/§6.4); HANDOFF D12 closed; Settings card order and action-row copy converged 2027-01-02 |
| Settings IA | Drill-down tabs (Appearance/Local Models/Hotkeys/Tape/Storage/Peer Sync/About — 7 tabs) | Drill-down pages (Appearance/Local Models/Capture/Tape/Storage/Sync/Local API/About — 8 pages) | **Different form**; groups mirror jobs |
| App self-update | None (package-manager updates) | Settings → About: manual check of public GitHub releases (`prerelease: true` skipped by default, 2027-01-02 amendment), checksum-verified PackageInstaller handoff (ADR-0092) | **Mobile-only platform feature**; repo made public 2026-12-14 to serve it; needs CI signing secrets for the production chain |
| Homescreen widgets | — | 2×2 next-task (live vault read; flush 17sp sans-serif-medium title, succinct Doto-Medium due hero via `widgetTaskDueLabel` tinted by color resource; tap morphs open/return from widget bounds via `CLEAR_TASK` fresh launch) + 2×2 Text/Voice quick-capture pill buttons via trampoline (own `taskAffinity` — full app never opens) into the standalone composer no-screenshot branch, bottom-glide only, glyphs follow the icon pack + 2×2 Tape widget (ADR-0111 fast entry, label reads **Tape**, 16dp grid: TAPE dot title, centered 72×32 pack-aware twin-reel emblem, RECORD dot pill; persistent `widget_status_dot` tinted Signal Red live / `widget_muted` paused + 24sp Doto timer readout + combined status/marker dot strip + centered 58×26 active twin-reel emblem + Add marker/Pause/Stop glyph pills, with a screen-gated 1 Hz partial tick; resource-only colors); long-press app shortcuts Text/Voice/Sync/Tape via the same trampoline (Sync runs in background via SyncService cold-open). Widget readouts render through `widget/WidgetDotTextRenderer.kt` (Doto Medium, monospace fallback, white on transparent, proportional 0.60 auto-fit floor, optically centered colon). Theming is resource-based and device-matched (dark card = mobile-only `widgetSurface #1B1B1B` token, `widget_muted` `#525252` Light / `#8E8E8E` Dark); shortcut icons: Light transparent black glyphs, Dark adaptive icons (`#1B1B1B` background fills the circle, white glyphs at Light proportions) (ADR-0097) | **Mobile-only platform feature** |
| Due-task reminders | Opt-in (default off) T−30 lead + 15m grace window, `(task_id, due_at)` dedup, Settings → Appearance switch, global toast + cross-OS notifications (`notify-send` Linux / `osascript` macOS / WinRT toast Windows) | Opt-in (default off) exact-alarm notification 30 min before a timed due task; single-chain scheduler, deduped per task@due, vault-fresh reads (ADR-0099) | **Same semantics**, different form (OS notification mechanism) |
| Navigation IA | Sidebar (For you/Library/Collections) + Search overlay | Dock tabs (For You/Library/Search/Settings) | **Different form** |
| Design tokens, palettes, Execute/red rules, type budgets | Canonical `TOKENS.toml` (`radius.medium = 20` since ADR-0095 overwrote the old 8px cap on both platforms) | Generated by `scripts/gen_tokens.py` (`Tokens.kt` delegates + mobile-only tokens) + verified by `TokensParityTest` | **Same** |
| Capture composer bar | Hotkey/modal capture (no persistent bar) | Full-width yellow stadium bar, ink-on-yellow, ink send circle (ADR-0094) | **Different form** (platform); palette values canonical |
| Accessibility bar | Automated WCAG 2.1 AA contrast suite (`src/ui/theme/mod.rs`), Tab/Shift+Tab focus fallback, media-only tooltips (`docs/ACCESSIBILITY.md`) | WCAG + TalkBack/48dp/reduced-motion (ADR-0080) | **Same bar**, platform mechanics differ |
| Clipboard capture | Focus auto-probe (text, 4,096-char cap) + floating bottom-center `clipboard_overlay` banner; paste ingest in quick capture | Foreground-resume probe (text **+ image**) + floating scaffold banner; capture stores full text re-read at tap (ADR-0089) | **Same job, floating banner on both**; image probe + full-text body are mobile-ahead |
| Capture entry (clipboard-adjacent) | Hotkeys/`--trigger` | + QS tile/notification/gesture Open foreground the app, which also probes | **Different form** (platform) |
| Web-link captures | First-class kind + inspector links (link titles via AI extraction) | Synced web captures render; **mobile link intake** (2026-12-21): standalone http(s) URLs from share-sheet / clipboard-suggestion / composer text send save as kind='web' with links[] (domain-derived title; no network title fetch — offline, PRINCIPLES §2) | **Converged** (intake); mobile skips page-title fetch, desktop AI extraction fills link titles |
| Tape Mode (Phase 1) | **Phase 1 Slice C shipped 2026-12-28**: streaming pause/resume WAV recorder (`StreamingWavFile` 5 s header patch, `Send+Sync` handle), chunked Whisper (`transcribe_wav_chunked` ≤45 s single-pass, 60 s windows/2 s overlap), `complete_structured_json` + Map-Reduce mirror (`services/ai_tape.rs`, `TapeRecorderOverlay` + Library `Tape` pill, `M`/`Ctrl+M` markers, Esc discard guard (>5 s), live stage telemetry strip card (`processing_telemetry_card`, 2027-01-01), 200 ms reduced-motion poll, clickable `[MM:SS]` seek buttons + seek-on-open fix; Slice 7b polish (2026-12-28): clickable `Add marker` Secondary button, muted pills for idle READY / paused PAUSED, two-step Discard confirm for takes > 5 s (`tape_recorder.rs` + `app/tests/tape.rs`) | **Phase 1 Slices A+B shipped 2026-12-28** (ADR-0111): `tape`-tagged voice captures (`meeting` read-compat, `save_meeting_note`, streaming blob ingest), 30 s windowed whisper transcription (2 s overlap, silent-window skip, additive chunked C symbol with cancel/progress), Map-Reduce tape notes (`TAPE_MAP_PROMPT`/`TAPE_REDUCE_PROMPT`, grammar-enforced), marker/transcript/tag invariants; Slice B mobile UI: crash-safe streaming WAV recorder (foreground service + 5 s header flush), Library `Tape` entry, `TapeRecorderSheet` (pause/resume, markers, single Execute Save, 3 s-armed Discard), orphaned-draft recovery banner, inspector "Markers" time-only pill row + polled telemetry strip card; **fast entry points** (ADR-0111 addendum, mobile-only): QS Tape tile, morphing 2x2 Tape widget (idle Record pill → live Chronometer/marker count/Highlight-Pause-Stop pills, resource-only colors per ADR-0097), Essential Key `ACTION_MEETING` gesture, long-press `meeting` shortcut, service-owned Stop-and-save + seeded start; Slice 5: Library `Tape` filter pill + floating Start tape/Open tape button (idle tap autostarts the session the moment the sheet opens) + "No tapes yet" empty state; Slice 6: Voice Composer Tape Mode pill with seeded handoff (`ACTION_START_SEEDED` + `handedOff` latch, zero lost words); Slice 7a (F2): persistent last-sync outcome readout in Settings > Sync; **Tape Mode slices 1 + 3** (ADR-0111 §9, 2026-12-28): canonical `tape` tag with `meeting` read-compat (`is_tape_tag` everywhere — bridge invariant, Library filter, inspector marker rows, `count_captures_with_tags` badge), marker-agnostic `TapeKind` classifier (meeting/lecture/interview/general, fail-open to general) picking four Map/Reduce prompt variants on one `key_points` schema (legacy `decisions`/`key_decisions` parse as aliases), pure-timestamp marker emphasis through the per-chunk `Marked moments:` header (no raw `[MM:SS]` in Highlights or the summary), and pure `[MM:SS]` markers with the sheet's inline relabel editor retired; user-facing copy reads **Tape**, every upgrade-sensitive `Meeting*` Android ID stays internal; every tape stage forces thinking off (`enable_reasoning: false`) with `extended` + `enforce_grammar` on, so Classify/Map/Reduce always keep the stage JSON grammar | **Same data/pipeline, Different form** (Phase 1 parity; no shared wire-format/token/migration change) — mobile foreground service + bottom sheet ↔ desktop Iced recorder overlay; fast entries are mobile surfaces (desktop uses `M`/`Ctrl+M` hotkeys). **Converged (Log 2026-12-30):** Tape Prompt v3.3 frozen verbatim across both repos (classify + Map/Reduce variants) with Guards A/B/C mirrored in Rust and `scripts/tape-bench.py`; the classifier, `key_points` schema, and `tape` canonical tag converged, with `meeting` kept as read-compat. Phase 2 deferrals (ADR-0111): Flip-to-Record, mid-tape photos, live captions |
| Voice ID & offline speaker separation (`0010_tape_speakers.sql`) | Shipped v0.2.0 (ADR-0011): Pyannote 3.0 + WeSpeaker ONNX pair or custom `.onnx` slots in `Settings > Local Models`, `Your voice` enrollment and `Saved voices` (excluding self) in `Settings > Tape`, inspector rename/merge/save (`src/ui/views/settings/local_models.rs`, `src/ui/views/settings/tape.rs`, `src/services/ai.rs`) | Shipped v0.8.0 (ADR-0112): Pyannote 3.0 + WeSpeaker ONNX pair or custom `.onnx` slots via `sherpa-onnx` in `Settings > Local Models`, `Your voice` enrollment and `Saved voices` in `Settings > Tape`, inspector rename/merge/save; non-speech bracket-only gate runs before diarization (`5aac28a`) and non-diarized re-transcribe clears stale segments (`ceaf688`) | **Full bidirectional sync** (ADR-0114 / Desktop ADR-0014, 2027-01-02): `speaker_profiles` sync via zero-migration `("collection", "speaker_profile:<id>")` log entries with convergent `is_self` tie-break and tombstone voiceprint zeroing; `tape_segments` ride inside `Capture` under the AI dual-stamp group (`None` preserves local turns, `Some(vec![])` clears). Synced 256-dim embeddings assume matching embedding space (built-in WeSpeaker ResNet34-LM matches across Mobile and Desktop; custom ONNX embedding models stay device-local unless matched on both devices). |
| LAN discovery (mDNS) | `LanDiscovery` / `parse_resolved` in `src/integrations/peer_transport.rs`: filters parseable, non-unspecified, non-zero-port TXT `addrs` before capping at `MAX_ADDRS`, and rejects resolved A/AAAA records when `port == 0` (`bb32d18`) | `crates/essencia-transport/src/lan_discovery.rs`: identical filter-before-cap and `port != 0` rejection (`b4bf7ef`, PR #24) | **Converged** (2027-01-02); cross-checked by `peer_transport_tests.rs` |
| Backup capture slug uniqueness (PR #25) | `src/services/export.rs`: `unique_slug` and `used_slugs` use `HashSet<String>` so suffixed slugs cannot collide again (`4a05307`, `export_backup_paths_are_unique_under_slug_collisions`) | `backup.rs` (`HashSet<String>`, PR #25) | **Converged** (2027-01-02) |
| Blob receiver validation & NACK accounting (PR #27) | Inherits `BlobReceiver` chunk pre-validation and discard mode via sibling `essencia-transport` path dependency; adds `stats.blob_failed += 1` on inbound `BlobAck { ok: false }` (`4a05307`, `peer_transport_tests.rs`); fixes `BlobWant` ordering relative to `BatchesDone` (`5bde4e0`) | `BlobReceiver` chunk pre-validation and discard mode shipped (PR #27); `iroh_transport.rs` increments `stats.blob_failed` on inbound `BlobAck { ok: false }` (`a030154`, `rejected_blobs_send_negative_ack_and_count_blob_failed`) and fixes `BlobWant` ordering relative to `BatchesDone` (`a030154`) | **Converged** (2027-01-02): both sides count `stats.blob_failed` on NACK and send `BlobWant` in the right order relative to `BatchesDone` |
| Transport concurrency & admission caps (PR #37) | `src/integrations/peer_transport.rs` (`5bde4e0`): mirrors `MAX_PENDING_HANDSHAKES = 4`, `MAX_CONCURRENT_SESSIONS = 4`, `MAX_SESSIONS_PER_PEER = 2`, `DIAL_TIMEOUT`, post-auth permit swap, serialized outcome delivery, 2 s shutdown drain-abort, dual-ALPN `serve_loop` wired into `src/app/lan_listener.rs`, ADR-0009 §1 updated | `crates/essencia-transport/src/iroh_transport.rs` (PR #37, `5fef71d`): `MAX_PENDING_HANDSHAKES = 4`, `MAX_CONCURRENT_SESSIONS = 4`, `MAX_SESSIONS_PER_PEER = 2`, `DIAL_TIMEOUT`, post-auth permit swap, serialized outcome delivery, 2 s shutdown drain-abort, dual-ALPN `serve_loop` | **Converged** (2027-01-02) |

## Maintenance

- Feature lands → update its row in the same commit.
- New divergence → ADR first, then row update.
- Desktop ships something new → check its `PRODUCT.md`/`TASKS.md`
  and add a row (gap or divergence) rather than discovering drift
  later. Periodic sweep belongs with release cuts.
- This file is mobile-repo-owned (the desktop lead has its own
  docs); cross-repo *changes* still follow the PRINCIPLES
  coordination protocol — this register records state, it does
  not edit desktop.

## Log

- **2027-01-02**: Essencia v0.8.1 / v0.2.1 lockstep patch — Inspector
  **Reprocess** split button & one-time override sheet/panel converged
  across both shells (incomplete/fallback `Process` keeps `Execute`
  Essential Yellow, completed `Reprocess` uses calm monochrome
  `Secondary`, `▾` opens one-time engine / re-transcribe / tape-type
  overrides without mutating saved defaults; Mobile adds `UiIcon.Edit`
  matching Desktop's `edit.svg`, 30 glyphs / 34 generated dot icons,
  and compact `48.dp` `Edit` / `ShareUpload` / monochrome `Delete`
  action bar; Desktop keeps `prior_ai_status` across Stop and atomically
  dedupes/replaces obsolete open AI tasks inside `save_ai_result` while
  preserving completed tasks). Diarized non-speech speaker-label gate
  converged (both shells short-circuit bracket-only Whisper segments
  before `sherpa-onnx` diarization AND strip leading `[MM:SS]`/`[H:MM:SS]`
  + `<SpeakerLabel>:` prefixes only when a timestamp leads the line).
  Mobile fixed Android Share-sheet coroutine cancellation (clears state
  synchronously before dispatching save → refresh → auto-sync →
  auto-process on the processor scope), reduced Settings and For You
  first-composition work (Gate B C4), and amended the updater
  (`UpdateChecker.parseReleaseObject`) to skip `prerelease: true`
  releases by default (ADR-0092 amendment). Desktop fixed `1 update` /
  `1 file` pluralization in `peer_sync.rs`, fixed `tape.rs` sample error
  tint (`tokens.error`), and mirrored Mobile's speaker-model picker
  (`Installed` / `Available to download`, `speaker_custom_summary`,
  download busy gating, pure selection — delete stays in Manage model
  files), retiring the 2026-12-31 "desktop picker state unverified" and
  stale `tape.rs` copy notes. No new dependencies, SQLite migrations,
  wire-format changes, or prompt edits (`prompt.rs` / `llm.rs` frozen).
- **2027-01-02**: Pre-tag visual consistency sweep. Mobile
  `EssenciaProcessingCard` retires `processingOrbitBorder` and keeps the
  calm static 1dp border (yellow-tinted while active, `dividerSubtle`
  when queued) so the 2dp hairline is the single motion cue inside the
  card, matching Desktop 1:1; `processingOrbitBorder` stays on Library
  cards. Desktop fixes: shrink `icon_label_button` width (new
  `icon_label_button_fill` for stretched/fixed-width callers), audio seek
  rail elapsed/remaining colors swapped to yellow/surface_raised,
  Inspector `Original` no longer shows an orphan top divider, `Overview |
  Ask` segments stretch full width and center, `Tape` labels in Related
  rows and Library cards, Library previews clamp to a lead line + 180
  chars, and the `New tape` action moved from the filter rail to the
  Library header bar. Goldens re-recorded; COMPONENTS/PRODUCT notes synced.
- **2027-01-02**: Telemetry strip polish on both shells (no wire,
  schema, prompt, or dependency change): mobile emits `transcribe`
  progress only when Whisper actually runs and both shells emit a
  generic `processing` tick before Stage 2 (case-insensitive mapping to
  `Processing`, no counter/progress); mobile's Stage verb row fills so
  the monochrome Stop pins trailing (inner label ellipsizes first); the
  desktop indeterminate 28% segment now rides the continuous
  `surface_raised` track. Goldens re-recorded; desktop COMPONENTS doc
  synced.
- **2027-01-01**: Inspector processing telemetry strip card converged
  across both shells (mobile `EssenciaProcessingCard`, desktop
  `processing_telemetry_card`): one shared stage table
  (`inspectorProcessingDisplay` / `inspector_processing_display`), an
  honest hairline (determinate only when `total > 1`, else
  indeterminate), and one calm monochrome Stop per inspector. Desktop
  retires the all-caps header badge and the action-bar Stop; mobile
  retires the mono stage line and the yellow Stop-Execute slot. Rows
  89 and 115 reworded to match.
- **2027-01-01**: Release-gate sweep closed three parity-register open
  gaps against Desktop `46a14eb`–`f2f3d97` (tree verified at `f2f3d97`):
  the HLC row (the shared-core 24 h `MAX_REMOTE_HLC_DRIFT_MS` enforced
  receiver-side before any DB/payload/clock write; non-capture payloads
  verified pre-tx), the backup row (manifest-last commit marker, 64/256
  MiB import caps, corrupt-blob replacement), and the Ask Vault
  tape-grounding row (pure `tape_ask` excerpt contract wired end to end +
  inline Tape Ask tab — the ADR-0113 Step 5 inspector entry, mirrored on
  both shells). Their "open gap"/"desktop action" notes are retired; no
  wire, schema, or dependency changes on either side.
- **2027-01-01**: Desktop SQLx runner audit closed (parity register
  schema/migrations row). The desktop store sets `busy_timeout` 5000 ms
  beside WAL/`foreign_keys` (`src/database/mod.rs`), refuses a database
  whose schema version is newer than the newest known migration
  (`DbError::UnsupportedSchemaVersion`, database untouched), and ships
  atomic bounded backups — landed in Desktop `46a14eb`, tree verified at
  `f2f3d97`. The stale "desktop SQLx runner needs the equivalent audit"
  open-gap note is retired; no schema-byte, wire-format, or dependency
  changes on either side.
- **2026-12-31**: Mobile speaker picker restructure (Handout 1 Part 1) —
  `SpeakerModelPickerSheet` is now titled "Select speaker model": an
  **Installed** section shows the built-in pair plus one custom row
  derived from the shared `speakerCustomSummary(state)` helper (title /
  mono meta / ready, honest built-in-fallback copy), both select and
  dismiss; an **Available to download** section appears when the built-in
  pair is missing (select + download + dismiss). The per-slot
  `SpeakerCustomSlotBlock` and the always-visible empty Custom card are
  retired, replaced by a Ghost `Import segmentation model (.onnx)` /
  `Import embedding model (.onnx)` footer and the 256-dim embedding
  caption. The collapsed `SpeakerModelsRow` Custom branch reads the same
  helper; the Manage-model-files built-in row is renamed `Pyannote 3.0 +
  WeSpeaker` with `SPEAKER · … · ONNX · MIT / Apache-2.0` meta. This
  supersedes the picker anatomy in the settings-cleanup entry below.
  Divergence: **closed 2027-01-02** — Desktop `local_models.rs` now groups
  `Installed` / `Available to download`, renders `speaker_custom_summary`,
  gates downloads while busy, and keeps Delete strictly in Manage model files.
- **2026-12-31**: Mobile settings cleanup Part 1 — speaker models picker
  and Tape page parity. Mobile `SpeakerModelPickerSheet` is pure
  selection now, matching the 2026-12-23 picker contract: the
  delete/confirmation chrome and inline download row are retired; the
  Built-in row selects and downloads on tap; Custom ONNX selects and
  stays open for slot imports; `Import .onnx` dismisses before the
  page-hoisted SAF launcher (picker anatomy superseded later the same
  day — see the Handout 1 Part 1 entry above). All four pickers treat
  `diarizationDownloading` as busy. Deletion stays only in Manage model
  files, which now render a missing custom speaker slot with an honest
  `· missing` meta. The collapsed `SpeakerModelsRow` uses the shared
  DownloadProgressRow / two-line selector-box chrome, and the Settings
  root Tape hub row shows a single clean value (tape kind only). Tape
  page: `Your voice` owns the self profile (name + sample count,
  Rename/Forget) with quiet install captions; the single `Local Models`
  jump stays in Speaker separation; `Saved voices` lists only non-self
  profiles (no You pill). Divergence: **closed 2027-01-02** — Desktop
  `settings/tape.rs` already uses quiet no-models captions (fixed
  `sample.error` tint to `tokens.error`) and `local_models.rs` mirrors
  the pure-selection picker. `prompt.rs`, dependencies,
  and migrations untouched.
- **2026-12-30**: Mobile Pass 1 polish landed. Inspector: Option A layout
  — pinned header + voice player + Overview | Ask tab bar above a
  scrolling body; the collapsible "Ask this tape" dropdown is retired;
  the Ask tab keeps the session when tabs switch, shows a calm 3-dot
  "Thinking…" pulse while generating with a blank answer, and seeks the
  pinned player from citation pills without toggling playback. Player:
  one 48.dp row ([Play/Pause] [-10s] [+10s] + seek rail + monospace
  timer). Markers: pills are seek-only with an active highlight; a
  long press opens the "Label marker" sheet; the shared core helper
  `update_marker_label_in_body` rewrites only the text after the raw
  `[MM:SS]` stamp (ADR-0111 invariant 1) and exports through UniFFI.
  Speaker sheet: "Name for this speaker", "Save voice", error ink, no
  redundant Close button. Widget: `widget_tape_reels_dot.xml` is now an
  orthogonal 51-dot grid on one 3.00dp Cartesian lattice (unit-tested
  symmetry + minimum distance). Desktop parity: inspector form stays
  different (bottom sheet vs right panel); the marker-label helper is
  shared core code.

- **2026-12-30**: Mobile Pass 1.2 inspector polish landed. Player:
  two-row transport. The seek rail takes the full width on top. Row
  two centers [-10s] [Play/Pause] [+10s] and pins the monospace
  timer right; a unit-tested offset keeps the group centered until
  the timer overflows. Tabs: Overview | Ask now uses the shared
  `EssenciaSegmentedCapsule`. The dock variant stays pixel-identical
  for the floating Search | Ask Vault switcher. The sheet variant
  blends into the sheet surface. Speaker sheet: trimmed to the name
  field, Save name, and Save voice rows. Inspector Ask tab reaches
  Ask Vault parity. The body holds a stable height floor (tallest
  Overview height, min 380.dp). The header row carries Clear and an
  "Open in Ask Vault" handoff. IME-aware empty states cover NoModel
  (install CTA) and Idle (three example pills). Conversations render
  Ask Vault turn cards, a live streaming card, and an error banner.
  "Moments" pills seek only. A pinned stadium input dock holds the
  question field. Citation fix: a boundary timestamp belongs to the
  speaker whose segment starts in that second. Half-open containment
  comes next, then the closest start within 2 s. Desktop parity:
  inspector form stays different (bottom sheet vs right panel). Both
  platforms share the start-second citation rule (Desktop updated in
  `inspector.rs`, Mobile in `TapeAskController.kt`).

- **2026-12-30**: Mobile Pass 1.3 chat UI + Stop fix landed. Stop is
  instant and non-blocking in both Ask controllers: `stop()` flips the
  per-turn cancel flag, bumps the session epoch, and transitions to
  Stopped synchronously under the state lock (partial text lands in
  `turns` with citations parsed; late tokens are epoch-guarded out).
  `CoreAskVaultBackend` checks `cancelFlag()` before the llama.cpp RAM
  handoff and again before `streamAskLlama`, and its token callback
  drops late pieces. LiteRT cancel is deadlock-safe: `generateStream`
  tracks `nativeFinished`/`deferClose`/`streamStarted` and defers
  `conversation.close()` to a daemon single-thread close executor with
  a 1,500 ms grace (`LITERT_CANCEL_GRACE_MS`, was 10 s); the driver and
  backend skip engine work entirely when already cancelled. Tape -> Ask
  Vault handoff is now full: "Open in Ask Vault" stops any active tape
  stream and seeds the vault session (`seedFromTapeConversation`) with
  the carried turns, the tape as capture source, citation index `[1]`,
  the newest seek anchor, and the draft in the dock field. Chat UI:
  `AskTurnCard` replaced by `AskChatTurn` (right-aligned user bubble,
  frameless assistant reply, draw-phase 3-dot pulse); single-row
  horizontal citation rails replace the Sources/Moments FlowRows; the
  "Ask Vault"/"Sources"/"Moments"/"Ask this tape" headers are gone; a
  right-aligned Ghost Clear button resets the session. Search/Ask
  vocabulary expanded ("Ask anything in your library", "Find anything
  you've saved", "Ask about this recording", dock placeholders "Ask a
  question…" / "Find notes, tapes, or tasks…"). Desktop parity: chat
  form and Stop semantics stay mobile-only for now; desktop mirror open.

- **2026-12-30**: Desktop mirror Slice 1 plumbing landed (desktop
  ADR-0012, companion to ADR-0113): `tape_ask` re-exported via
  `services::core` (boundary gate intact, zero rusqlite/uniffi),
  `CaptureMessage::SelectCaptureAt` selects + lazy-loads `tape_segments`
  + lands playback on `seek_ms` through the marker-open path (no
  audio-startup race), and `SpaceStore::build_tape_ask_prompt` delegates
  to the pure core contract over real tape turns. The desktop Ask Vault
  UI excerpt upgrade and the Step 5 "Ask This Tape" entry stay open.

- **2026-12-30**: Tape-Aware Ask Vault Slice 1 landed (ADR-0113): pure
  `essencia_core::tape_ask` (turn scoring + top-3 ±1 window selection,
  `TAPE_ASK_SYSTEM_PROMPT` with inline `[MM:SS]` citations + speaker
  names + honest abstention, `extract_cited_timestamps_ms` parser),
  additive UniFFI (`TapeAskAnchorFfi`/`TapeAskExcerptFfi`/
  `TapeAskPriorTurnFfi`/`TapeAskPromptFfi`,
  `selectTapeExcerptForAsk`, `buildTapeAskPrompt`,
  `extractCitedTimestampsMs`), and the Mobile Ask Vault upgrade —
  targeted tape excerpts replace the head-truncated transcript context,
  source pills read `[n] Title · MM:SS` and tap-seek the inspector
  player through the existing marker-seek path. Zero-match tapes stay
  anchor-free (honesty rule). Prompt v3.3, Guards A–C, and migrations
  `0009`/`0010` untouched; zero new deps. **Open gap for desktop**:
  mirror the `tape_ask` module and the Ask excerpt path; the Step 5
  "Ask This Tape" inspector entry stays open on both platforms.

- **2026-12-30**: Tape speaker diarization Slice 3 landed (ADR-0112):
  multi-turn proportional alignment splitter in
  `essencia_core::diarization::align_transcript_with_turns` (a coarse
  Whisper segment spanning >= 2 distinct turns with >= 250 ms overlap each
  splits per turn, sentence/word units proportional to overlap; the
  single-turn + 1500 ms nearest-fallback path is unchanged), enrollment
  medoid consensus `select_enrollment_centroid` (L2-normalized candidates,
  medoid, >= 0.55 inlier cosine, >= 2 inliers, normalized mean, honest
  skipped counts), and transactional `merge_tape_speakers` +
  `remember_speaker_voice` stores (tape_segments + re-materialized
  `captures.transcript` + `0009` FTS5 in one transaction; running-average
  voiceprint merge) exported over UniFFI (`mergeTapeSpeakers`,
  `rememberSpeakerVoice`, `selectEnrollmentCentroid` + enrollment
  records). Android: `extractClusterEmbedding`/`encodeEmbeddingBytes` on
  the diarizer seam, `Settings > Tape > Your voice` card (enroll from up
  to 8 voice notes >= 5 s with truthful "Enrolled from X of Y" counts,
  10 s capture modal with RMS meter and 6 s minimum, confirmation-gated
  Forget), interactive speaker chips + rename/remember/merge sheet in
  `CaptureInspector`, and the `widget_tape_reels` XOR-notch fix (three
  independent paths, no evenOdd). Zero new dependencies, zero migrations,
  prompt v3.3 unchanged; core stays pure under `--no-default-features`.
- **2026-12-30**: Tape speaker diarization Slice 2 landed at parity
  across both repos (Desktop ADR-0011, Mobile ADR-0112): verified ~32 MB
  standalone ONNX speaker pack (`sherpa-onnx-pyannote-segmentation-3-0.onnx`
  `5,992,913` bytes MIT + `wespeaker_en_voxceleb_resnet34_LM.onnx`
  `26,530,589` bytes Apache-2.0, exact SHA-256 digests pinned identically
  in `ModelCatalog.kt` and `catalog.rs`, excluded from presets/packs);
  additive timed Whisper segments (`transcribe_wav_chunked_timed` /
  `essencia_whisper_transcribe_chunked_timed` + desktop `verbose_json`
  with plain-JSON fallback); native `sherpa-onnx` 2.0.4 engines (Rust
  crate in Desktop Layer 4 `src/integrations/ai/diarization.rs`,
  SHA-256-verified `sherpa-onnx-2.0.4.aar` on Android routing matching,
  alignment, and `[MM:SS] Label: text` formatting through
  `essencia_core::diarization` over UniFFI); fail-open Tape pipeline
  wiring (`"diarize"` stage); and live `Speaker separation` controls in
  `Settings > Tape` (toggle without models downloads first; delete resets
  toggle OFF). Prompt v3.3 and `0010_tape_speakers.sql` stay unchanged.
- **2026-12-30**: Tape speaker diarization Slice 1 landed at parity
  (ADR-0112 / Desktop ADR-0011): shared byte-identical migration
  `0010_tape_speakers.sql` (`speaker_profiles` + `tape_segments`, zeroed
  voiceprint blobs on delete), pure unconditional
  `essencia_core::diarization` (encoding, cosine similarity, running
  average, greedy 1-to-1 matching, turn alignment, rename/merge,
  transcript formatting), CRUD stores plus UniFFI exports (`rename_tape_speaker`
  re-materializes `captures.transcript` and rebuilds the `0009` FTS5 row
  in one transaction), `TapeKindPreference` (`Auto` / `Meeting` /
  `Lecture` / `Interview` / `General` — non-`Auto` skips
  `TAPE_CLASSIFY_PROMPT`), and live `Settings > Tape` (`Default tape type`
  + `Saved voices`, no unwired controls). **Converged:** zero new
  dependencies, zero wire-format changes; `sherpa-onnx` engine integration
  and enrollment land in Slices 2 & 3.

- **2026-12-30**: Inspector parity, TAPE share badge, legacy marker
  dedup, and notification/widget routing landed (commits `2ea37f9`,
  `bd9df66`). Mobile `CaptureInspector` gained structured summary
  typography (bold Tape headings, hanging-indent bullets), a
  collapsed-by-default Show/Hide transcript toggle, and
  `inspectorDisplayMarkers` — display-only dedup of twin same-second
  `[MM:SS]` lines in legacy pre-patch tapes (first wins; the stored body
  stays untouched, ADR-0111 invariant 1). Share exports badge
  `tape`-tagged voice captures **TAPE** (legacy `meeting` read-compat)
  and bold structured-summary headings in the Image Card and PDF through
  one shared `buildSummaryLayout`. `EssenciaModalSheet` sits flush below
  the status bar behind a 0.72 black scrim; the inspector and recorder
  pill grids are exact 8×8dp 1:1 via `tightHeight` pills and a lifted
  interactive minimum. Notifications route tape opens through disjoint
  PendingIntent request codes and replace `stat_sys_upload` with
  `UiIcon.Calendar` (task reminders) and `UiIcon.Sync` (sync
  notifications); the Next Task widget title is flush 17sp
  sans-serif-medium and the Tape widget keeps its centered twin-reel
  emblem (`widget_tape.xml`). No new dependencies, crates, migrations,
  or UniFFI exports.
- **2026-12-29**: Dot-matrix widget polish, Quick Settings cassette icon,
  and duplicate-second marker guards landed (mobile widgets + QS; marker
  guard on both mobile and desktop). `widget/WidgetDotTextRenderer.kt`
  draws widget readouts in Doto Medium with a monospace fallback (white on
  transparent, 0.60 auto-fit floor, ellipsis, 24-entry `LruCache` behind
  one lock). The next-task card drops the NEXT eyebrow for a flush 17sp
  sans-serif-medium title and succinct `widgetTaskDueLabel` Doto due hero (`Overdue`,
  `HH:mm`, `Tomorrow HH:mm`, `MMM dd HH:mm`;
  `widget_next_task_preview_due.xml` is the picker preview). The Tape
  widget aligns to a 16dp grid with a TAPE dot title, centered 72×32
  pack-aware twin-reel emblem, RECORD dot pill, persistent
  `widget_status_dot` tinted `widget_due_error` live or `widget_muted`
  paused (`#525252` Light / `#8E8E8E` Dark), 58×26 active twin-reel emblem
  (`widget_title` live / `widget_muted` paused), combined `PAUSED · N MARKS`
  status strip, muted marker-add icon when paused on a marked second, and
  a 24sp Doto timer with optically centered colons driven by a thread-safe
  screen-gated 1 Hz partial tick plus an `ACTION_SCREEN_ON` refresh. The
  capture shortcut pills follow the saved icon pack, and the two Quick
  Settings tiles use 11×11 dot glyphs (capture ring for Capture,
  full-presence cassette shell in `ic_tile_tape.xml` for Tape) with the
  labels "Capture" and "Start tape". Both
  repos ignore duplicate markers at the same formatted second and disable
  the `+` control when that second is already marked. Every widget tint
  stays a `widget_*` color resource (ADR-0097). No new dependencies,
  crates, or migrations.
- **2026-12-30**: Tape Prompt v3.3 frozen verbatim across both mobile
  (`crates/essencia-inference/src/prompt.rs`) and desktop
  (`src/integrations/ai/llm.rs`), keeping the positive five-example
  `TAPE_CLASSIFY_PROMPT`, action-phrase meeting task rule without a
  copyable example name, and lead-order `Return []` / `usually []` task
  gates on lecture, interview, and general variants. Guard C
  (`sanitize_tape_tasks`) gained matching title cleanup on mobile
  (`tape.rs`), desktop (`ai_tape.rs`), and `scripts/tape-bench.py`:
  scrubbing inline `[MM:SS]`/`[H:MM:SS]` timestamps and literal leading
  `"Owner:"` / `"Owner -"` / `"Owner —"` prefixes (preserving named
  owners), and dropping empty or placeholder task titles (`"None"`,
  `"N/A"`, `"No action items"`, `"No tasks ..."`, etc.) before dedup and
  capping. Earlier Wave A fixes keep `due_text` in multi-chunk Reduce
  input, drop placeholder bullets, drop legacy `"meetings"` tags, merge
  near-duplicate tasks while preserving `due_text`, and sentence-case
  all-lowercase titles. **Converged:** zero new crates, deps,
  migrations, or UniFFI exports.
- **2026-12-29**: Tape Prompt v2 and deterministic guards A/B/C landed on
  both mobile (`crates/essencia-inference/src/{prompt.rs,tape.rs,pipeline.rs}`)
  and desktop (`src/integrations/ai/llm.rs`, `src/services/{ai_tape.rs,ai.rs}`).
  All nine Tape prompt constants (`TAPE_CLASSIFY_PROMPT`, four Map, four
  Reduce) are byte-identical across both repos to tighten classifier
  boundaries, cut false tasks, curb truncation, and keep explicit closing
  or personal actions. Zero-token Guards A/B/C mirror verbatim across Rust
  and `scripts/tape-bench.py`: Guard A drops `Marked moments:` bullets and
  scrubs stray inline `[MM:SS]`/`[H:MM:SS]` stamps; Guard B adds `>= 80%`
  content-token near-duplicate suppression across sections, `8`/`5`/`5`
  section caps, and leaked overview field-label trimming; Guard C
  (`sanitize_tape_tasks`) strips `"due:"` prefixes, drops prose/marker/
  recording-timestamp/hallucinated-year `due_text` values, and caps tasks
  at `8`. `scripts/tape-bench.py` also stopped double-counting
  `heading-missing` inside `classify-miss` and added the `has_temporal_cue`
  filter. **Converged:** zero new crates, deps, migrations, or UniFFI
  exports.

- **2026-12-29**: Tape Mode real-recording fixes (Slices 1-3). Mobile
  hardened the LiteRT-LM seam: `AndroidLiteRtSession.generate()` now throws
  `IllegalStateException` on empty/blank replies with `finishReason` logged,
  and logs `max_tokens` truncation. `MEETING_REDUCE_MAX_TOKENS` bumped from
  768 to 1024. `PipelineTelemetry` gained secret-free tape metadata
  (`tape_kind`, `classify_failed_open`, `reduce_error`). Tolerant JSON
  parsing added: `deserialize_null_string` accepts null/string/array joined
  with spaces; `deserialize_null_string_vec` accepts null/bare string/array
  with object items (text/point/item/summary/title keys); `strip_trailing_commas`
  removes commas before `}`/`]` outside quotes. Whisper seam stitching upgraded:
  `STITCH_MAX_WORDS` raised from 6 to 14, fuzzy match added (skip_tail 1..=2,
  `STITCH_MIN_WORDS_FUZZY` = 4). `TAPE_TIMESTAMP_INTERVAL_MS` lowered from
  60_000 to 50_000. Classifier prompt updated to exact parity wording
  (`TAPE_CLASSIFY_PROMPT`); concrete example removed from `MEETING_MAP_PROMPT`.
  `assemble_meeting_summary` now deduplicates bullets across sections
  (key_points → open_items → highlights) with normalized matching, omits
  empty section headers, and separates overview from first section with
  `\n\n`. **Parity rules:** TAPE_CLASSIFY_PROMPT, MEETING_MAP_PROMPT example
  removal, STITCH_MAX_WORDS=14 + fuzzy tail tolerance, 50_000 ms stamp
  interval, tolerant JSON parsing, cross-section dedup, `\n\n` overview gap.

- **2026-12-29**: Tape Mode AI parity — thinking is off on every tape
  stage on **both** platforms. Mobile
  `crates/essencia-inference/src/pipeline.rs` passes
  `enable_reasoning: false` and `extended: true` to Tape Classify, Map,
  Reduce, and their retries. Attempt 1 runs fast-path
  (`enforce_grammar: false`) to avoid the 248k-vocab GBNF scan blowing
  the CPU decode deadline; only a parse failure triggers one retry with
  `enforce_grammar: true` using the lean `maxItems`-free stage schema.
  The user's Reasoning-mode toggle no longer changes a tape run. Desktop
  `src/integrations/ai/llm.rs` matches: `tape_classify_payload` pins
  `enable_thinking: false`, and `complete_structured_json` takes an
  explicit `enable_thinking` argument that its Map, Reduce, and Reduce
  retry callers pass as `false` (`src/services/ai.rs`). Both keep the
  schema/grammar available on the same stages, which the mobile gate
  needs (`schema_for_request` drops it whenever reasoning is on).
  **Converged:** no open thinking gap left on tape stages.

- **2026-12-28**: Tape Mode slices 1 and 3 landed on mobile (ADR-0111 §9).
  Slice 1 — one classifier call (`TAPE_CLASSIFY_PROMPT`, temperature 0.0,
  24-token cap, grammar-enforced) runs before Map on a marker-agnostic
  excerpt (`classifier_transcript_excerpt`: inline stamps stripped, 1800
  characters whole, else ~1200 head + `\n...\n` + ~600 midpoint tail on
  word boundaries) and fails open to `TapeKind::General`. The kind picks
  four Map and four Reduce prompt variants that share one JSON contract —
  Map `decisions` and Reduce `key_decisions` both became `key_points`
  (the old spellings parse through serde aliases) — and one summary
  heading (Key decisions / Key concepts / Key answers / Key points).
  Marker emphasis is now pure: `markers_for_chunks` assigns each user
  `[MM:SS]` moment to its chunk (`MARKER_CHUNK_TOLERANCE_MS` 15 s) and
  `format_chunk_with_markers` prefixes a `Marked moments:` header, so raw
  stamps stay out of Highlights, the summary body, and the multi-chunk
  Reduce input; a transcript-backed title never uses a bare marker line.
  Slice 3 — the canonical capture tag is now `tape` (legacy `meeting`
  stays read-compatible everywhere: `is_tape_tag`, the bridge tag
  invariant, `count_captures_with_tags` badge count, the Library filter,
  and the inspector marker rows). User-facing copy rebrands Meeting →
  **Tape** (Library pill, empty state, floating Record/Open button,
  composer **Tape Mode** pill, widget/shortcut/tile labels, notification
  title, saved title "Tape"); every `Meeting*` class, action, extra,
  and shortcut ID stays internal, so an upgrade keeps pending intents,
  widgets, and saved captures intact. Markers are pure `[MM:SS]` chips:
  the sheet's inline relabel editor is gone and every fast-entry marker
  drops a blank label.
  **Divergence (open gap):** desktop copy still says "Meeting" and its
  overlay/tags predate the `tape` canonical tag — mobile reads desktop
  `meeting` captures via the legacy compatibility. No desktop change is
  scheduled; Slice C mirrors the classifier, `key_points` schema, and tag
  when desktop picks it up.

- **2026-12-28**: Second-pass on-device smoke ran on the Nothing Phone
  3a. Install and launch, the F2 readout, the Library Meeting filter,
  trampoline autostart, marker, Save, and the seeded composer handoff
  pass. The Essential Key press, QS tile, widget placement, and meeting
  blob sync stay blocked or pending. See `docs/DEVICE_VERIFICATION.md`.

- **2026-12-28**: Recorded the Slice 7b desktop polish and synced the
  fast-entry docs. Desktop `tape_recorder.rs` gained a clickable
  `Add marker` button, muted pills for idle READY / paused PAUSED, and a
  two-step Discard confirm for takes > 5 s (`src/app/tests/tape.rs`).
  Mobile slices 1–7b passed automated tests, debug builds, and the
  Paparazzi golden gate. On-device smoke is pending; see the checklist
  in `docs/DEVICE_VERIFICATION.md`.

- **2026-12-28**: Meeting Mode fast-entry Slices 5–7a landed on mobile
  (handout contract 2). Slice 5: the Library `Meeting` entry became an
  inline filter pill (mutually exclusive with All/kind/Collections/
  Trash) matching the `meeting` tag case-insensitively; the badge and
  the pagination stop ride the workspace-wide core count
  (`count_captures_with_tag` / `meeting_capture_count`, zero
  migrations); floating Secondary Record a meeting/Open-meeting button
  (idle tap autostarts instantly) + "No meetings yet" empty state. Slice 6: the composer voice dock
  gained a **Meeting Mode** pill — disarm PushToTalk, `NonCancellable`
  stop, `ACTION_START_SEEDED` handoff with zero lost words (the
  `handedOff` latch protects the seed), temp-screenshot cleanup, then
  `MODE_MEETING` with autostart off. Slice 7a (F2): `SyncStateHolder`
  records the persistent last-sync outcome (manual + silent auto) and
  Settings > Sync renders it in the Paired devices group as one
  integrated boxed row (sanitized summary, monospace stamp; failure
  stays calm secondary text, cleared by a later success). No new
  crates, deps, migrations, or wire changes; desktop unchanged (its
  Meeting overlay and sync readout stay the desktop form).

- **2026-12-28**: Meeting Mode fast entry points landed on mobile
  (ADR-0111 addendum, Slices 1–4): `MeetingRecorderService` gained
  `ACTION_STOP_AND_SAVE` (self-contained NonCancellable save + draft/
  sidecar cleanup + auto-process enqueue) and `ACTION_START_SEEDED`
  (`StreamingWavWriter.startSeeded`); new QS `MeetingTileService`,
  2x2 `MeetingWidgetProvider` (ADR-0097 resource-only colors, live
  Chronometer, Stop-and-save pill), Essential Key `meeting` gesture
  (marker when active, else autostart), long-press `meeting` shortcut
  (main + debug parity), one-shot `EXTRA_MEETING_AUTOSTART`. No new
  crates, deps, migrations, or wire changes; desktop unchanged.

- **2026-12-28**: Meeting Mode Phase 1 closed on both platforms
  (ADR-0111, Slice D docs parity). Slice C shipped the desktop mirror
  the same day: `StreamingWavFile`/`StreamingAudioRecorder`, chunked
  Whisper, `complete_structured_json` Map-Reduce mirror,
  `MeetingRecorderOverlay`, clickable `[MM:SS]` seek chips, live AI
  progress + 200 ms reduced-motion poll. Synced both `TASKS.md` files
  and both `COMPONENTS.md` catalogs from the landed Slice A/B/C diffs.
  Automated gates recorded done for Slices A–C; the on-device Slice D.3
  smoke ran 2026-12-28 on the Nothing Phone 3a: recorder, pause/resume,
  markers, 60 s lock, Save + draft cleanup, progress, mid-run Stop,
  reprocess, and marker seek pass. Live phone↔desktop iroh sync blocked
  (desktop peer unreachable) — evidence in `docs/DEVICE_VERIFICATION.md`.
  Phase 2 deferrals per ADR-0111: Flip-to-Record, mid-meeting photos,
  speaker diarization, live captions.

- **2026-12-28**: Closed the last two cross-repo gaps in one pass.
  Desktop adopted `0009_local_search_index.sql` 2026-12-28 (`a8e829e`),
  so migrations `0001`–`0009` are shared byte copies again and the
  mobile-only deferral in the register row is gone. Desktop shipped the
  ADR-0110 mirror and ran the shared golden vector the same day
  (`acd529f`: `tests/vault_recovery_vectors.rs`,
  `src/services/peer_sync.rs`, `src/platform/file_picker.rs`,
  `src/ui/views/settings/peer_sync.rs`), closing HANDOFF D12 and the
  §5.6/§6.4 gate. Mobile Slice 2 hardened the same surface:
  `vault_envelope` wraps decrypted and serialized plaintext in
  `Zeroizing` and zeroizes `vault_key_b64` on every exit path,
  `Database::event_count` + `CoreHandle::sealed_event_count` expose the
  sealed-log size, and the Android restore/rotate flows now persist the
  identity key before unpairing, roll the re-seal back when the persist
  fails, and read every data category (captures, trash, tasks,
  collections, space events, paired devices, sealed events) before
  offering a direct adopt.

- **2026-12-28**: Step 2b-2 landed the Android vault-key recovery/rotation
  UI (ADR-0110 §6.3): `settings/VaultKeyBackup.kt` (export passphrase sheet
  with the live core entropy meter + SAF `.essencia-key` write, restore
  flow with the ADR-0090 merge/erase choice on a vault with data, rotate
  flow with the invariant-3 caveat + `rewrapVault` + paired-device
  removal), the Settings > Sync "Vault key backup" group, and the
  onboarding Step 3 restore entry. Unit tests pin the floor, restore
  plan, and rotation machine. Desktop mirror + shared golden-vector run
  (D12) stay open — release remains gated on them (§5.6).

- **2026-12-28**: ADR-0110 accepted (maintainer sign-off on the ESSAKEY1
  envelope, the Argon2id KDF, and `argon2` 0.6 as the one added crate).
  Mobile landed Step 2b-1 only: `essencia-core::vault_envelope` (seal /
  unseal, entropy estimator, zeroization, committed golden vector) and the
  three plain-data FFI functions. No shell UI, no schema, no backup-format
  change. **Open gap for desktop**: mirror the codec and run the shared
  golden vector (HANDOFF D12) before either platform ships recovery UI —
  row added above, item tracked in `TASKS.md`.

- **2026-12-30**: Tape Ask Slice 2.1 sweep & baked-in bidirectional Tape
  markers (ADR-0111 / ADR-0113 / Desktop ADR-0012): added pure shared
  `essencia_core::tape_markers` (zero toggles, raw stored markers untouched)
  handling bidirectional `[-12s, +10s]` chunk assignment, inline marker anchors
  for non-diarized timed transcripts, `+1` salience tie-breaking in `tape_ask`
  (only when `score > 0`), and turn-snapped marker seek (`resolve_marker_seek_ms`).
  Fixed Desktop `reset_inspector_disclosure` cancellation, Mobile
  `TapeAskController` per-turn cancel flag, single-window neighbor overflow
  guard in `tape_ask`, Mobile `Speakers`/`Ask this tape` unnesting and
  `onSaveOrphanDrafts` seek reset, and Desktop `Ghost` Clear / `tokens.error`.
  Added `-10s` / `+10s` player skip controls on both apps.

- **2026-12-30**: Tape Ask Slice 1.1 & Slice 2 parity (ADR-0113 / Desktop
  ADR-0012): `essencia_core::tape_ask` now preserves raw transcripts on
  non-diarized Tapes, packs turn windows priority-first within budget with
  `abs_diff <= 1` merging, boosts `"You"` and contiguous `"Speaker N"` labels,
  and rejects malformed stamps like `[16:9]`. Mobile removed the mutable
  `@Volatile tapeExcerptTexts` race and `pendingInspectorSeekMs` leak, and
  Desktop truncated Tape Ask prompt dates to `YYYY-MM-DD` and clamped/resumed
  `SelectCaptureAt` on loaded players. Both apps now ship collapsible inline
  **"Ask this tape"** Q&A inside the Tape Inspector (between `Speakers` and
  `Show transcript`) with ephemeral 3-turn sessions and clickable
  `[Speaker · MM:SS]` citation seek chips (Desktop completion helper lives in
  `src/integrations/ai/ask.rs`, keeping `prompt.rs` and `llm.rs` frozen).

- **2026-12-27**: Closed the Desktop Stop button gap in `essencia-desktop`
  (`src/ui/views/inspector.rs`: Stop/Process gated by `ai_status`,
  cooperative `Arc<AtomicBool>` cancellation, immediate idle reset with
  HLC tick + sealed sync event, and single guarded write checking
  `cancelled || deleted || trashed_at.is_some()`). Hardened Mobile's
  `crates/essencia-mobile-ffi/src/transport.rs` to commit user fields,
  AI enrichment, and extracted tasks under one workspace lock with both
  `stamp.deleted` and `trashed_at.is_some()` guards. Recorded parity for
  the Custom OpenAI-compatible AI endpoint + private LAN/Tailscale HTTP
  slice across both apps.

- **2026-12-25**: Desktop landed UI parity (`e4d7e00`: floating bottom
  clipboard card, 6th `No date` For You pill, tightened Settings copy) and
  3-OS platform support (`c672844`: Windows GDI screenshot, named-pipe IPC,
  cross-OS notifications, 3-OS release matrix). Mobile landed active/inactive
  dot-matrix dock icon pairs (`11cb858`), animated Pica mascots (`aabc862`),
  and Compose smoothness/responsiveness fixes (`40724cb`). Documented the
  intentional Standard-pack GPU split (`llama.cpp` GPU on desktop vs
  `LiteRT-LM` GPU+MTP on mobile) and synced migration lockstep notes
  (`0001`–`0008` byte-identical; `0009` mobile-only).
- **2026-12-24**: Desktop (`essencia-desktop`) removed its Nothing
  Essential Space cloud MCP integration: `src/integrations/mcp`,
  `services/mcp.rs`, `app/mcp_runtime.rs`, `handlers/mcp.rs`, the
  Settings > Integrations tab, and `docs/MCP_SPEC.md` are deleted.
  No shared contract changed as a result: design tokens, migrations,
  and `essencia-core` wire constants are untouched, so mobile needs
  no follow-up.

- **2026-12-30**: Desktop Pass 1 polish landed
  (`task_desktop_pass1_polish_v1`), converging the mobile Pass 1 log
  above: the collapsible "Ask this tape" dropdown is retired for the
  Option A layout — voice player pinned below the action bar +
  Overview | Ask tab bar (`SelectInspectorTab`, resets on capture
  change) above the scrolling body; the Ask tab renders the turns
  history, `Thinking…` indicator, seek-only citation chips, and a
  pinned question bar. Marker pills are seek-only
  (`auto_play: false` on `AudioSeekToMs` / `SelectCaptureAt` /
  `MediaAudioPlayAt` — no auto-start/resume anywhere); a labeled
  marker's label is a tappable button arming an inline relabel editor
  (draft input + Save/Cancel) saving through the shared core
  `update_marker_label_in_body` (ADR-0111 invariant 1) — inline form
  rather than mobile's long-press sheet, same core contract. Speaker
  sheet: "Name for this speaker" / "Save voice" / error-ink error line.
  Player row tightened (82 px toggle, `spacing::XS`). Zero new deps or
  migrations; `llm.rs` untouched; docs synced (`COMPONENTS.md`,
  `PRODUCT.md`, `README.md`, desktop `TASKS.md`).

- **2026-12-30 (Pass 1.4)**: Inspector de-bloat + player/player/thinking
  polish landed across both repos (`task_mobile_pass1_3_chat_ui_stop_fix_v1`
  follow-up). Mobile: the `Overview | Ask` capsule and the `Clear` +
  `Ask Vault →` actions merged into one switcher row (~64dp reclaimed,
  compact caption pills, Ask-tab title clamped to one line, rhythm
  tightened md -> smd/sm); `VoiceMemoPlayer` gained `compact = true`
  (1-row mini-player on the Ask tab; the `remember(file)` controller is
  untouched so tab switches never interrupt playback) and the full mode
  became a symmetrical 3-zone row (`00:00` left, `[-10s] [▶] [+10s]`
  true-center via `computeBalancedTransportOffsetX`, `00:49` right);
  both citation rails (inspector Ask + `AskSources`) are full-bleed via
  the shared `Modifier.horizontalBleed` helper (bleed = sheet/screen
  inset, inner padding keeps the first pill flush); the user chat bubble
  now always paints `surfaceRaised` with a `dividerSubtle`
  (on-sheet: `dividerStrong` @ 0.45 alpha) hairline; and the waiting
  label ("Thinking…" / "Waiting for capture processing…") shimmers via
  a draw-phase `drawWithContent` gradient (offscreen compositing, no
  composition-phase invalidation). Desktop: `voice_memo_player` row 2
  mirrors the symmetrical 3-zone balance and the pinned band padding
  tightened to `spacing::XS`; `tape_ask_tab` renders an animated
  `thinking_indicator_text` (400 ms dot cycle + cosine pulse alpha
  between text_muted/text_primary) while `state.tape_ask.busy`,
  deterministic when settled. Zero new deps, zero new icons, zero
  migrations; `prompt.rs`/`llm.rs` untouched; marker pills and
  citation taps remain seek-only.

- **2026-12-30 (Pass 1.5)**: Micro-polish landed across both repos.
  Mobile: `Modifier.horizontalScrollEdgeFade(scrollState, edgeWidth)` in
  `components/Surfaces.kt` adds a draw-phase `DstIn` alpha mask at the
  viewport edges (only while `canScrollBackward`/`canScrollForward`),
  applied after `horizontalBleed` and before `horizontalScroll` on both
  citation rails (inspector Ask lg bleed + Ask Vault `AskSources` md
  bleed); `VoiceMemoPlayer` full mode tightens the seek rail to
  `height(22.dp)` flush against a 36dp controls row (Column spacing
  Top, 36x36 play box), and the compact Ask-tab mini-player left-aligns
  its 18dp play glyph in a 26x36 `CenterStart` box on the sheet's left
  axis; the single `Overview | Ask` capsule is hoisted above the tab
  branches so it persists across switches (spring settle preserved) and
  shares one pinned row with `Clear` + `Ask Vault →` (sm gap + 1.dp
  divider = ~17dp separation; Ask body's `stableBodyMinHeight` now
  matches the Overview scroll body 1:1); the on-sheet user bubble uses
  `textPrimary` @ 0.08 tint + `dividerStrong` @ 0.35 hairline (off-sheet
  stays `surfaceRaised`/`dividerSubtle`); Ask Vault's `Clear` is the
  same calm muted text pill as the inspector row; the thinking-label
  shimmer guards zero width. Desktop: `voice_memo_player` tightens the
  seek-rail-to-controls column spacing to `2.0` (was `spacing::SM`).
  Zero new deps, zero new icons, zero migrations; `prompt.rs`/`llm.rs`
  untouched; marker pills and citation taps remain seek-only.

- **2026-12-30 (Pass 1.6)**: Pure top canvas, floating `[New]` pill,
  under-answer Copy/Share, and full inspector parity landed across both
  repos. Mobile: `AskVaultView` loses its top-right `Clear` row and
  `onClear` parameter entirely so the conversation starts at the top of
  the screen; `SearchModeSwitcher` gains defaulted `showNewChat = false`
  + `onNewChat: (() -> Unit)? = null` and renders a matching 48dp stadium
  `New` pill (`contentDescription = "New chat"`, press scale 0.94, Tap
  haptic) left of `Search | Ask Vault` via
  `fadeIn + expandHorizontally(Alignment.End)` / `fadeOut +
  shrinkHorizontally(Alignment.End)` with the `sm` gap inside the
  animated block (outer Row has no `Arrangement.spacedBy`); the scaffold
  derives `askHasChat` through a narrow
  `.map { ... }.distinctUntilChanged()` flow so token streaming never
  recomposes the dock/switcher, passes `showNewChat = askMode &&
  askHasChat`, and resets `searchQuery` + `askVaultController.reset()` on
  tap. Shared `AskAnswerActions(answer, modifier)` (blank guard, Copy via
  `ClipboardManager` + `UiIcon.Check` 1.5s feedback, defensive Share
  chooser via `runCatching`, `UiIcon.Copy`/`UiIcon.ShareUpload` 16dp at
  28x32/32x32, Tap haptic) renders older settled turns under the reply
  (`xs` then `lg`), the newest settled turn under the citation rail (`xs`
  gap) or directly under the answer (`xs`) when no rail attaches, and is
  fully hidden on Idle/NoModel/Generating. The inspector Ask row renames
  `Clear` to `New` (`New chat`), still hidden while empty with the capsule
  flush-left and the `1.dp x 12.dp` divider before `Ask Vault →`; its Ask
  tab places `AskAnswerActions` with the same gates (model present, not
  the empty hint, not generating). Desktop `tape_ask_tab` takes
  `IconPack`, renames `Clear` to `New` (still `ClearTapeAsk`, hidden when
  empty), and renders a quiet pack-aware Copy icon button (`"Copy
  answer"` tooltip, `CopyToClipboard`) under citations or each settled
  turn with no citations, hidden while busy or blank; no Share on desktop.
  Zero new deps, icons, assets, or migrations; `prompt.rs`/`llm.rs`
  untouched; marker pills and citation taps remain seek-only.

- **2026-12-30 (Pass 1.7)**: Edge-faded filter pills, Tape settings cleanup,
  and Speaker models in Local Models with custom ONNX import landed across
  Mobile and Desktop.
  - **Filter rails**: Mobile `Modifier.horizontalScrollEdgeFade` reuses its
    draw-phase `DstIn` mask on the For You and Library filter pill rails with
    hoisted `filterScrollState`; `EssenciaCollapsingSection` now clips
    vertically with `drawWithContent`/`clipRect` (`left = -size.width`,
    `right = size.width * 2f`) so the bled rail is not cut horizontally.
    Desktop `styles::edge_fade_style` + `surfaces::horizontal_edge_faded_rail`
    with pure `filter_rail_scroll_edges`, state fields
    `for_you_can_scroll_left/right` / `library_can_scroll_left/right`, and
    scroll handlers on both rails. Zero per-frame composition invalidation.
  - **Tape settings**: Mobile `SettingsTapePage` and Desktop
    `settings/tape.rs` drop speaker model cards/download/delete; both keep
    `Identify speakers` with a compact `Speaker models required` +
    `Local Models` jump when no pair resolves, `Default tape type` pills
    directly in their group, stacked full-width `Your voice` actions
    (`Enroll from voice notes` / `Record 10s voice sample`, re-enroll /
    record-again variants, no-models `Install speaker models in Local
    Models.` + `Local Models`), and `Saved voices` empty copy
    `No saved voices yet.`.
  - **Speaker models**: Mobile `SpeakerModels.kt`,
    `ModelRegistry`/`ModelsController`/`ModelImport` persist
    Built-in/Custom mode plus imported segmentation and embedding `.onnx`
    slots under app-private `filesDir/models/speaker-custom/`, validate
    `.onnx`, and resolve per-slot with built-in fallback; the picker sheet
    and Manage model files surface Ready/Downloading/Not installed/Custom
    states, download/cancel/delete, Import `.onnx`/Remove, and 256-dim
    voiceprint errors (`Custom speaker embedding model must output 256-dim
    vectors (got N).`). Desktop mirrors the contract in
    `ManagedAiConfigData`/`ManagedAiConfig` (`custom_diarization_mode`,
    `custom_diarization_seg_model`, `custom_diarization_emb_model` persisted
    in SQLite settings), shares `resolve_diarization_model_paths` across
    status readiness, Tape diarization, enrollment, sample embedding, and
    remember-voice, validates `.onnx` + `EMBEDDING_DIM = 256` in
    `integrations/ai/diarization.rs`, and renders the Speaker models card
    in Local Models in Built-in and External modes (native file picker
    OnnxModel filter; Manage model files lists built-in/custom speaker files).
  - Both apps kept `essencia-inference/src/prompt.rs` (mobile) and
    `src/integrations/ai/llm.rs` (desktop) untouched, added zero
    dependencies/icons/migrations/tokens, and added unit tests for
    resolution, validation, 256-dim errors, edge-fade state, Tape cleanup,
    and Local Models picker states.

- **2026-12-31**: Mobile migration atomicity hardened (stabilisation
  audit T1/S1). Each migration batch and its `user_version` stamp now
  commit in one transaction; a mid-batch failure rolls both back.
  The store sets `busy_timeout` 5000 ms beside WAL/`foreign_keys`,
  refuses a database whose schema version is newer than the newest
  known migration (`StoreError::UnsupportedSchemaVersion`, database
  untouched), and the legacy v5-sync fix-up checks all five
  dual-stamp/audio columns individually and applies the missing
  ALTERs in one transaction (a partially-applied set now repairs).
  Zero schema, migration-file, dependency, or wire-format changes.
  Desktop action: audit the SQLx runner for the same guarantees —
  per-migration atomicity is the SQLx default, but `busy_timeout`
  and a newer-schema downgrade guard are unverified there
  (`TASKS.md` §M4).
- **2026-12-31**: Sync header damage closure landed on mobile
  (shared-contract change, desktop mirror still open — see the
  HLC parity row). `essencia-core` now rejects a remote header
  stamp (`hlc` or capture `ai_hlc`) more than
  `MAX_REMOTE_HLC_DRIFT_MS` (24 h) ahead of the receiver wall
  clock, unlogged and without advancing the local clock, and
  opens + payload-validates stale Task/SpaceEvent/Collection/
  SyncPrefs events before the stale log append, so a tampered
  or wrong-vault stale event fails instead of poisoning its
  `event_id` against the genuine re-delivery. A far-future or
  otherwise invalid event is a per-event `BatchOutcome::failed`
  entry; batch-mates still apply (ACK-past, SYNC_PROTOCOL §5).
  No wire-format, envelope/AAD, migration, or dependency change.
  Desktop action: apply the identical bound and stale-event
  validation in its ingress path, then close the parity row.

- **2026-12-31 (Pre-v0.8.0 UI cleaning & architecture lock-in)**:
  Mobile and Desktop converged on three UI parity fixes, with Mobile
  adding mechanical `ArchitectureRulesTest` guards:
  - **Icons & triggers**: `brain` (Engine) and `sync` expand from the
    inner `9×9` box to the full `11×11` live box (`2..22`, dot edges
    `2.18..21.82`) across Classic and Dot Matrix packs in both repos;
    Mobile meeting shortcut and widget-preview PNGs switch to the
    cassette glyph (`ic_tile_tape.xml`); `EssenciaTileService` now
    launches `CaptureComposerActivity` directly in text mode with a
    disjoint `OPEN_ACTIVITY_REQUEST_CODE = 6`.
  - **Library filter parity**: both Mobile (`LibraryScreen.kt`) and
    Desktop (`src/ui/views/library.rs`) remove the redundant `"All"`
    pill; unfiltered is the default and tapping an active kind pill
    toggles it off, while the empty-state **Show all** CTA clears the
    filter.
  - **Legacy UI retirement & guards (Mobile)**: retired `EssenciaCard`
    (`AdwBoxedList` `12.dp` with optional `borderColor`, matching
    `ProcessingBorder`), migrated `ForYouScreen` and `TrashScreen`
    actions to `AdwButton` (keeping `EssenciaButton` only in the pill
    composer), made `EssenciaBanner` `Copy` opt-in (`copyText != null`),
    routed non-modal errors (`AskVaultView`, `SettingsLocalModelsEngineCheck`,
    `LocalApiUiParts`, onboarding `CustomEndpointForm`) to floating
    `AppToasts` via shared `sanitizeTransportError`, standardized
    `SettingsTapePage` modal rows to equal-weight `Modifier.weight(1f)`
    buttons with `colors.error`, made `CaptureInspector` speaker model
    resolution reactive, added `mkdir -p "$PERF_DIR"` to
    `scripts/adb-smoke.sh`, and locked every invariant with five new
    `ArchitectureRulesTest` guards.

- **2027-01-02 (Settings layout & copy sweep — mobile↔desktop parity)**:
  Mobile `SettingsSyncPage.kt` and Desktop `peer_sync.rs` reordered cards to
  Paired devices → Sync options → Vault key (→ This device on Mobile,
  → Pairing & network on Desktop). Sync options copy converged on "Sync
  images", "Sync audio" (`Voice notes and Tapes.`), "Allow relay (VPN & 5G)"
  (`Encrypted relay for VPN or mobile data.`), and "Listen on LAN" (`Sync
  automatically on your local network while open.` on Desktop). The Vault
  key group on both platforms now uses three calm action rows — Export key /
  `Save an encrypted key file offline.`, Restore key / `Load a saved key
  file.`, Rotate key / `Create a new key and unpair other devices.` — with
  compact trailing Secondary Export/Restore/Rotate buttons; Desktop keeps
  its inline passphrase/restore sheets and swaps Rotate into an inline
  confirmation banner with the invariant-3 caveat and Cancel (new
  `PeerSyncRecoveryRotateCancelled` handler). Desktop Paired devices uses
  Secondary Unpair, Primary Sync now + Secondary Pair device when paired,
  calm last-sync copy (`Up to date` / `Synced · N updates[, M files]`) and
  `YYYY-MM-DD HH:MM` timestamp. Desktop Storage hides the `SQLite (local)`
  chip on the normal path and converges backup copy (`Include images and
  audio` / `Save photos, voice notes, and Tapes in the backup.`). Desktop
  Local Models hides the resting `Idle` engine pill, labels active states
  Loaded/Running, and both platforms spell `Customized`. No schema, wire,
  backup-format, prompt, or ADR-0110 invariant change.

- **2027-01-02 (Batch 1 Tape QoL — mobile↔desktop parity)**:
  - **Playback speed (`1x`/`1.25x`/`1.5x`/`2x`)**: Mobile
    `VoiceMemoPlayer.kt` adds a monochrome tabular-mono speed pill in
    the full 2-row player right zone (`MediaPlayer` paused-state guard
    prevents accidental auto-resume, OEM rejection falls back to `1x`,
    controller reset restores `1x` per capture). Desktop
    `src/platform/audio.rs` adds a pure-Rust pitch-preserving WSOLA
    overlap-add time-stretcher (`1.0x` bit-identical bypass, seek
    generation reset, original-timeline `position_ms`) and a matching
    inline speed button in `inspector.rs`.
  - **Transcript tap/click-to-seek**: Shared pure turn parser
    (`TranscriptTurns.kt` on Mobile, `src/services/ai_tape.rs` on
    Desktop) matches `[MM:SS]`/`[H:MM:SS]` with optional speaker prefix,
    joins continuations, and falls back to plain text when no line is
    timestamped. Expanded inspector rows seek playback and highlight
    the active turn with `surfaceRaised`/`surface_raised` and a
    `2.dp`/`2px` Essential Yellow left rail.
  - **Single-capture export (`.md` / `.srt` / `.txt`)**: Both shells
    build `.srt` from `tape_segments` first and timestamped transcript
    turns second (monotonic non-overlapping `HH:MM:SS,mmm` cues, hidden
    when unavailable) plus clean zero-Markdown `.txt`. Mobile wires both
    into `CaptureShareSheet` (Share + SAF Save); Desktop adds an inline
    `Share / Export` panel with `Copy` and native `Save to file…`.
  - **Import external audio as Tape**: Both shells normalize imports
    to canonical 16 kHz mono PCM16 WAV (`<= 256 MiB`, `kind = "voice"`,
    `tape` tag, sanitized 60-char filename title, fallback
    `"Imported tape"`). Mobile adds `ACTION_SEND` `audio/*`
    (consume-once, cancellation-safe `dispatchPendingSharedAudio`) and a
    Library Tape `Import audio` picker (`MediaExtractor`/`MediaCodec` +
    fast RIFF/WAVE stream normalizer). Desktop adds pure-Rust WAV
    normalization plus bounded 120 s `ffmpeg` transcoding (honest
    missing-`ffmpeg` error) and `Import audio` in Library Tape filter
    and empty state. Zero new dependencies, migrations, wire changes, or
    prompt edits.

- **2027-01-02 (Batch 4 — Voice ID & tape segment sync, Desktop PR #25/#27 mirrors)**:
  - **Voice ID & tape segments bidirectional sync (ADR-0114 / Desktop ADR-0014)**:
    `EntityKind::SpeakerProfile` encodes in `sync_events` as
    `("collection", "speaker_profile:<id>")` via shared
    `encode_log_kind_and_id` / `decode_log_kind_and_id` so
    `0008_sync_columns.sql`'s `CHECK` constraint stays untouched.
    `Capture.tape_segments` rides in the AI dual-stamp group (`None`
    preserves local turns, `Some(vec![])` clears on re-transcribe).
    `incoming_wins_self_slot` resolves concurrent offline `is_self`
    enrollments by `(hlc, device_id, id)`. Deleted profiles clear
    `embedding_b64` / `is_self` before sealing and zero `embedding_blob`
    / `is_self` on receipt. Out-of-order segments fall back to
    `speaker_profile_id = NULL` while preserving labels and timestamps.
    Synced 256-dim embeddings assume matching embedding space (built-in
    WeSpeaker ResNet34-LM matches; custom ONNX models stay device-local
    unless matched on both devices).
  - **Desktop PR #25 mirror (`4a05307`)**: `src/services/export.rs`
    switches `unique_slug` / `used_slugs` to `HashSet<String>` so
    suffixed slugs never collide again.
  - **Desktop PR #27 mirror (`4a05307`)**: Desktop inherits
    `BlobReceiver` chunk pre-validation and discard mode from the
    sibling path dependency and increments `stats.blob_failed` on
    inbound `BlobAck { ok: false }`. Mobile `iroh_transport.rs`
    receiver `stats.blob_failed` accounting is deferred while Muse's
    PR stack is open.

- **2027-01-02 (Batch 4 follow-up — rebase, PR #27/#37 convergence, poison-event pinning, CI notices)**:
  - **Mobile Batch 4 rebase**: Rebased onto merged PRs #35–#37
    (`5fef71d` -> `bd8d996`, `a6f8cb4`) with zero regressions.
  - **Mobile `stats.blob_failed` & `BlobWant` ordering (`a030154`)**:
    `iroh_transport.rs` increments `stats.blob_failed` on inbound
    `BlobAck { ok: false }`
    (`rejected_blobs_send_negative_ack_and_count_blob_failed`) and
    fixes `BlobWant` ordering relative to `BatchesDone`.
  - **Desktop PR #37 mirror & poison-event pinning (`5bde4e0`)**:
    `src/integrations/peer_transport.rs` mirrors the concurrent
    dual-ALPN `serve_loop` (wired into `src/app/lan_listener.rs`),
    admission caps (`MAX_PENDING_HANDSHAKES = 4`,
    `MAX_CONCURRENT_SESSIONS = 4`, `MAX_SESSIONS_PER_PEER = 2`),
    `DIAL_TIMEOUT`, post-auth permit swap, serialized outcome
    delivery, and 2 s shutdown drain-abort (ADR-0009 §1 updated).
    Desktop also fixes `BlobWant` ordering relative to `BatchesDone`
    and pins poison-event isolation with
    `poison_event_in_multi_event_batch_does_not_block_valid_batch_mates`
    and `poison_event_in_live_batch_applies_mates_and_acks_past_batch`.
  - **CI notices check**: `.github/workflows/ci.yml` now runs
    `scripts/check-notices.py`.
  - **Parity rows closed**: Row 3 poison-event isolation, PR #27
    `BlobReceiver` / `stats.blob_failed`, and PR #37 transport
    concurrency / admission caps are now closed and converged.

- **2027-01-02 (Batch 4b — `speaker_profiles` & `tape_segments` v1 backup parity)**:
  - **Version stays `1`**: Additive `#[serde(default)]`
    `speaker_profiles` (compact `embedding_b64`, legacy
    `embedding_blob` byte arrays accepted on import) and
    `Capture.tape_segments` on both Mobile and Desktop; zero new
    dependencies, zero SQLite migrations, and Markdown exports stay
    clean of raw embeddings and segment JSON.
  - **FK-safe restore order**: Both shells restore `speaker_profiles`
    before `captures` / `trashed_captures` so `speaker_profile_id`
    foreign keys stay intact, validate voiceprint payloads before
    writing, keep re-imports idempotent, and preserve local
    `tape_segments` when importing legacy v1 backups that omit them.
