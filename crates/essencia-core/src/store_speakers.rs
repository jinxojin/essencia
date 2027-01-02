//! Local Voice ID speaker profiles and per-tape attributed segments
//! (migration `0010_tape_speakers.sql`, ADR-0112).
//!
//! `speaker_profiles` stays local in Slice 1 (no `sync_events` wire change).
//! `rename_tape_speaker` re-materializes `captures.transcript` and rebuilds the
//! capture's `0009` FTS5 row inside the same SQLite transaction so search
//! matches the new speaker label immediately.

use rusqlite::{OptionalExtension, params};

use crate::diarization::{
    AttributedSegment, decode_embedding, encode_embedding, format_attributed_transcript,
    l2_normalize, merge_embedding_running_avg, merge_speaker_clusters, rename_speaker_in_segments,
};
use crate::domain::{SyncStamp, SyncedSpeakerProfile};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};
use crate::store::{Database, StoreError};
use crate::sync::{SyncEvent, incoming_wins_self_slot};

/// Stored local voice profile row (`deleted = 0` when returned by list).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SpeakerProfile {
    pub id: String,
    pub display_name: String,
    pub is_self: bool,
    pub embedding_blob: Vec<u8>,
    pub sample_count: u32,
    pub hlc: String,
    pub device_id: String,
    pub deleted: bool,
    pub updated_at: String,
}

