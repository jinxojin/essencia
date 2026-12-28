# ADR-0111: Meeting Mode — chunked transcription and Map-Reduce meeting notes (Phase 1, Slice A)

Status: accepted (2026-12-28) — Slice A ships the pure pipeline, the
additive whisper C ABI, the FFI wiring, and the streaming core save. No
UI, no recording mode, and no desktop mirror land in this slice; they
are the Phase 1 Slice B/C items listed in §7.

Related: ADR-0005 (dual-stamp split — the transcript stays in the AI
group, the user's markers in the USER group), ADR-0008 (on-device
processing + the whisper facade cdylib), ADR-0010 (automatic foreground
processing — Meeting Mode rides the same queue), ADR-0011 (resident
engines), `docs/PRINCIPLES.md` (capture never waits on AI), and
`docs/DESIGN_SYNC.md` (this slice is mobile-only until Slice B/C).

## 1. Gate — why this ADR exists

A meeting recording is far longer than one prompt's context window, so a
single Stage 2 extraction pass cannot summarize it, and a whole-file WAV
decode holds the entire recording in RAM. Meeting Mode needs a bounded
memory transcription path and a summary path that scales with recording
length. This ADR fixes the architecture, the hard invariants, and the
scope limits of Phase 1 Slice A before any of it is wired end to end.

## 2. Repo facts verified before drafting

- `essencia-whisper-ffi` builds as its own cdylib (`libessencia_whisper.so`)
  with a **separate** copy of `essencia-inference`, so its
  `cancel::CANCEL_GENERATION` static is a *different instance* from the
  bridge's. Cancellation therefore cannot be read from shared state across
  the dlopen boundary — it must travel explicitly as a C callback
  (`cancel_cb`) carrying the caller's `user_data`.
- The legacy C symbols `essencia_whisper_transcribe` and
  `essencia_whisper_transcribe_with_prompt` are the compatibility floor:
  bridges built against older facades keep working, so every new capability
  is an additive symbol resolved with `dlsym` and optional.
- `ingest_audio_blob_file` (`crates/essencia-core/src/engine.rs`) read the
  whole recording with `std::fs::read` — unbounded RAM for a long meeting.
- The sync wire format carries `CaptureKind::Voice` + `audio_asset` +
  `audio_duration`; nothing new is needed to sync a meeting capture.

## 3. Hard invariants

1. **The user's `[MM:SS]` body markers are never overwritten.** The
   transcript travels in its own field (`transcript`, AI group); the body
   keeps the user's typed markers verbatim, on both the Map-Reduce path and
   the deterministic fallback.
2. **The `meeting` tag always survives.** It is inserted before tag
   normalization trims the list (tail-trimmed, never the invariant tag),
   and the transport re-asserts it on save even if a future path drops it.
   Routing and filtering never depend on AI output.
3. **A failed or cancelled run keeps the full transcript plus markers.**
   The fallback never drops either and never fabricates model output.
4. **Silent windows are skipped, not decoded.** Speech-energy gating runs
   before each window; skipped windows still advance the timeline and
   re-stamp the next block.
5. **No new dependencies.** Zero Cargo crates, zero Gradle deps, zero SQL
   migrations, zero sync wire-format changes in this slice.

## 4. Architecture (Slice A)

- **Streaming WAV reader** (`crates/essencia-inference/src/wav.rs`):
  `WavChunkReader` hands out 30 s windows with a 2 s overlap (16 kHz mono
  f32). A fast path decodes 16 kHz mono PCM16 straight; any other shape is
  downmixed + linearly resampled block-wise (`DECODE_BLOCK_FRAMES`), so
  peak PCM RAM stays at one window plus one decode block. Unpatched zero
  `data` sizes fall back to the remaining file bytes.
- **Map-Reduce pipeline** (`crates/essencia-inference/src/meeting.rs`,
  `pipeline.rs`): transcripts over `MEETING_SINGLE_PASS_CHARS` (2400) or
  flagged `is_meeting` split into chunks (`map_chunk_char_budget(n_ctx)`:
  4500 chars at 4096 tokens, capped at 12000), each condensed by
  `MEETING_MAP_PROMPT`, then merged by `MEETING_REDUCE_PROMPT`. A single
  chunk short-circuits straight to Reduce. Chunk overlap
  (`MEETING_CHUNK_OVERLAP_CHARS`) and a case/punctuation-tolerant seam
  stitch (`stitch_chunk_overlap`) absorb the whisper repeat at window seams.
- **Cooperative cancel + progress**: `PipelineObserver` is consulted before
  every chunk and LLM call; the whisper facade crosses cancel via `cancel_cb`
  (§2) and reports windows via `progress_cb`. The shell polls
  `current_processing_progress()` (process-scoped slot, cleared by a Drop
  guard) — counts and stage labels only, never transcripts.
