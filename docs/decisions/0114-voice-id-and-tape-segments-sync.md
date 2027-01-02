# ADR-0114: Voice ID and Tape Segments Bidirectional Sync

- **Status:** Accepted (2027-01-02)
- **Related:** ADR-0005 (capture AI dual-stamp split), ADR-0112 (tape speaker diarization & Voice ID), Desktop ADR-0014, `docs/SYNC_PROTOCOL.md`, `docs/DESIGN_SYNC.md`.

## 1. Context

ADR-0112 stored `speaker_profiles` and `tape_segments` in `0010_tape_speakers.sql` as device-local rows. Only the flattened `captures.transcript` text synced between devices. When a user enrolled their voice, renamed a speaker, merged clusters, or re-transcribed a tape on one device, the other device lost the structured speaker identity and segment timestamps.

We need bidirectional sync for both `speaker_profiles` and `tape_segments` without adding a new SQLite migration, changing the `0008_sync_columns.sql` `CHECK` constraint, or breaking older peers that omit `tape_segments`.

## 2. Decisions

### Zero-migration `sync_events` log encoding

- `EntityKind::SpeakerProfile` uses the existing `sync_events` table without altering `0008_sync_columns.sql`.
- Shared helpers `encode_log_kind_and_id` and `decode_log_kind_and_id` map `EntityKind::SpeakerProfile` with id `<id>` to `("collection", "speaker_profile:<id>")` in `sync_events` (using `SPEAKER_PROFILE_LOG_PREFIX`).
- Because the `CHECK` constraint on `entity_kind` stays untouched, existing databases upgrade with zero schema changes.

### `Capture.tape_segments` in the AI dual-stamp group

- `Capture` adds `tape_segments: Option<Vec<AttributedSegment>>` with `#[serde(default, skip_serializing_if = "Option::is_none")]`.
- The field rides in the AI dual-stamp field group (`ai_hlc` / `ai_device`, ADR-0005).
- `None` means legacy or omitted: applying a capture with `tape_segments: None` preserves existing local `tape_segments` rows.
- `Some(vec![])` means an explicit clear: re-transcribing without diarization emits `Some(vec![])` to remove stale turns on every peer.
- Pre-transaction validation enforces `MAX_TAPE_SEGMENTS` and `MAX_SPEAKER_LABEL_CHARS` via `validate_tape_segments`.

### Convergent `is_self` winner rule

- Only one active `speaker_profiles` row can hold the `is_self` slot on each device.
- When two devices enroll different self profiles offline, `incoming_wins_self_slot` compares `(hlc, device_id, id)` in ascending order.
- Both peers converge on the same active `is_self` row regardless of delivery order.

### Tombstone voiceprint zeroing

- Deleting a `SpeakerProfile` clears `embedding_b64 = ""` and `is_self = false` before sealing the tombstone payload.
- On receipt of a deleted `SpeakerProfile`, the receiver forces `embedding_blob = X''` and `is_self = 0` so deleted biometric data never remains in storage.

### FK-safe out-of-order segment apply

- A `Capture` upsert can arrive before the referenced `speaker_profiles` row.
- `replace_tape_segments_fk_safe_on` checks whether each segment's `speaker_profile_id` exists locally. If it does not exist yet, `speaker_profile_id` falls back to `NULL` while preserving `speaker_label`, `cluster_id`, `start_ms`, `end_ms`, and `text`.

### Model-space caveat

- Synced 256-dim voiceprint embeddings assume a matching embedding space on both devices.
- The built-in WeSpeaker ResNet34-LM model matches across Mobile and Desktop.
- Custom ONNX embedding models produce incompatible vectors; keep custom embedding models device-local unless both devices run the same model.

## 3. Consequences

- **+** `speaker_profiles` and `tape_segments` sync bidirectionally between Mobile and Desktop with zero SQLite migrations.
- **+** Existing `sync_events` logs and older capture payloads stay compatible (`None` preserves local turns).
- **+** Deleted profiles zero their biometric embeddings before sealing and on apply.
- **−** Out-of-order captures temporarily lose the FK link to a missing profile until the profile arrives and re-links on the next write or match.
- **−** Custom ONNX embedding models require manual parity across devices to match embeddings.