impl Database {
    /// Lists active (`deleted = 0`) speaker profiles ordered by `is_self DESC`,
    /// then `display_name COLLATE NOCASE`.
    pub fn list_speaker_profiles(&self) -> Result<Vec<SpeakerProfile>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT id, display_name, is_self, embedding_blob, sample_count,
                    hlc, device_id, deleted, updated_at
             FROM speaker_profiles
             WHERE deleted = 0
             ORDER BY is_self DESC, display_name COLLATE NOCASE",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(SpeakerProfile {
                id: row.get(0)?,
                display_name: row.get(1)?,
                is_self: row.get::<_, i64>(2)? != 0,
                embedding_blob: row.get(3)?,
                sample_count: row.get::<_, u32>(4)?,
                hlc: row.get(5)?,
                device_id: row.get(6)?,
                deleted: row.get::<_, i64>(7)? != 0,
                updated_at: row.get(8)?,
            })
        })?;
        rows.collect::<Result<Vec<_>, _>>()
            .map_err(StoreError::from)
    }

    /// Inserts or updates a speaker profile. When `is_self` is true, clears
    /// `is_self = 0` on any prior self profile in the same transaction.
    pub fn upsert_speaker_profile(
        &mut self,
        id: &str,
        display_name: &str,
        is_self: bool,
        embedding_bytes: &[u8],
        sample_count: u32,
        now: &str,
    ) -> Result<(), StoreError> {
        let id = id.trim();
        let display_name = display_name.trim();
        if id.is_empty() {
            return Err(StoreError::InvalidInput("speaker id is blank".to_owned()));
        }
        if display_name.is_empty() {
            return Err(StoreError::InvalidInput(
                "speaker display name is blank".to_owned(),
            ));
        }
        let tx = self.conn.transaction()?;
        if is_self {
            tx.execute(
                "UPDATE speaker_profiles SET is_self = 0 WHERE is_self = 1 AND id != ?1",
                params![id],
            )?;
        }
        tx.execute(
            "INSERT INTO speaker_profiles
                (id, display_name, is_self, embedding_blob, sample_count, deleted, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, 0, ?6)
             ON CONFLICT(id) DO UPDATE SET
                display_name = excluded.display_name,
                is_self = excluded.is_self,
                embedding_blob = excluded.embedding_blob,
                sample_count = excluded.sample_count,
                deleted = 0,
                updated_at = excluded.updated_at",
            params![
                id,
                display_name,
                i64::from(is_self),
                embedding_bytes,
                sample_count.max(1),
                now,
            ],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// Trims and updates an active speaker profile's display name.
    pub fn rename_speaker_profile(
        &mut self,
        id: &str,
        new_display_name: &str,
        now: &str,
    ) -> Result<bool, StoreError> {
        let trimmed = new_display_name.trim();
        if trimmed.is_empty() {
            return Err(StoreError::InvalidInput(
                "speaker display name is blank".to_owned(),
            ));
        }
        let changed = self.conn.execute(
            "UPDATE speaker_profiles SET display_name = ?1, updated_at = ?2
             WHERE id = ?3 AND deleted = 0",
            params![trimmed, now, id],
        )?;
        Ok(changed > 0)
    }

    /// Soft-deletes a speaker profile and zeroes its voiceprint bytes (`X''`)
    /// immediately.
    pub fn delete_speaker_profile(&mut self, id: &str, now: &str) -> Result<bool, StoreError> {
        let changed = self.conn.execute(
            "UPDATE speaker_profiles
             SET deleted = 1, is_self = 0, embedding_blob = X'', updated_at = ?1
             WHERE id = ?2 AND deleted = 0",
            params![now, id],
        )?;
        Ok(changed > 0)
    }

    /// Atomically replaces all attributed segments for one capture.
    pub fn replace_tape_segments(
        &mut self,
        capture_id: &str,
        segments: &[AttributedSegment],
    ) -> Result<(), StoreError> {
        let tx = self.conn.transaction()?;
        replace_tape_segments_on(&tx, capture_id, segments)?;
        tx.commit()?;
        Ok(())
    }

    /// Lists attributed segments for one capture ordered by `seq ASC`.
    pub fn list_tape_segments(
        &self,
        capture_id: &str,
    ) -> Result<Vec<AttributedSegment>, StoreError> {
        list_tape_segments_on(&self.conn, capture_id)
    }

    /// Renames a speaker cluster on one capture, replaces `tape_segments`,
    /// re-materializes `captures.transcript`, and rebuilds the capture's `0009`
    /// FTS5 row inside one transaction.
    pub fn rename_tape_speaker(
        &mut self,
        capture_id: &str,
        cluster_id: u32,
        new_label: &str,
        profile_id: Option<&str>,
    ) -> Result<String, StoreError> {
        let trimmed = new_label.trim();
        if trimmed.is_empty() {
            return Err(StoreError::InvalidInput(
                "speaker label is blank".to_owned(),
            ));
        }
        let tx = self.conn.transaction()?;
        let mut segments = list_tape_segments_on(&tx, capture_id)?;
        rename_speaker_in_segments(
            &mut segments,
            cluster_id,
            trimmed,
            profile_id.map(str::to_owned),
        );
        replace_tape_segments_on(&tx, capture_id, &segments)?;
        let transcript = format_attributed_transcript(&segments);
        rematerialize_transcript_on(&tx, capture_id, &transcript)?;
        tx.commit()?;
        Ok(transcript)
    }

    /// Merges one speaker cluster on one capture into another: source segments
    /// take the target's cluster id, label, and profile, then `tape_segments`
    /// is replaced, `captures.transcript` re-materialized, and the capture's
    /// `0009` FTS5 row rebuilt inside one transaction. Returns the new
    /// transcript.
    pub fn merge_tape_speakers(
        &mut self,
        capture_id: &str,
        source_cluster_id: u32,
        target_cluster_id: u32,
    ) -> Result<String, StoreError> {
        if source_cluster_id == target_cluster_id {
            return Err(StoreError::InvalidInput(
                "source and target cluster are the same".to_owned(),
            ));
        }
        let tx = self.conn.transaction()?;
        let mut segments = list_tape_segments_on(&tx, capture_id)?;
        let has_source = segments
            .iter()
            .any(|seg| seg.cluster_id == source_cluster_id);
        let has_target = segments
            .iter()
            .any(|seg| seg.cluster_id == target_cluster_id);
        if !has_source {
            return Err(StoreError::InvalidInput(
                "source cluster has no segments on this capture".to_owned(),
            ));
        }
        if !has_target {
            return Err(StoreError::InvalidInput(
                "target cluster has no segments on this capture".to_owned(),
            ));
        }
        merge_speaker_clusters(&mut segments, source_cluster_id, target_cluster_id);
        replace_tape_segments_on(&tx, capture_id, &segments)?;
        let transcript = format_attributed_transcript(&segments);
        rematerialize_transcript_on(&tx, capture_id, &transcript)?;
        tx.commit()?;
        Ok(transcript)
    }

    /// Enrolls one voice sample into a speaker profile. When
    /// `existing_profile_id` names an active profile, the new 256-dim sample
    /// merges into its voiceprint with [`merge_embedding_running_avg`] and the
    /// sample count grows; otherwise a fresh profile is created (id generated
    /// when blank). Returns the profile id.
    pub fn remember_speaker_voice(
        &mut self,
        existing_profile_id: Option<&str>,
        display_name: &str,
        is_self: bool,
        embedding_bytes: &[u8],
        now: &str,
    ) -> Result<String, StoreError> {
        let trimmed = display_name.trim();
        if trimmed.is_empty() {
            return Err(StoreError::InvalidInput(
                "speaker display name is blank".to_owned(),
            ));
        }
        // Validate the incoming sample against the 256-dim contract before
        // any write so a corrupt blob never lands in the profile row. The
        // stored sample is unit-normalized so the next running average stays
        // consistent with the normalized centroid math.
        let sample = decode_embedding(embedding_bytes)
            .map_err(|e| StoreError::InvalidInput(e.to_string()))?;
        let sample = l2_normalize(&sample)
            .ok_or_else(|| StoreError::InvalidInput("embedding is zero".to_owned()))?;
        let id = match existing_profile_id.map(str::trim) {
            Some(id) if !id.is_empty() => id.to_owned(),
            _ => EntityId::new().to_string(),
        };
        let mut sample_count = 1_u32;
        let mut merged: Option<Vec<f32>> = None;
        if existing_profile_id
            .map(str::trim)
            .is_some_and(|s| !s.is_empty())
        {
            let existing = self
                .conn
                .query_row(
                    "SELECT embedding_blob, sample_count FROM speaker_profiles
                     WHERE id = ?1 AND deleted = 0",
                    params![id],
                    |row| Ok((row.get::<_, Vec<u8>>(0)?, row.get::<_, u32>(1)?)),
                )
                .ok()
                .and_then(|(blob, count)| decode_embedding(&blob).ok().map(|vec| (vec, count)));
            if let Some((existing_vec, count)) = existing {
                merged = merge_embedding_running_avg(&existing_vec, count, &sample);
                sample_count = count.saturating_add(1);
            }
        }
        let blob = match merged {
            Some(vec) => {
                encode_embedding(&vec).map_err(|e| StoreError::InvalidInput(e.to_string()))?
            }
            None => {
                encode_embedding(&sample).map_err(|e| StoreError::InvalidInput(e.to_string()))?
            }
        };
        self.upsert_speaker_profile(&id, trimmed, is_self, &blob, sample_count, now)?;
        Ok(id)
    }

    /// Reads one speaker profile row including tombstones (`deleted = 1`).
    pub fn speaker_profile_raw(&self, id: &str) -> Result<Option<SpeakerProfile>, StoreError> {
        self.conn
            .query_row(
                "SELECT id, display_name, is_self, embedding_blob, sample_count,
                        hlc, device_id, deleted, updated_at
                 FROM speaker_profiles
                 WHERE id = ?1",
                params![id],
                |row| {
                    Ok(SpeakerProfile {
                        id: row.get(0)?,
                        display_name: row.get(1)?,
                        is_self: row.get::<_, i64>(2)? != 0,
                        embedding_blob: row.get(3)?,
                        sample_count: row.get::<_, u32>(4)?,
                        hlc: row.get(5)?,
                        device_id: row.get(6)?,
                        deleted: row.get::<_, i64>(7)? != 0,
                        updated_at: row.get(8)?,
                    })
                },
            )
            .optional()
            .map_err(StoreError::from)
    }

    /// Atomically applies a synced speaker profile (or tombstone), resolves
    /// any concurrent `is_self` race deterministically, appends the sync event,
    /// and optionally updates metadata (e.g. `last_hlc`).
    pub fn upsert_speaker_profile_logged(
        &mut self,
        profile: &SyncedSpeakerProfile,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        let id = profile.id.as_str();
        let hlc_str = profile.stamp.hlc.encode();
        let device_str = profile.stamp.device.as_str();

        if profile.stamp.deleted {
            tx.execute(
                "INSERT INTO speaker_profiles
                    (id, display_name, is_self, embedding_blob, sample_count, hlc, device_id, deleted, updated_at)
                 VALUES (?1, ?2, 0, X'', ?3, ?4, ?5, 1, ?6)
                 ON CONFLICT(id) DO UPDATE SET
                    display_name = excluded.display_name,
                    is_self = 0,
                    embedding_blob = X'',
                    sample_count = excluded.sample_count,
                    hlc = excluded.hlc,
                    device_id = excluded.device_id,
                    deleted = 1,
                    updated_at = excluded.updated_at",
                params![
                    id,
                    profile.display_name.trim(),
                    profile.sample_count.max(1),
                    hlc_str,
                    device_str,
                    profile.updated_at,
                ],
            )?;
        } else {
            let embedding_bytes = profile
                .decode_embedding_bytes()
                .map_err(|e| StoreError::InvalidInput(e.to_string()))?;
            let effective_is_self = if profile.is_self {
                let existing = active_self_speaker_stamp_on(&tx)?;
                let existing_ref = existing.as_ref().map(|(s, eid)| (s, eid.as_str()));
                if incoming_wins_self_slot(existing_ref, &profile.stamp, id) {
                    tx.execute(
                        "UPDATE speaker_profiles SET is_self = 0 WHERE is_self = 1 AND id != ?1",
                        params![id],
                    )?;
                    true
                } else {
                    false
                }
            } else {
                false
            };
            tx.execute(
                "INSERT INTO speaker_profiles
                    (id, display_name, is_self, embedding_blob, sample_count, hlc, device_id, deleted, updated_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 0, ?8)
                 ON CONFLICT(id) DO UPDATE SET
                    display_name = excluded.display_name,
                    is_self = excluded.is_self,
                    embedding_blob = excluded.embedding_blob,
                    sample_count = excluded.sample_count,
                    hlc = excluded.hlc,
                    device_id = excluded.device_id,
                    deleted = 0,
                    updated_at = excluded.updated_at",
                params![
                    id,
                    profile.display_name.trim(),
                    i64::from(effective_is_self),
                    embedding_bytes,
                    profile.sample_count.max(1),
                    hlc_str,
                    device_str,
                    profile.updated_at,
                ],
            )?;
        }

        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
    }
}

fn active_self_speaker_stamp_on(
    conn: &rusqlite::Connection,
) -> Result<Option<(SyncStamp, String)>, StoreError> {
    let row = conn
        .query_row(
            "SELECT id, hlc, device_id FROM speaker_profiles
             WHERE deleted = 0 AND is_self = 1 LIMIT 1",
            [],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            },
        )
        .optional()?;
    Ok(row.map(|(id, hlc, device)| {
        let stamp = SyncStamp {
            hlc: if hlc.is_empty() {
                Hlc::ZERO
            } else {
                Hlc::decode(&hlc).unwrap_or(Hlc::ZERO)
            },
            device: if device.is_empty() {
                DeviceId::legacy()
            } else {
                DeviceId::parse(&device).unwrap_or_else(|_| DeviceId::legacy())
            },
            deleted: false,
        };
        (stamp, id)
    }))
}