- **Additive whisper C ABI** (`crates/essencia-whisper-ffi`):
  `essencia_whisper_transcribe_chunked(model_path, wav_path, threads,
  initial_prompt, cancel_cb, progress_cb, user_data) -> *mut c_char`,
  `catch_unwind`-guarded like the legacy symbols. The bridge resolves it
  optionally (`whisper_dlopen.rs`) and falls back to the legacy whole-file
  entry when the facade predates it.
- **Streaming core save** (`crates/essencia-core`): `ingest_audio_blob_file`
  now streams BLAKE3 hashing and a 64 KiB temp-file + rename copy (no
  whole-file read); `CoreHandle::save_meeting_note` runs that ingest
  *before* taking the DB lock, then writes the capture under the lock, so
  a failure leaves no half-saved capture (§5).

## 5. Storage mapping (fixed contract)

A meeting capture stores as an ordinary syncable capture — no new record
type, no migration, no wire-format change:

- `kind = 'voice'` (`Capture::voice`), tagged `meeting` (invariant §3.2).
- `audio_asset` = BLAKE3 content hash of the recording, stored under
  `blob_dir/<hash>`; `audio_duration` = the `format_duration_mm_ss` label.
- `body` = the user's `[MM:SS]` markers verbatim (USER group, `stamp`);
  the transcript travels in `transcript` (AI group, `ai_stamp`) — the two
  never overwrite each other (invariant §3.1).
- `summary` = the assembled Overview / Key decisions / Open items /
  Highlights record (`assemble_meeting_summary`).
- `extracted_tasks` come from the Reduce tasks through
  `dedupe_task_candidates` (owner prefixes such as "Kaiya: ship Phase 1"
  stay verbatim, case-duplicates and meta-tasks dropped) and then
  `tasks_from_candidates` (due-date parser against an explicit clock).
- `ai_status` starts `idle` on save and flips to `completed`/`fallback`
  with the Map-Reduce run.

## 6. What this slice does NOT do

- No recording UI, no "meeting mode" toggle, no marker editor (Slice B).
- No desktop mirror; `docs/DESIGN_SYNC.md` records the gap until Slice C.
- No new model packs, prompts beyond Map/Reduce, or engine changes.
- **Narrow ADR-0017 amendment (Slice B only).** ADR-0017 rule 2 removes
  in-app capture from the For You home. Slice B adds a *secondary*
  in-app Meeting entry point (the recording surface reached from capture
  settings); it does not restore the note field, Capture (Execute)
  button, voice row, or recent-captures list on the home screen, and
  every shortcut/hotkey path stays exactly as before.
- **Battery honesty (Slice B only).** The recording session may hold a
  `PARTIAL_WAKE_LOCK` scoped strictly to the active recording — taken
  when recording starts, released when it stops, never held during
  processing, sync, or idle (PRINCIPLES: no wake locks without an
  explicit user-visible foreground session).

## 7. Phase 1 remainder (Slice B/C)

Slice B: the capture/inspector UI (start/stop meeting capture, marker
chips, progress readout). Slice C: the desktop mirror and the shared
`DESIGN_SYNC.md` parity entry. Both are gated on this slice's pipeline
proving out on-device.

**Deferred to Phase 2 (out of Phase 1 scope):** Flip-to-Record gesture,
mid-recording photos, speaker diarization, and live streaming captions.

## 8. Addendum — mobile fast entry points (2026-12-28)

Four mobile surfaces start or drive a meeting session without opening
the Library pill (no desktop mirror; desktop keeps `M`/`Ctrl+M`):

- **Service-owned actions.** `ACTION_STOP_AND_SAVE` runs the finalized
  draft through the same NonCancellable IO save the sheet uses (cold-open
  core, `saveMeetingNote`, close in `finally`); success deletes the
  draft + sidecar, enqueues auto-processing, and refreshes the widgets.
  A failed save keeps both files for the orphaned-draft banner.
  `ACTION_START_SEEDED` seeds the draft from an existing WAV
  (`StreamingWavWriter.startSeeded`; a missing/short seed falls back to
  a plain start). `EXTRA_HAPTIC` confirms marker taps with one guarded
  click.
- **Quick Settings tile** (`capture/MeetingTileService.kt`): mirrors
  active/paused state; one tap opens the sheet and autostarts only when
  no session runs.
- **Homescreen widget** (`widget/MeetingWidget.kt`, ADR-0097): idle
  start pill; live Signal Red dot + Chronometer + marker count +
  Highlight/Pause/Stop pills while active; every color is a resource.
- **Essential Key `meeting` gesture** (`CaptureAccessibles.ACTION_MEETING`)
  and the long-press `meeting` app shortcut: marker when a session runs,
  else launch with the one-shot `EXTRA_MEETING_AUTOSTART` (consumed once
  in `EssenciaActivity`, so a relaunch never double-starts).

Wake locks stay scoped to the active recording (§6). No new crates,
dependencies, migrations, or wire-format changes.