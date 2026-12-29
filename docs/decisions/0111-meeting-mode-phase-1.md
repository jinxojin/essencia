# ADR-0111: Meeting Mode — chunked transcription and Map-Reduce meeting notes (Phase 1, Slice A)

Status: accepted (2026-12-28) — Slice A ships the pure pipeline, the
additive whisper C ABI, the FFI wiring, and the streaming core save. No
UI, no recording mode, and no desktop mirror land in this slice; they
are the Phase 1 Slice B/C items listed in §7. Amended by the §8 fast-entry
addendum and the §9 Tape Mode addendum (2026-12-28, mobile-only slices 1
and 3: canonical `tape` tag with `meeting` read-compat, the `TapeKind`
classifier, four Map/Reduce prompt variants on one `key_points` schema,
and pure-timestamp marker emphasis). Sections §1–§8 stay as written; where
§9 narrows or supersedes one of them it says so explicitly.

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

## 9. Addendum — Tape Mode (2026-12-28, mobile-only slices 1 and 3)

Tape Mode renames the user-facing feature from Meeting to **Tape** and
adds one cheap classifier pass before Map-Reduce. Both slices are
mobile-only; the desktop mirror (Slice C) keeps the Meeting name and the
legacy tag until it mirrors this. §1–§8 stay as written; §9.1–§9.3 state
the narrow places where they supersede an earlier rule. No new crates,
dependencies, SQL migrations, or wire-format changes (§3.5 holds).

### 9.1 Canonical `tape` tag with `meeting` read-compat

- `essencia_core::domain::TAPE_TAG = "tape"` is the invariant tag
  (§3.2); `TAPE_TAG_LEGACY = "meeting"` is read-only. `is_tape_tag(tag)`
  is the single case-insensitive matcher both spellings use, re-exported
  from `essencia-inference`.
- `save_meeting_note` stamps `vec![TAPE_TAG]`. The bridge re-asserts the
  invariant only when no tag matches `is_tape_tag`, so a legacy `meeting`
  capture is never re-stamped alongside (§3.2 unchanged in spirit: the
  tag is written at save and never lost, whatever the tag path does).
- `tape_tags` (alias `meeting_tags`) drops the legacy spelling as a
  duplicate, leads with `tape` at index 0, and still tail-trims to the
  normalization cap — never at the invariant tag.
- `meeting_capture_count` counts both spellings through
  `count_captures_with_tags([TAPE_TAG, TAPE_TAG_LEGACY])`: one
  `COUNT(DISTINCT capture_id)` over lowercased tags, trashed and
  tombstoned rows excluded, empty slice counts zero. The Library Tape pill
  badge and the inspector marker rows match both spellings, so an upgraded
  vault keeps its old captures visible.
- **Supersedes §3.2 and §5 wording:** the invariant tag those sections
  spell `meeting` is now the canonical `tape`, and every reader accepts
  both spellings. Routing and filtering still never depend on AI output.

### 9.2 Marker-agnostic `TapeKind` classifier

- One extra call precedes Map: `TAPE_CLASSIFY_PROMPT` +
  `TAPE_CLASSIFY_JSON_SCHEMA` (single `kind` key, enum meeting / lecture /
  interview / general), temperature 0.0, reasoning off,
  `MEETING_CLASSIFY_MAX_TOKENS = 24`, grammar-enforced, no retry ladder.
  `parse_tape_kind` maps the wire label case-insensitively and defaults to
  `TapeKind::General`.
- **Fail-open (§3.3 holds):** any backend, parse, or grammar failure
  degrades to `TapeKind::General`, which is also the enum default. A
  classifier hiccup never sinks a recording run.
- **Marker-agnostic input:** `classifier_transcript_excerpt` strips inline
  `[MM:SS]` / `[H:MM:SS]` stamps (non-timestamp brackets such as
  `[BLANK_AUDIO]` stay), normalizes whitespace, and passes the text whole
  at or below 1800 characters. Above that it sends ~1200 head characters +
  `\n...\n` + ~600 characters taken from the midpoint, each cut clamped to
  a word boundary. User markers therefore never shape the verdict.