/// Re-materializes `captures.transcript` and rebuilds the capture's `0009`
/// FTS5 row (shared by rename and merge so search matches immediately).
fn rematerialize_transcript_on(
    tx: &rusqlite::Transaction,
    capture_id: &str,
    transcript: &str,
) -> Result<(), StoreError> {
    tx.execute(
        "UPDATE captures SET transcript = ?1 WHERE capture_id = ?2",
        params![transcript, capture_id],
    )?;
    tx.execute(
        "DELETE FROM captures_fts WHERE capture_id = ?1",
        params![capture_id],
    )?;
    tx.execute(
        "INSERT INTO captures_fts (capture_id, title, summary, body, transcript,
                                   image_caption, tags, links)
         SELECT c.capture_id, c.title, c.summary, c.body,
                COALESCE(c.transcript, ''), COALESCE(c.image_caption, ''),
                (SELECT COALESCE(group_concat(tag, ' '), '')
                   FROM capture_tags WHERE capture_id = c.capture_id),
                (SELECT COALESCE(group_concat(url || ' ' || title || ' ' || domain, ' '), '')
                   FROM capture_links WHERE capture_id = c.capture_id)
         FROM captures c
         WHERE c.capture_id = ?1 AND c.deleted = 0 AND c.deleted_at IS NULL",
        params![capture_id],
    )?;
    Ok(())
}

