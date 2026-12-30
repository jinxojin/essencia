# ADR-0112: Tape Speaker Diarization, Local Voice ID, and Settings > Tape

Status: accepted (2026-12-30) — Slice 1 lands migration
`0010_tape_speakers.sql`, pure `essencia_core::diarization`, CRUD stores
plus UniFFI exports, `TapeKindPreference` (`Default tape type`), and live
`Settings > Tape` (`Default tape type` + `Saved voices`). Slice 2 adds
`sherpa-onnx-2.0.4.aar` on Android (routing matching, alignment, and
formatting through `essencia_core::diarization` over UniFFI), verified
~32 MB optional ONNX model pack, additive timed Whisper segments
(`essencia_whisper_transcribe_chunked_timed`), automatic fail-open Tape
diarization, and live `Speaker separation` controls in `Settings > Tape`.
Voice enrollment and inspector rename/merge UI land in Slice 3.

Related: ADR-0001 (shared core and SQL schema), ADR-0005 (dual-stamp
split), ADR-0109 (expanded `0009` FTS5 search index), ADR-0111 (Tape
Mode), Desktop ADR-0011 (companion ADR), `docs/DESIGN_SYNC.md`.

## 1. Context

Long Tape recordings often contain multiple speakers. Users need
consistent speaker attribution (`You`, `Speaker 2`, or named saved
voices) and the option to skip automatic `TapeKind` classification when
recording a known session format. The schema and pure alignment math must
stay shared across Mobile (`rusqlite`, UniFFI) and Desktop (`sqlx`,
`essencia-core` with `default-features = false`) with zero new
dependencies in Slice 1 and zero `essencia-sync/v1` wire-format changes.

## 2. Decisions

### Runtime & models (for Slice 2)

- **Runtime:** Official `sherpa-onnx` (`2.0.4`, Apache-2.0) — zero
  `ggml` symbol overlap with `llama.cpp` / `whisper.cpp`.
- **Segmentation:** `sherpa-onnx-pyannote-segmentation-3-0.onnx`
  (`5,992,913` bytes, SHA-256
  `220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079`, MIT).
- **Speaker embeddings:** `wespeaker_en_voxceleb_resnet34_LM.onnx`
  (`26,530,589` bytes, SHA-256
  `ce2c5db3fb2c438f1d58de35577c951bc27ea0d41ef74968de4a480a1a59e39b`,
  Apache-2.0, 256-dim float32, ~52 MB RAM, ~0.047 RTF on 1 CPU thread).
- **Optional download total:** ~32.5 MB. Slice 2 integrates
  `sherpa-onnx-2.0.4.aar` on Android (SHA-256 verified at build time;
  zero filename overlap with `libessencia_mobile.so` /
  `libessencia_whisper.so`) and `sherpa-onnx = "2.0.4"` on Desktop.

### Explicit rejection of `CAM++`

`3D-Speaker CAM++` ONNX exports are explicitly rejected because of a
`ceil_mode` segment-pooling bug that causes severe embedding drift across
clip lengths modulo `2.0 s`. `WeSpeaker ResNet34-LM` and `ERes2Net`
remain stable (`0.999–1.000`).

### Voiceprint representation

- L2-normalized 256-dim little-endian `f32` vectors (`1024` bytes) stored
  in encrypted SQLite `speaker_profiles.embedding_blob`.
- Deleting (forgetting) a profile immediately zeroes `embedding_blob`
  (`X''`), clears `is_self = 0`, sets `deleted = 1`, and updates
  `updated_at`. Existing tape transcripts stay intact.

### Materialization & sync compatibility

- Structured speaker turns live in `tape_segments` (FK
  `capture_id -> captures(capture_id) ON DELETE CASCADE`,
  `speaker_profile_id -> speaker_profiles(id) ON DELETE SET NULL`).
- Renaming or merging speakers updates `tape_segments`, re-materializes
  `captures.transcript` (`[MM:SS] Label: text` / `[H:MM:SS] Label: text`),
  and rebuilds the capture's `0009` FTS5 row inside the same transaction.
- Existing `0009` FTS5 search, Prompt v3.3, and `essencia-sync/v1` peer
  sync carry speaker-attributed transcripts on day 1 with zero
  wire-format changes.
- Syncing `speaker_profiles` as a dedicated entity is deferred to a
  post-Slice-3 sync ADR.

### Slice 1 scope & honesty rule

- `Settings > Tape` exposes only real, wired controls in Slice 1:
  - **`Default tape type`** (`Auto`, `Meeting`, `Lecture`, `Interview`,
    `General`): non-`Auto` skips `TAPE_CLASSIFY_PROMPT` and routes
    straight into that kind's Map/Reduce prompts (Prompt v3.3 and
    Guards A–C unchanged).
  - **`Saved voices`**: live view over `speaker_profiles` with Rename
    and confirmation-gated Forget.
- Zero fake/unwired toggles or "Coming soon" buttons are rendered. The
  `Identify speakers` switch, ~32 MB model downloader, and `Enroll your
  voice` recorder land in Slices 2 & 3 when their engines exist.

## 3. Consequences

- **+** Zero new Cargo/Gradle dependencies and zero wire-format changes.
- **+** Pure `essencia_core::diarization` compiles unconditionally with
  `default-features = false` for Desktop reuse.
- **+** Migration `0010_tape_speakers.sql` stays byte-identical across
  both repos.
- **−** Saved voice profiles stay device-local until a post-Slice-3 sync
  ADR defines profile replication.