- The kind selects the Map/Reduce prompt variant and the summary heading
  (Key decisions / Key concepts / Key answers / Key points); it never
  changes the tag, the transcript field, or the fallback path.
- **Supersedes §6's "no prompts beyond Map/Reduce":** this slice adds the
  classifier prompt plus lecture/interview/general variants of the Map and
  Reduce prompts (the Meeting pair stays as shipped), nothing else.

### 9.3 Four Map/Reduce variants on one `key_points` schema

- `tape_map_prompt(kind)` and `tape_reduce_prompt(kind)` pick the variant;
  the Meeting variant stays byte-identical to `MEETING_MAP_PROMPT` /
  `MEETING_REDUCE_PROMPT`, which remain exported for callers. Lecture,
  interview, and general differ only in the transcript description and the
  `key_points` wording.
- One JSON contract per stage, shared by all four kinds:
  `MEETING_MAP_JSON_SCHEMA` (Map `decisions` → `key_points`) and
  `MEETING_REDUCE_JSON_SCHEMA` (Reduce `key_decisions` → `key_points`).
  `MeetingMapNotes` / `MeetingReduceNotes` accept the legacy spellings
  through serde aliases, so a pre-slice reply still parses.
- `json_schema_for_system_prompt` maps every variant to its stage schema,
  so grammar enforcement covers all four kinds.

### 9.4 Pure timestamp marker emphasis (zero summary duplication)

- The user's `[MM:SS]` body markers stay verbatim in `body` (§3.1) and now
  travel to the model only as a per-chunk emphasis header:
  `format_chunk_with_markers` prefixes `Marked moments: [00:41], [01:15]`
  to the chunk it belongs to.
- `user_marker_timestamps_ms` parses the bracketed stamps (unparseable
  markers drop out) and `markers_for_chunks` assigns each moment to the
  last chunk starting within `MARKER_CHUNK_TOLERANCE_MS` (15 s) of it; a
  single chunk, no stamps, or no markers puts everything in chunk 0.
- A single-chunk run hands its marked chunk straight to Reduce; a
  multi-chunk Reduce sees only the merged notes, so raw markers never
  re-enter its input.
- **Supersedes §5's marker-first Highlights:** Highlights are
  `dedupe_highlights` prose with no raw `[MM:SS]` prepended, the summary
  body no longer leads with markers, and the Reduce prompt body drops its
  "User markers:" block. Marker emphasis is the per-chunk header plus the
  prompt rule that weights marked moments and never copies a raw stamp
  into any field — the same moment appears once, not in body, summary, and
  Highlights at once. A transcript-backed title uses the first spoken
  sentence, never a bare marker line.

### 9.5 Upgrade-safe retained Android IDs

Only user-facing copy changes; every persisted and cross-process
identifier keeps its Phase 1 name, so an installed app's pending intents,
widget/shortcut/tile registrations, saved captures, and draft paths all
survive the upgrade untouched:

- `MeetingRecorderService` and its `dev.essencia.mobile.capture.MEETING_*`
  actions/extras (`ACTION_START_SEEDED`, `ACTION_STOP_AND_SAVE`,
  `ACTION_EDIT_MARKER`, `EXTRA_MEETING_AUTOSTART`, `EXTRA_HAPTIC`), the
  notification channel id, and `MODE_MEETING`.
- `MeetingWidget`, `MeetingTileService`, `MeetingRecorderSheet`,
  `MeetingMarkers`, `MeetingRecorderController`, `isMeetingNote`,
  `meetingNoteCount`, `meeting_capture_count`, `save_meeting_note`, and
  the `Meeting*` test classes.
- `MEETING_MARKER_LABEL` is now `""`: fast entries (Essential Key, widget)
  drop pure timestamp markers and the sheet's inline relabel editor is
  gone — a marker's moment is its whole record. The relabel action stays
  wired so an older caller still works.

Copy surfaces read **Tape**: the Library pill and its empty state, the
floating Record/Open button, the composer **Tape Mode** pill, the widget
title, shortcut and tile labels, the notification title, the saved title
("Tape note"), the orphaned-draft banner ("Unsaved tape" / "N unsaved
tapes"), and the Essential Key action label ("Start tape").