pub(crate) fn list_tape_segments_on(
    conn: &rusqlite::Connection,
    capture_id: &str,
) -> Result<Vec<AttributedSegment>, StoreError> {
    let mut stmt = conn.prepare(
        "SELECT seq, start_ms, end_ms, cluster_id, speaker_profile_id, speaker_label, text
         FROM tape_segments
         WHERE capture_id = ?1
         ORDER BY seq ASC",
    )?;
    let rows = stmt.query_map(params![capture_id], |row| {
        Ok(AttributedSegment {
            seq: row.get::<_, u32>(0)?,
            start_ms: row.get::<_, i64>(1)? as u64,
            end_ms: row.get::<_, i64>(2)? as u64,
            cluster_id: row.get::<_, i64>(3)? as u32,
            speaker_profile_id: row.get(4)?,
            speaker_label: row.get(5)?,
            text: row.get(6)?,
        })
    })?;
    rows.collect::<Result<Vec<_>, _>>()
        .map_err(StoreError::from)
}

pub(crate) fn replace_tape_segments_fk_safe_on(
    conn: &rusqlite::Connection,
    capture_id: &str,
    segments: &[AttributedSegment],
) -> Result<(), StoreError> {
    conn.execute(
        "DELETE FROM tape_segments WHERE capture_id = ?1",
        params![capture_id],
    )?;
    let mut check_stmt = conn.prepare("SELECT 1 FROM speaker_profiles WHERE id = ?1")?;
    let mut stmt = conn.prepare(
        "INSERT INTO tape_segments
            (capture_id, seq, start_ms, end_ms, cluster_id, speaker_profile_id, speaker_label, text)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
    )?;
    for seg in segments {
        let safe_pid = match seg.speaker_profile_id.as_deref() {
            Some(pid) if check_stmt.exists(params![pid])? => Some(pid),
            _ => None,
        };
        stmt.execute(params![
            capture_id,
            i64::from(seg.seq),
            seg.start_ms as i64,
            seg.end_ms as i64,
            i64::from(seg.cluster_id),
            safe_pid,
            seg.speaker_label,
            seg.text,
        ])?;
    }
    Ok(())
}

fn replace_tape_segments_on(
    conn: &rusqlite::Connection,
    capture_id: &str,
    segments: &[AttributedSegment],
) -> Result<(), StoreError> {
    conn.execute(
        "DELETE FROM tape_segments WHERE capture_id = ?1",
        params![capture_id],
    )?;
    let mut stmt = conn.prepare(
        "INSERT INTO tape_segments
            (capture_id, seq, start_ms, end_ms, cluster_id, speaker_profile_id, speaker_label, text)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
    )?;
    for seg in segments {
        stmt.execute(params![
            capture_id,
            i64::from(seg.seq),
            seg.start_ms as i64,
            seg.end_ms as i64,
            i64::from(seg.cluster_id),
            seg.speaker_profile_id.as_deref(),
            seg.speaker_label,
            seg.text,
        ])?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::{Capture, SyncStamp};
    use crate::hlc::Hlc;
    use crate::ids::DeviceId;

    fn sample_blob(seed: u8) -> Vec<u8> {
        vec![seed; crate::diarization::EMBEDDING_BYTES]
    }

    #[test]
    fn speaker_profile_crud_single_self_and_zeroed_delete() {
        let mut db = Database::open_in_memory().unwrap();
        db.upsert_speaker_profile(
            "p-bob",
            "bob",
            false,
            &sample_blob(2),
            1,
            "2026-12-30T10:00:00",
        )
        .unwrap();
        db.upsert_speaker_profile(
            "p-alice",
            "Alice",
            false,
            &sample_blob(1),
            2,
            "2026-12-30T10:01:00",
        )
        .unwrap();
        db.upsert_speaker_profile(
            "p-me1",
            "Me",
            true,
            &sample_blob(3),
            1,
            "2026-12-30T10:02:00",
        )
        .unwrap();
        db.upsert_speaker_profile(
            "p-me2",
            "You",
            true,
            &sample_blob(4),
            3,
            "2026-12-30T10:03:00",
        )
        .unwrap();

        let listed = db.list_speaker_profiles().unwrap();
        let names: Vec<&str> = listed.iter().map(|p| p.display_name.as_str()).collect();
        assert_eq!(names, vec!["You", "Alice", "bob", "Me"]);
        assert_eq!(listed.iter().filter(|p| p.is_self).count(), 1);
        assert_eq!(listed[0].id, "p-me2");

        assert!(
            db.rename_speaker_profile("p-bob", "  Robert  ", "2026-12-30T10:04:00")
                .unwrap()
        );
        assert!(
            db.rename_speaker_profile("p-bob", "   ", "2026-12-30T10:05:00")
                .is_err()
        );
        let renamed = db.list_speaker_profiles().unwrap();
        assert!(
            renamed
                .iter()
                .any(|p| p.id == "p-bob" && p.display_name == "Robert")
        );

        assert!(
            db.delete_speaker_profile("p-alice", "2026-12-30T10:06:00")
                .unwrap()
        );
        assert!(
            !db.list_speaker_profiles()
                .unwrap()
                .iter()
                .any(|p| p.id == "p-alice")
        );
        let (deleted, blob_len): (i64, i64) = db
            .conn
            .query_row(
                "SELECT deleted, length(embedding_blob) FROM speaker_profiles WHERE id = 'p-alice'",
                [],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .unwrap();
        assert_eq!(deleted, 1);
        assert_eq!(
            blob_len, 0,
            "deleted profile voiceprint bytes must be zeroed"
        );
    }

    #[test]
    fn rename_tape_speaker_rematerializes_transcript_and_updates_fts() {
        let mut db = Database::open_in_memory().unwrap();
        let device = DeviceId::generate();
        let stamp = SyncStamp {
            hlc: Hlc::decode("000000000000100000000001").unwrap(),
            device,
            deleted: false,
        };
        let capture = Capture::note("Weekly sync", "[00:10] marker", stamp);
        db.upsert_capture(&capture).unwrap();
        let cap_id = capture.id.to_string();

        db.upsert_speaker_profile(
            "p-alice",
            "Alice",
            false,
            &sample_blob(9),
            1,
            "2026-12-30T10:00:00",
        )
        .unwrap();

        let segments = vec![
            AttributedSegment {
                seq: 0,
                start_ms: 0,
                end_ms: 5_000,
                cluster_id: 1,
                speaker_profile_id: None,
                speaker_label: "Speaker 1".to_owned(),
                text: "Kickoff notes.".to_owned(),
            },
            AttributedSegment {
                seq: 1,
                start_ms: 6_000,
                end_ms: 9_000,
                cluster_id: 2,
                speaker_profile_id: None,
                speaker_label: "Speaker 2".to_owned(),
                text: "Budget update.".to_owned(),
            },
        ];
        db.replace_tape_segments(&cap_id, &segments).unwrap();
        assert_eq!(db.list_tape_segments(&cap_id).unwrap(), segments);

        let transcript = db
            .rename_tape_speaker(&cap_id, 1, "Alice", Some("p-alice"))
            .unwrap();
        assert_eq!(
            transcript,
            "[00:00] Alice: Kickoff notes.\n[00:06] Speaker 2: Budget update."
        );

        let loaded = db.capture(&capture.id).unwrap().unwrap();
        assert_eq!(loaded.transcript.as_deref(), Some(transcript.as_str()));
        let hits = db.search("Alice", 10).unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].id, capture.id);
    }

    #[test]
    fn merge_tape_speakers_moves_source_into_target_and_updates_transcript() {
        let mut db = Database::open_in_memory().unwrap();
        let device = DeviceId::generate();
        let stamp = SyncStamp {
            hlc: Hlc::decode("000000000000100000000001").unwrap(),
            device,
            deleted: false,
        };
        let capture = Capture::note("Standup", "[00:00] marker", stamp);
        db.upsert_capture(&capture).unwrap();
        let cap_id = capture.id.to_string();
        db.upsert_speaker_profile(
            "p-alice",
            "Alice",
            false,
            &sample_blob(9),
            1,
            "2026-12-30T10:00:00",
        )
        .unwrap();

        let segments = vec![
            AttributedSegment {
                seq: 0,
                start_ms: 0,
                end_ms: 4_000,
                cluster_id: 1,
                speaker_profile_id: None,
                speaker_label: "Speaker 1".to_owned(),
                text: "Kickoff.".to_owned(),
            },
            AttributedSegment {
                seq: 1,
                start_ms: 5_000,
                end_ms: 8_000,
                cluster_id: 2,
                speaker_profile_id: Some("p-alice".to_owned()),
                speaker_label: "Alice".to_owned(),
                text: "Budget update.".to_owned(),
            },
            AttributedSegment {
                seq: 2,
                start_ms: 9_000,
                end_ms: 12_000,
                cluster_id: 1,
                speaker_profile_id: None,
                speaker_label: "Speaker 1".to_owned(),
                text: "Wrap up.".to_owned(),
            },
        ];
        db.replace_tape_segments(&cap_id, &segments).unwrap();

        // Merge cluster 1 into cluster 2: source segments take the target's
        // label/profile; adjacent same-speaker runs collapse into one.
        let transcript = db.merge_tape_speakers(&cap_id, 1, 2).unwrap();
        assert_eq!(
            transcript,
            "[00:00] Alice: Kickoff. Budget update. Wrap up."
        );

        let merged = db.list_tape_segments(&cap_id).unwrap();
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0].cluster_id, 2);
        assert_eq!(merged[0].speaker_label, "Alice");
        assert_eq!(merged[0].speaker_profile_id.as_deref(), Some("p-alice"));

        let loaded = db.capture(&capture.id).unwrap().unwrap();
        assert_eq!(loaded.transcript.as_deref(), Some(transcript.as_str()));

        // Same-cluster and missing-cluster merges are rejected.
        assert!(db.merge_tape_speakers(&cap_id, 2, 2).is_err());
        assert!(db.merge_tape_speakers(&cap_id, 1, 2).is_err());
    }

    #[test]
    fn remember_speaker_voice_creates_then_merges_running_average() {
        let mut db = Database::open_in_memory().unwrap();
        let now = "2026-12-30T10:00:00";

        // First enrollment creates a fresh profile with count 1.
        let first = vec![0.6_f32; crate::diarization::EMBEDDING_DIM];
        let blob = crate::diarization::encode_embedding(&first).unwrap();
        let id = db
            .remember_speaker_voice(None, "My voice", true, &blob, now)
            .unwrap();
        let profiles = db.list_speaker_profiles().unwrap();
        assert_eq!(profiles.len(), 1);
        assert_eq!(profiles[0].id, id);
        assert_eq!(profiles[0].sample_count, 1);
        assert!(profiles[0].is_self);

        // Second enrollment into the same profile merges via running average
        // and grows the count. Asymmetric sample so the mean stays non-zero.
        let mut second = vec![0.6_f32; crate::diarization::EMBEDDING_DIM];
        second[0] = -0.8;
        let blob2 = crate::diarization::encode_embedding(&second).unwrap();
        let id2 = db
            .remember_speaker_voice(Some(&id), "My voice", true, &blob2, now)
            .unwrap();
        assert_eq!(id2, id);
        let profiles = db.list_speaker_profiles().unwrap();
        assert_eq!(profiles[0].sample_count, 2);
        let merged = crate::diarization::decode_embedding(&profiles[0].embedding_blob).unwrap();
        // Running average pulls dimension 0 negative while the rest stay
        // positive — a genuine merge, not a replace.
        assert!(merged[0] < 0.0);
        assert!(merged[1] > 0.0);

        // Invalid embedding bytes are rejected before any write.
        let err = db.remember_speaker_voice(Some(&id), "My voice", true, &[0u8; 4], now);
        assert!(err.is_err());
        assert_eq!(db.list_speaker_profiles().unwrap()[0].sample_count, 2);

        // Blank display name is rejected.
        assert!(
            db.remember_speaker_voice(None, "  ", true, &blob, now)
                .is_err()
        );
    }
}
