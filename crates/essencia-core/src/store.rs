//! SQLite storage for one Essencia workspace.
//!
//! The schema is the desktop schema (`essencia-desktop/migrations/0001..0007`)
//! applied verbatim, plus `0008_sync_columns.sql` (HLC tombstone triple +
//! `sync_events` log) and `0009_local_search_index.sql` (ADR-0109 Phase 1:
//! expanded `captures_fts` + local-only `capture_embeddings`, zero synced
//! column or wire-format changes). Using the same .sql files on both sides
//! keeps `essencia-core` honest: a schema change is a shared migration, not
//! a mobile-only dialect.
//!
//! `rusqlite` (bundled SQLite) is used here rather than the desktop's `sqlx`
//! so Android gets a synchronous, runtime-free storage layer that works
//! identically in unit tests and on-device. See `docs/decisions/0001`.

use std::collections::HashSet;

use rusqlite::{Connection, OptionalExtension, params};

use crate::crypto::SealedEnvelope;
use crate::domain::{
    AiStamp, Capture, CaptureKind, CaptureLink, Collection, CollectionKind, SpaceEvent, SyncPrefs,
    SyncStamp, Task, TaskStatus, normalize_tags,
};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};
use crate::search_hybrid::{embedding_content_hash, embedding_source_text};
use crate::sync::{EntityKind, Op, SyncEvent};

/// Meta key + cap for the remembered failed-sync-event list.
const SYNC_FAILURES_META_KEY: &str = "sync.failed_events";
const SYNC_FAILURES_CAP: usize = 20;

/// Migrations applied in order; `PRAGMA user_version` tracks progress.
const MIGRATIONS: &[(i64, &str)] = &[
    (1, include_str!("../migrations/0001_initial.sql")),
    (2, include_str!("../migrations/0002_timestamps.sql")),
    (
        3,
        include_str!("../migrations/0003_capture_media_and_ai.sql"),
    ),
    (4, include_str!("../migrations/0004_capture_tags.sql")),
    (
        5,
        include_str!("../migrations/0005_drop_seeded_demo_events.sql"),
    ),
    (6, include_str!("../migrations/0006_capture_trash.sql")),
    (
        7,
        include_str!("../migrations/0007_drop_seeded_smart_collections.sql"),
    ),
    (8, include_str!("../migrations/0008_sync_columns.sql")),
    (9, include_str!("../migrations/0009_local_search_index.sql")),
    (10, include_str!("../migrations/0010_tape_speakers.sql")),
];

/// A paired peer device (public addressing only — never key material).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PairedDevice {
    /// 16-hex device id.
    pub device_id: String,
    /// Human label from pairing.
    pub label: String,
    /// iroh `EndpointId` string, when the peer dials directly.
    pub node_id: Option<String>,
    /// Self-hosted node base URL, when configured.
    pub server_url: Option<String>,
}

/// An open workspace database.
pub struct Database {
    // Crate-internal: `store_embeddings` (ADR-0109 Phase 2) issues its own
    // statements over the same connection; still private outside the crate.
    pub(crate) conn: Connection,
}

impl Database {
    /// Opens (and migrates) a database file.
    pub fn open(path: impl AsRef<std::path::Path>) -> Result<Self, StoreError> {
        let conn = Connection::open(path)?;
        Self::from_connection(conn)
    }

    /// Opens an ephemeral in-memory database (tests, previews).
    pub fn open_in_memory() -> Result<Self, StoreError> {
        let conn = Connection::open_in_memory()?;
        Self::from_connection(conn)
    }

    fn from_connection(conn: Connection) -> Result<Self, StoreError> {
        // Wait out a peer connection's write lock (sync service, Local
        // API) instead of failing the open with SQLITE_BUSY. Set first
        // so the WAL switch below benefits from it too.
        conn.pragma_update(None, "busy_timeout", 5000)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        let mut db = Self { conn };
        db.migrate()?;
        Ok(db)
    }

    fn migrate(&mut self) -> Result<(), StoreError> {
        let mut current: i64 = self
            .conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))?;
        // Desktop databases track migrations in SQLx's `_sqlx_migrations`
        // table instead of `user_version` (HANDOFF D4). Treat its max
        // version as a floor so a desktop-created DB is not re-migrated
        // from scratch. This is read-only recognition: each engine still
        // owns writes to its own databases.
        let sqlx_current: i64 = self
            .conn
            .query_row(
                "SELECT COALESCE(MAX(version), 0) FROM _sqlx_migrations",
                [],
                |row| row.get(0),
            )
            .unwrap_or(0);
        if sqlx_current > current {
            current = sqlx_current;
        }
        // Downgrade guard: a database written by a newer Essencia may
        // carry schema this build cannot read. Refuse to open it
        // rather than silently running against an unknown layout
        // (and never stamp `user_version` backwards over it).
        let supported = MIGRATIONS.last().map_or(0, |(version, _)| *version);
        if current > supported {
            return Err(StoreError::UnsupportedSchemaVersion {
                found: current,
                supported,
            });
        }
        // Pre-release legacy: databases created before the renumbering carry
        // `user_version = 5` meaning "sync applied" (the sync migration was
        // 0005 then). If the sync tables exist at v5, 0006/0007 still apply
        // but 0008 must be skipped (its columns already exist).
        let legacy_sync = current == 5
            && self
                .conn
                .query_row(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'sync_events'",
                    [],
                    |row| row.get::<_, i64>(0),
                )
                .unwrap_or(0)
                > 0;
        if legacy_sync {
            // Legacy v5-sync DBs skip 0008 below, but the dual-stamp
            // columns (ADR-0005) postdate them — add any that are
            // missing. Each column is checked on its own: a crash (or
            // the old all-or-nothing batch keyed on `captures.ai_hlc`)
            // may have left a partially-applied set behind, and keying
            // on one column would skip the rest forever. The needed
            // ALTERs commit in one transaction, so an interrupted
            // fix-up leaves the database exactly as it was found.
            // (`sync_events` spells the AI device column `ai_device`;
            // only `captures` uses `ai_origin_device` — see 0008.)
            const LEGACY_SYNC_COLUMNS: &[(&str, &str)] = &[
                ("captures", "ai_hlc"),
                ("captures", "ai_origin_device"),
                ("captures", "audio_asset"),
                ("sync_events", "ai_hlc"),
                ("sync_events", "ai_device"),
            ];
            let mut missing: Vec<(&str, &str)> = Vec::new();
            for (table, column) in LEGACY_SYNC_COLUMNS {
                let present: i64 = self.conn.query_row(
                    "SELECT COUNT(*) FROM pragma_table_info(?1) WHERE name = ?2",
                    params![table, column],
                    |row| row.get(0),
                )?;
                if present == 0 {
                    missing.push((table, column));
                }
            }
            if !missing.is_empty() {
                let tx = self.conn.transaction()?;
                for (table, column) in missing {
                    // Table/column are compile-time constants above,
                    // never user input.
                    tx.execute_batch(&format!("ALTER TABLE {table} ADD COLUMN {column} TEXT"))?;
                }
                tx.commit()?;
            }
        }
        for (version, sql) in MIGRATIONS {
            if *version <= current || (legacy_sync && *version == 8) {
                continue;
            }
            Self::apply_migration(&mut self.conn, *version, sql)?;
            current = *version;
        }
        Ok(())
    }

    /// Applies one migration batch and its `user_version` stamp in a
    /// single transaction. A failure (or a process kill) mid-batch
    /// rolls both back, so the next open retries the same migration
    /// from a clean slate instead of meeting a half-applied schema
    /// stamped as complete — or a complete schema stamped as pending,
    /// which would re-run non-idempotent ALTERs and wedge the vault.
    fn apply_migration(conn: &mut Connection, version: i64, sql: &str) -> Result<(), StoreError> {
        let tx = conn.transaction()?;
        tx.execute_batch(sql)?;
        tx.pragma_update(None, "user_version", version)?;
        tx.commit()?;
        Ok(())
    }

    /// The applied schema version (highest migration).
    pub fn schema_version(&self) -> Result<i64, StoreError> {
        Ok(self
            .conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))?)
    }

    /// Inserts or replaces a capture, then rewrites its tags.
    pub fn upsert_capture(&mut self, capture: &Capture) -> Result<(), StoreError> {
        let tx = self.conn.transaction()?;
        Self::upsert_capture_on(&tx, capture)?;
        tx.commit()?;
        Ok(())
    }

    fn upsert_capture_on(conn: &Connection, capture: &Capture) -> Result<(), StoreError> {
        conn.execute(
            "INSERT INTO captures (
                capture_id, source_id, kind, title, summary, body, audio_duration,
                image_caption, image_asset, created_label, created_at, audio_path,
                transcript, ai_status, ai_discarded_image, hlc, origin_device, deleted,
                deleted_at, ai_hlc, ai_origin_device, audio_asset
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, '', ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?20, ?21)
             ON CONFLICT(capture_id) DO UPDATE SET
                source_id = excluded.source_id,
                kind = excluded.kind,
                title = excluded.title,
                summary = excluded.summary,
                body = excluded.body,
                audio_duration = excluded.audio_duration,
                image_caption = excluded.image_caption,
                image_asset = excluded.image_asset,
                created_at = excluded.created_at,
                audio_path = excluded.audio_path,
                transcript = excluded.transcript,
                ai_status = excluded.ai_status,
                ai_discarded_image = excluded.ai_discarded_image,
                hlc = excluded.hlc,
                origin_device = excluded.origin_device,
                deleted = excluded.deleted,
                deleted_at = excluded.deleted_at,
                ai_hlc = excluded.ai_hlc,
                ai_origin_device = excluded.ai_origin_device,
                audio_asset = excluded.audio_asset",
            params![
                capture.id.to_string(),
                capture.source_id,
                capture.kind.as_str(),
                capture.title,
                capture.summary,
                capture.body,
                capture.audio_duration,
                capture.image_caption,
                capture.image_asset,
                capture.created_at,
                capture.audio_path,
                capture.transcript,
                capture.ai_status,
                capture.ai_discarded_image as i64,
                capture.stamp.hlc.encode(),
                capture.stamp.device.as_str(),
                capture.stamp.deleted as i64,
                capture.trashed_at,
                capture.ai_stamp.hlc.encode(),
                capture.ai_stamp.device.as_str(),
                capture.audio_asset,
            ],
        )?;
        let capture_id = capture.id.to_string();
        conn.execute(
            "DELETE FROM capture_tags WHERE capture_id = ?1",
            params![capture_id],
        )?;
        for tag in normalize_tags(capture.tags.iter()) {
            conn.execute(
                "INSERT OR IGNORE INTO capture_tags (capture_id, tag) VALUES (?1, ?2)",
                params![capture_id, tag],
            )?;
        }
        conn.execute(
            "DELETE FROM capture_links WHERE capture_id = ?1",
            params![capture_id],
        )?;
        for (position, link) in capture.links.iter().enumerate() {
            conn.execute(
                "INSERT OR IGNORE INTO capture_links (capture_id, url, title, domain, position)
                 VALUES (?1, ?2, ?3, ?4, ?5)",
                params![
                    capture_id,
                    link.url,
                    link.title,
                    link.domain,
                    position as i64
                ],
            )?;
        }
        // ADR-0109 Phase 1: the expanded FTS5 row mirrors the final
        // tags/links state, rebuilt inside this same transaction.
        Self::rebuild_fts_row_on(conn, capture)?;
        // T27: a stored embedding is only valid for the exact canonical
        // text it was computed from. Invalidate it in this same
        // transaction (callers always pass the transaction connection),
        // so an edit can never leave a stale vector visible to
        // `embedding_candidates` until the lazy re-embed queue runs.
        // Blank text is never embeddable, so its row goes entirely; a
        // hash-matching row (unchanged text) is kept.
        let embedding_text = embedding_source_text(capture);
        if embedding_text.trim().is_empty() {
            conn.execute(
                "DELETE FROM capture_embeddings WHERE capture_id = ?1",
                params![capture_id],
            )?;
        } else {
            conn.execute(
                "DELETE FROM capture_embeddings
                 WHERE capture_id = ?1 AND content_hash != ?2",
                params![capture_id, embedding_content_hash(&embedding_text)],
            )?;
        }
        conn.execute(
            "DELETE FROM collection_captures WHERE capture_id = ?1",
            params![capture_id],
        )?;
        for collection_id in &capture.collection_ids {
            conn.execute(
                "INSERT OR IGNORE INTO collection_captures (collection_id, capture_id)
                 VALUES (?1, ?2)",
                params![collection_id.to_string(), capture_id],
            )?;
        }
        if !capture.stamp.deleted
            && let Some(ref segs) = capture.tape_segments
        {
            crate::store_speakers::replace_tape_segments_fk_safe_on(conn, &capture_id, segs)?;
        }
        Ok(())
    }

    /// Rebuilds one capture's expanded FTS5 row inside the caller's
    /// transaction (ADR-0109 Phase 1; migration `0009` dropped the old
    /// six-trigger set). Called by [`Self::upsert_capture_on`] after
    /// `capture_tags` and `capture_links` are rewritten, so the indexed
    /// row always mirrors the final state. Tombstoned (`stamp.deleted`)
    /// and trashed (`trashed_at`) captures get their row removed —
    /// matching the `captures.deleted`/`captures.deleted_at` search
    /// filters — and a restore/edit re-inserts it.
    fn rebuild_fts_row_on(conn: &Connection, capture: &Capture) -> Result<(), StoreError> {
        let capture_id = capture.id.to_string();
        conn.execute(
            "DELETE FROM captures_fts WHERE capture_id = ?1",
            params![capture_id],
        )?;
        if capture.stamp.deleted || capture.trashed_at.is_some() {
            return Ok(());
        }
        let tags = normalize_tags(capture.tags.iter()).join(" ");
        let links = capture
            .links
            .iter()
            .map(|link| format!("{} {} {}", link.url, link.title, link.domain))
            .collect::<Vec<_>>()
            .join(" ");
        conn.execute(
            "INSERT INTO captures_fts (capture_id, title, summary, body, transcript,
                                        image_caption, tags, links)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
            params![
                capture_id,
                capture.title,
                capture.summary,
                capture.body,
                capture.transcript.as_deref().unwrap_or(""),
                capture.image_caption.as_deref().unwrap_or(""),
                tags,
                links,
            ],
        )?;
        Ok(())
    }

    /// Loads one capture (including tags), or `None` when absent/deleted.
    pub fn capture(&self, id: &EntityId) -> Result<Option<Capture>, StoreError> {
        Ok(self
            .capture_raw(id)?
            .filter(|capture| !capture.stamp.deleted))
    }

    /// One capture including tombstones (engine merge decisions need the
    /// stored row even when deleted; UI reads should use [`Self::capture`]).
    pub fn capture_raw(&self, id: &EntityId) -> Result<Option<Capture>, StoreError> {
        let capture = self
            .conn
            .query_row(
                "SELECT capture_id, source_id, kind, title, summary, body, audio_duration,
                        image_caption, image_asset, created_at, audio_path, transcript,
                        ai_status, ai_discarded_image, hlc, origin_device, deleted,
                        deleted_at, ai_hlc, ai_origin_device, audio_asset
                 FROM captures WHERE capture_id = ?1",
                params![id.to_string()],
                row_to_capture,
            )
            .optional()?;
        match capture {
            Some(mut capture) => {
                self.hydrate(&mut capture)?;
                Ok(Some(capture))
            }
            None => Ok(None),
        }
    }

    /// Live captures that carry a local `audio_path` but no synced
    /// `audio_asset` yet (voice backfill sources, oldest first).
    pub fn captures_needing_audio_backfill(&self) -> Result<Vec<Capture>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT capture_id, source_id, kind, title, summary, body, audio_duration,
                    image_caption, image_asset, created_at, audio_path, transcript,
                    ai_status, ai_discarded_image, hlc, origin_device, deleted,
                    deleted_at, ai_hlc, ai_origin_device, audio_asset
             FROM captures
             WHERE deleted = 0 AND audio_path IS NOT NULL AND audio_asset IS NULL
             ORDER BY rowid ASC",
        )?;
        let rows = stmt.query_map([], row_to_capture)?;
        let mut captures = rows.collect::<Result<Vec<_>, _>>()?;
        for capture in &mut captures {
            self.hydrate(capture)?;
        }
        Ok(captures)
    }

    fn count_captures_with_asset(
        &self,
        column: AssetColumn,
        hash: &str,
    ) -> Result<usize, StoreError> {
        let sql = match column {
            AssetColumn::Audio => {
                "SELECT COUNT(*) FROM captures WHERE audio_asset = ?1 AND deleted = 0"
            }
            AssetColumn::Image => {
                "SELECT COUNT(*) FROM captures WHERE image_asset = ?1 AND deleted = 0"
            }
        };
        let count: i64 = self.conn.query_row(sql, params![hash], |row| row.get(0))?;
        Ok(count.max(0) as usize)
    }

    /// Number of live captures referencing `hash` as their audio blob
    /// (blob replacement deletes the old file only at zero).
    pub fn captures_with_audio_asset(&self, hash: &str) -> Result<usize, StoreError> {
        self.count_captures_with_asset(AssetColumn::Audio, hash)
    }

    /// Number of live captures referencing `hash` as their image blob
    /// (ADR-0049: blob replacement deletes the old file only at zero).
    pub fn captures_with_image_asset(&self, hash: &str) -> Result<usize, StoreError> {
        self.count_captures_with_asset(AssetColumn::Image, hash)
    }

    /// Fills tags, links, and manual collection memberships from their
    /// tables (row mappers leave them empty for `query_map` efficiency).
    pub(crate) fn hydrate(&self, capture: &mut Capture) -> Result<(), StoreError> {
        capture.tags = self.tags(&capture.id)?;
        capture.links = self.links(&capture.id)?;
        capture.collection_ids = self.collection_ids(&capture.id)?;
        let segs =
            crate::store_speakers::list_tape_segments_on(&self.conn, &capture.id.to_string())?;
        capture.tape_segments = if segs.is_empty() { None } else { Some(segs) };
        Ok(())
    }

    /// Extracted links for one capture, in stored order.
    pub fn links(&self, capture_id: &EntityId) -> Result<Vec<CaptureLink>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT url, title, domain FROM capture_links WHERE capture_id = ?1 ORDER BY position",
        )?;
        let rows = stmt.query_map(params![capture_id.to_string()], |row| {
            Ok(CaptureLink {
                url: row.get(0)?,
                title: row.get(1)?,
                domain: row.get(2)?,
            })
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// Manual collection memberships for one capture.
    pub fn collection_ids(&self, capture_id: &EntityId) -> Result<Vec<EntityId>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT collection_id FROM collection_captures WHERE capture_id = ?1 ORDER BY collection_id",
        )?;
        let rows = stmt.query_map(params![capture_id.to_string()], |row| {
            row.get::<_, String>(0)
        })?;
        let mut ids = Vec::new();
        for row in rows {
            let raw = row?;
            ids.push(EntityId::parse(raw).map_err(|_| StoreError::Corrupt("collection_id"))?);
        }
        Ok(ids)
    }

    /// Full-text search over captures (FTS5 + BM25), newest first on ties.
    /// Strict AND semantics: every query token must match (the Search
    /// tab's contract — Ask Vault relaxation lives in
    /// [`Self::search_captures_for_ask`], never here).
    pub fn search(&self, query: &str, limit: usize) -> Result<Vec<Capture>, StoreError> {
        let Some(fts) = fts_query(query) else {
            return Ok(Vec::new());
        };
        self.search_fts(&fts, limit)
    }

    /// Ask Vault capture retrieval (T28): strict AND first (exactly
    /// [`Self::search`]); only when that underfills `limit` does the
    /// relaxed leg run — stopwords stripped, remaining alphanumeric
    /// terms OR-joined as prefix terms ranked by FTS5 BM25 — filling
    /// the remaining slots deduplicated by capture id. A natural
    /// question ("What did I decide about the dentist appointment?")
    /// therefore still retrieves the capture that only mentions the
    /// dentist, while strict hits always rank ahead of relaxed ones.
    pub fn search_captures_for_ask(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<Capture>, StoreError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let mut results = self.search(query, limit)?;
        if results.len() < limit {
            for capture in self.relaxed_ask_captures(query, limit)? {
                if results.len() >= limit {
                    break;
                }
                if !results.iter().any(|hit| hit.id == capture.id) {
                    results.push(capture);
                }
            }
        }
        Ok(results)
    }

    /// The relaxed Ask leg on its own (T28), shared with the hybrid
    /// Ask pairing in `store_embeddings`: stopword-stripped terms,
    /// OR-joined, BM25-ranked. No usable terms → no results.
    pub(crate) fn relaxed_ask_captures(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<Capture>, StoreError> {
        let Some(fts) = ask_relaxed_fts_query(query) else {
            return Ok(Vec::new());
        };
        self.search_fts(&fts, limit)
    }

    /// One FTS5 MATCH over active captures (BM25, newest first on
    /// ties) for an already-built safe query string.
    fn search_fts(&self, fts: &str, limit: usize) -> Result<Vec<Capture>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT c.capture_id, c.source_id, c.kind, c.title, c.summary, c.body,
                    c.audio_duration, c.image_caption, c.image_asset, c.created_at,
                    c.audio_path, c.transcript, c.ai_status, c.ai_discarded_image,
                    c.hlc, c.origin_device, c.deleted, c.deleted_at, c.ai_hlc,
                    c.ai_origin_device, c.audio_asset
             FROM captures_fts f
             JOIN captures c ON c.capture_id = f.capture_id
             WHERE captures_fts MATCH ?1 AND c.deleted = 0 AND c.deleted_at IS NULL
             ORDER BY bm25(captures_fts), c.created_at DESC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![fts, limit as i64], row_to_capture)?;
        let mut captures = rows.collect::<Result<Vec<_>, _>>()?;
        for capture in &mut captures {
            self.hydrate(capture)?;
        }
        Ok(captures)
    }

    /// Most recently written active captures, newest first. Trashed
    /// captures (`deleted_at` set, desktop semantics) are hidden here too,
    /// matching desktop list/search behavior.
    pub fn list_captures(&self, limit: usize) -> Result<Vec<Capture>, StoreError> {
        self.list_captures_page(limit, None)
    }

    /// One page of active captures, newest first, continuing after
    /// `before` (the last capture of the previous page) when given.
    /// The cursor is the previous page's last capture id: its rowid is
    /// resolved inside the query, so pages are stable under concurrent
    /// inserts at the head (new captures never shift later pages) —
    /// the property a fixed `LIMIT` slice cannot offer. An unknown
    /// cursor (deleted between fetches) yields an empty page; callers
    /// refresh from the first page in that case. Internal rowids are
    /// never exposed, keeping the ordering authority question local:
    /// this is display paging only, never a merge decision.
    pub fn list_captures_page(
        &self,
        limit: usize,
        before: Option<&EntityId>,
    ) -> Result<Vec<Capture>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT capture_id, source_id, kind, title, summary, body, audio_duration,
                    image_caption, image_asset, created_at, audio_path, transcript,
                    ai_status, ai_discarded_image, hlc, origin_device, deleted,
                    deleted_at, ai_hlc, ai_origin_device, audio_asset
             FROM captures
             WHERE deleted = 0 AND deleted_at IS NULL
               AND (?2 IS NULL
                    OR rowid < (SELECT rowid FROM captures WHERE capture_id = ?2))
             ORDER BY rowid DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(
            params![limit as i64, before.map(|id| id.to_string())],
            row_to_capture,
        )?;
        let mut captures = rows.collect::<Result<Vec<_>, _>>()?;
        for capture in &mut captures {
            self.hydrate(capture)?;
        }
        Ok(captures)
    }

    /// Active-capture counts grouped by kind (Library filter pills
    /// show workspace totals, not loaded-page totals). Trashed and
    /// tombstoned captures are excluded, matching `list_captures`.
    pub fn capture_kind_counts(&self) -> Result<Vec<(String, u32)>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT kind, COUNT(*) FROM captures
             WHERE deleted = 0 AND deleted_at IS NULL GROUP BY kind ORDER BY kind",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)? as u32))
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// Active captures carrying [tag], case-insensitive (the Library
    /// Meeting filter pill count, ADR-0111 §3 invariant tag: a
    /// workspace-wide count that never depends on loaded pages).
    /// Trashed and tombstoned captures are excluded, matching
    /// `capture_kind_counts`.
    pub fn count_captures_with_tag(&self, tag: &str) -> Result<u32, StoreError> {
        // SQLite's LOWER() is ASCII-only; compare in Rust so Unicode
        // spellings (e.g. Cyrillic) match case-insensitively.
        let wanted = tag.to_lowercase();
        let mut stmt = self.conn.prepare(
            "SELECT ct.capture_id, ct.tag FROM capture_tags ct
             JOIN captures c ON c.capture_id = ct.capture_id
             WHERE c.deleted = 0 AND c.deleted_at IS NULL",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        let mut captures = HashSet::new();
        for row in rows {
            let (capture_id, stored_tag) = row?;
            if stored_tag.to_lowercase() == wanted {
                captures.insert(capture_id);
            }
        }
        Ok(captures.len() as u32)
    }

    /// Active captures carrying any of [tags], case-insensitive, counted
    /// once per capture (a capture carrying both tape spellings still
    /// counts once). Trashed and tombstoned captures are excluded,
    /// matching `count_captures_with_tag`. An empty slice counts zero.
    pub fn count_captures_with_tags(&self, tags: &[&str]) -> Result<u32, StoreError> {
        if tags.is_empty() {
            return Ok(0);
        }
        let wanted: HashSet<String> = tags.iter().map(|tag| tag.to_lowercase()).collect();
        let mut stmt = self.conn.prepare(
            "SELECT ct.capture_id, ct.tag FROM capture_tags ct
             JOIN captures c ON c.capture_id = ct.capture_id
             WHERE c.deleted = 0 AND c.deleted_at IS NULL",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?;
        let mut captures = HashSet::new();
        for row in rows {
            let (capture_id, stored_tag) = row?;
            if wanted.contains(&stored_tag.to_lowercase()) {
                captures.insert(capture_id);
            }
        }
        Ok(captures.len() as u32)
    }

    /// Trashed captures (`deleted_at` set, not tombstoned), most
    /// recently written first.
    pub fn list_trashed_captures(&self, limit: usize) -> Result<Vec<Capture>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT capture_id, source_id, kind, title, summary, body, audio_duration,
                    image_caption, image_asset, created_at, audio_path, transcript,
                    ai_status, ai_discarded_image, hlc, origin_device, deleted,
                    deleted_at, ai_hlc, ai_origin_device, audio_asset
             FROM captures WHERE deleted = 0 AND deleted_at IS NOT NULL
             ORDER BY rowid DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit as i64], row_to_capture)?;
        let mut captures = rows.collect::<Result<Vec<_>, _>>()?;
        for capture in &mut captures {
            self.hydrate(capture)?;
        }
        Ok(captures)
    }

    /// Most recently written active tasks, newest first.
    pub fn list_tasks(&self, limit: usize) -> Result<Vec<Task>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT task_id, source_id, title, due_label, status, capture_id,
                    due_at, hlc, origin_device, deleted
             FROM tasks WHERE deleted = 0 ORDER BY rowid DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit as i64], row_to_task)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// Non-deleted tasks extracted from one capture, in write order
    /// (the permanent-delete cascade in `SyncEngine::delete_capture`).
    pub fn tasks_for_capture(&self, capture_id: &str) -> Result<Vec<Task>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT task_id, source_id, title, due_label, status, capture_id,
                    due_at, hlc, origin_device, deleted
             FROM tasks WHERE deleted = 0 AND capture_id = ?1 ORDER BY rowid",
        )?;
        let rows = stmt.query_map(params![capture_id], row_to_task)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// Case-insensitive task search for the local read-only API
    /// (ADR-0105): every whitespace token must match the task title
    /// or its due label. Matching runs in Rust with Unicode-aware
    /// `to_lowercase()` so non-ASCII spellings fold correctly, and
    /// characters like `%`, `_`, and `\` stay literal substrings;
    /// tombstoned tasks never match. Newest first, capped at `limit`;
    /// a blank query matches nothing.
    pub fn search_tasks(&self, query: &str, limit: usize) -> Result<Vec<Task>, StoreError> {
        let tokens: Vec<String> = query
            .split_whitespace()
            .map(|token| token.to_lowercase())
            .collect();
        if tokens.is_empty() || limit == 0 {
            return Ok(Vec::new());
        }
        let mut stmt = self.conn.prepare(
            "SELECT task_id, source_id, title, due_label, status, capture_id,
                    due_at, hlc, origin_device, deleted
             FROM tasks WHERE deleted = 0 ORDER BY rowid DESC",
        )?;
        let mut rows = stmt.query([])?;
        let mut found = Vec::new();
        while let Some(row) = rows.next()? {
            let task = row_to_task(row)?;
            let title = task.title.to_lowercase();
            let due_label = task.due_label.to_lowercase();
            if tokens
                .iter()
                .all(|token| title.contains(token) || due_label.contains(token))
            {
                found.push(task);
                if found.len() >= limit {
                    break;
                }
            }
        }
        Ok(found)
    }

    /// Ask Vault task retrieval (T28): strict AND first (exactly
    /// [`Self::search_tasks`]); only when that underfills `limit` does
    /// the relaxed leg run — the same stopword-stripped terms as
    /// [`Self::search_captures_for_ask`], any term matching title or
    /// due label, ranked by matched-term count then newest first —
    /// filling the remaining slots deduplicated by task id. The
    /// Search tab / Local API task search stays strict.
    pub fn search_tasks_for_ask(&self, query: &str, limit: usize) -> Result<Vec<Task>, StoreError> {
        if limit == 0 {
            return Ok(Vec::new());
        }
        let mut results = self.search_tasks(query, limit)?;
        if results.len() >= limit {
            return Ok(results);
        }
        let terms = ask_relaxed_terms(query);
        if terms.is_empty() {
            return Ok(results);
        }
        // Terms are alphanumeric-only by construction (see
        // `ask_relaxed_terms`) and already lowercased; match them in
        // Rust so Unicode case folding works on every task field.
        let mut stmt = self.conn.prepare(
            "SELECT task_id, source_id, title, due_label, status, capture_id,
                    due_at, hlc, origin_device, deleted
             FROM tasks WHERE deleted = 0 ORDER BY rowid DESC",
        )?;
        let mut rows = stmt.query([])?;
        let mut scored: Vec<(usize, Task)> = Vec::new();
        while let Some(row) = rows.next()? {
            let task = row_to_task(row)?;
            let title = task.title.to_lowercase();
            let due_label = task.due_label.to_lowercase();
            let score = terms
                .iter()
                .filter(|term| title.contains(term.as_str()) || due_label.contains(term.as_str()))
                .count();
            if score > 0 {
                scored.push((score, task));
            }
        }
        // Stable sort keeps the newest-first (rowid DESC) order among ties.
        scored.sort_by_key(|(score, _)| std::cmp::Reverse(*score));
        for (_, task) in scored {
            if results.len() >= limit {
                break;
            }
            if !results.iter().any(|hit| hit.id == task.id) {
                results.push(task);
            }
        }
        Ok(results)
    }

    /// True when any **active** capture (not tombstoned, not in the
    /// trash) references `hash` as its image or audio blob — the
    /// serving gate for `essencia-local-api` blobs (ADR-0105). The
    /// refcount helpers above intentionally keep their older
    /// `deleted = 0`-only semantics (blob-replacement GC depends on
    /// them), so this check lives beside them, not inside them.
    pub fn has_active_asset(&self, hash: &str) -> Result<bool, StoreError> {
        let exists: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM captures
             WHERE (image_asset = ?1 OR audio_asset = ?1)
               AND deleted = 0 AND deleted_at IS NULL",
            params![hash],
            |row| row.get(0),
        )?;
        Ok(exists > 0)
    }

    /// Most recently written active collections, newest first.
    pub fn list_collections(&self, limit: usize) -> Result<Vec<Collection>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT collection_id, source_id, name, kind, rule, hlc, origin_device, deleted
             FROM collections WHERE deleted = 0 ORDER BY rowid DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit as i64], row_to_collection)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// Most recently written active space events, newest first.
    pub fn list_space_events(&self, limit: usize) -> Result<Vec<SpaceEvent>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT event_id, source_id, title, time_label, location, hlc, origin_device, deleted
             FROM events WHERE deleted = 0 ORDER BY rowid DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit as i64], row_to_space_event)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// One task by id (tombstones read as absent).
    pub fn task(&self, id: &EntityId) -> Result<Option<Task>, StoreError> {
        Ok(self
            .conn
            .query_row(
                "SELECT task_id, source_id, title, due_label, status, capture_id,
                        due_at, hlc, origin_device, deleted
                 FROM tasks WHERE task_id = ?1",
                params![id.to_string()],
                row_to_task,
            )
            .optional()?
            .filter(|task| !task.stamp.deleted))
    }

    /// One collection by id (tombstones read as absent).
    pub fn collection(&self, id: &EntityId) -> Result<Option<Collection>, StoreError> {
        Ok(self
            .conn
            .query_row(
                "SELECT collection_id, source_id, name, kind, rule, hlc, origin_device, deleted
                 FROM collections WHERE collection_id = ?1",
                params![id.to_string()],
                row_to_collection,
            )
            .optional()?
            .filter(|collection| !collection.stamp.deleted))
    }

    /// Tag list for one capture, in insertion order.
    pub fn tags(&self, capture_id: &EntityId) -> Result<Vec<String>, StoreError> {
        let mut stmt = self
            .conn
            .prepare("SELECT tag FROM capture_tags WHERE capture_id = ?1 ORDER BY rowid")?;
        let rows = stmt.query_map(params![capture_id.to_string()], |row| row.get(0))?;
        Ok(rows.collect::<Result<Vec<String>, _>>()?)
    }

    /// Upserts a task.
    pub fn upsert_task(&mut self, task: &Task) -> Result<(), StoreError> {
        Self::upsert_task_on(&self.conn, task)
    }

    fn upsert_task_on(conn: &Connection, task: &Task) -> Result<(), StoreError> {
        conn.execute(
            "INSERT INTO tasks (task_id, source_id, title, due_label, status, capture_id,
                                due_at, hlc, origin_device, deleted)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
             ON CONFLICT(task_id) DO UPDATE SET
                title = excluded.title, due_label = excluded.due_label,
                status = excluded.status, capture_id = excluded.capture_id,
                due_at = excluded.due_at, hlc = excluded.hlc,
                origin_device = excluded.origin_device, deleted = excluded.deleted",
            params![
                task.id.to_string(),
                task.source_id,
                task.title,
                task.due_label,
                task.status.as_str(),
                task.capture_id.as_ref().map(|id| id.to_string()),
                task.due_at,
                task.stamp.hlc.encode(),
                task.stamp.device.as_str(),
                task.stamp.deleted as i64,
            ],
        )?;
        Ok(())
    }

    /// Upserts a space event.
    pub fn upsert_event(&mut self, event: &SpaceEvent) -> Result<(), StoreError> {
        Self::upsert_event_on(&self.conn, event)
    }

    fn upsert_event_on(conn: &Connection, event: &SpaceEvent) -> Result<(), StoreError> {
        conn.execute(
            "INSERT INTO events (event_id, source_id, title, time_label, location,
                                 hlc, origin_device, deleted)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(event_id) DO UPDATE SET
                title = excluded.title, time_label = excluded.time_label,
                location = excluded.location, hlc = excluded.hlc,
                origin_device = excluded.origin_device, deleted = excluded.deleted",
            params![
                event.id.to_string(),
                event.source_id,
                event.title,
                event.time_label,
                event.location,
                event.stamp.hlc.encode(),
                event.stamp.device.as_str(),
                event.stamp.deleted as i64,
            ],
        )?;
        Ok(())
    }

    /// Upserts a collection.
    pub fn upsert_collection(&mut self, collection: &Collection) -> Result<(), StoreError> {
        Self::upsert_collection_on(&self.conn, collection)
    }

    fn upsert_collection_on(conn: &Connection, collection: &Collection) -> Result<(), StoreError> {
        conn.execute(
            "INSERT INTO collections (collection_id, source_id, name, kind, rule,
                                      hlc, origin_device, deleted)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(collection_id) DO UPDATE SET
                name = excluded.name, kind = excluded.kind, rule = excluded.rule,
                hlc = excluded.hlc, origin_device = excluded.origin_device,
                deleted = excluded.deleted",
            params![
                collection.id.to_string(),
                collection.source_id,
                collection.name,
                collection.kind.as_str(),
                collection.rule,
                collection.stamp.hlc.encode(),
                collection.stamp.device.as_str(),
                collection.stamp.deleted as i64,
            ],
        )?;
        Ok(())
    }

    /// Appends an event to the log; duplicate `event_id`s are ignored.
    pub fn append_event(&mut self, event: &SyncEvent) -> Result<i64, StoreError> {
        Self::append_event_on(&self.conn, event)
    }

    pub(crate) fn append_event_on(conn: &Connection, event: &SyncEvent) -> Result<i64, StoreError> {
        let payload = serde_json::to_string(&event.payload).map_err(|_| StoreError::Encoding)?;
        // Migration 0008 (immutable, shared with desktop) CHECKs
        // `entity_kind` against the four table kinds, so kinds without a
        // matching 0008 CHECK entry (sync_prefs, speaker_profile) are stored
        // under `collection` with their canonical prefix/id (see `events_after`).
        let (stored_kind, stored_entity_id) =
            crate::sync::encode_log_kind_and_id(event.entity_kind, &event.entity_id);
        conn.execute(
            "INSERT OR IGNORE INTO sync_events
                (event_id, entity_kind, entity_id, op, hlc, ai_hlc, ai_device, device_id, payload_json, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, COALESCE(?10, datetime('now')))",
            params![
                event.event_id.to_string(),
                stored_kind,
                stored_entity_id,
                event.op.as_str(),
                event.hlc.encode(),
                event.ai_hlc.map(|hlc| hlc.encode()),
                event.ai_device.as_ref().map(|d| d.as_str().to_string()),
                event.device_id.as_str(),
                payload,
                event.created_at,
            ],
        )?;
        Ok(conn.last_insert_rowid())
    }

    // — Atomic entity + event writes (PRINCIPLES §4) —
    //
    // A row without its log event (or vice versa) is silent divergence, so
    // the sync engine must never upsert and append in separate transactions.
    // Each method below commits row + event (+ optional meta) together and
    // returns the event's log `seq`.

    fn upsert_logged(
        &mut self,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
        upsert: impl FnOnce(&Connection) -> Result<(), StoreError>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        upsert(&tx)?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
    }

    /// Atomically upserts a capture and appends its sync event.
    pub fn upsert_capture_logged(
        &mut self,
        capture: &Capture,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        self.upsert_logged(event, meta, |tx| Self::upsert_capture_on(tx, capture))
    }

    /// Atomically upserts a task and appends its sync event.
    pub fn upsert_task_logged(
        &mut self,
        task: &Task,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        self.upsert_logged(event, meta, |tx| Self::upsert_task_on(tx, task))
    }

    /// Atomically upserts a space event and appends its sync event.
    pub fn upsert_space_event_logged(
        &mut self,
        event_record: &SpaceEvent,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        self.upsert_logged(event, meta, |tx| Self::upsert_event_on(tx, event_record))
    }

    /// Atomically upserts a collection and appends its sync event.
    pub fn upsert_collection_logged(
        &mut self,
        collection: &Collection,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        self.upsert_logged(event, meta, |tx| Self::upsert_collection_on(tx, collection))
    }

    fn upsert_sync_prefs_on(conn: &Connection, prefs: &SyncPrefs) -> Result<(), StoreError> {
        // `sync.prefs.json` carries the toggles; `.hlc`/`.device`
        // duplicate the stamp for cheap `local_stamp` reads.
        let toggles = serde_json::json!({
            "sync_images": prefs.sync_images,
            "sync_audio": prefs.sync_audio,
            "allow_relay": prefs.allow_relay,
        })
        .to_string();
        for (key, value) in [
            ("sync.prefs.json", toggles),
            ("sync.prefs.hlc", prefs.stamp.hlc.encode()),
            ("sync.prefs.device", prefs.stamp.device.as_str().to_string()),
        ] {
            Self::set_meta_on(conn, key, &value)?;
        }
        Ok(())
    }

    /// Atomically upserts the sync-prefs singleton and appends its
    /// sync event.
    pub fn upsert_sync_prefs_logged(
        &mut self,
        prefs: &SyncPrefs,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        self.upsert_logged(event, meta, |tx| Self::upsert_sync_prefs_on(tx, prefs))
    }

    /// The vault-synced sync preferences, or factory defaults
    /// (both media kinds on, legacy stamp) when no prefs write has
    /// landed on this device yet.
    pub fn sync_prefs(&self) -> Result<SyncPrefs, StoreError> {
        let toggles = self.meta("sync.prefs.json")?;
        let hlc = self.meta("sync.prefs.hlc")?;
        let device = self.meta("sync.prefs.device")?;
        if toggles.is_none() && hlc.is_none() {
            return Ok(SyncPrefs::defaults());
        }
        let mut prefs = SyncPrefs::defaults();
        if let Some(raw) = &toggles
            && let Ok(value) = serde_json::from_str::<serde_json::Value>(raw)
        {
            prefs.sync_images = value
                .get("sync_images")
                .and_then(serde_json::Value::as_bool)
                .unwrap_or(true);
            prefs.sync_audio = value
                .get("sync_audio")
                .and_then(serde_json::Value::as_bool)
                .unwrap_or(true);
            // Absent on rows written before the relay toggle existed:
            // keep the factory default (`false`, LAN-only).
            prefs.allow_relay = value
                .get("allow_relay")
                .and_then(serde_json::Value::as_bool)
                .unwrap_or(false);
        }
        prefs.stamp = SyncStamp {
            hlc: hlc
                .as_deref()
                .and_then(|raw| Hlc::decode(raw).ok())
                .unwrap_or(Hlc::ZERO),
            device: device
                .as_deref()
                .and_then(|raw| DeviceId::parse(raw).ok())
                .unwrap_or_else(DeviceId::legacy),
            deleted: false,
        };
        Ok(prefs)
    }

    /// Atomically appends a (stale) event and optional meta — the apply
    /// path for events that lost the conflict check but must still be logged.
    pub fn append_event_logged(
        &mut self,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
    }

    /// Events with `seq > after_seq`, ascending.
    pub fn events_since(&self, after_seq: i64, limit: usize) -> Result<Vec<SyncEvent>, StoreError> {
        self.events_after(after_seq, None, limit)
    }

    /// Events with `seq > after_seq`, excluding those authored by `exclude`,
    /// ascending.
    ///
    /// This is the sync paging query: an event a peer authored is already in
    /// that peer's append-only log — it wrote it — so re-delivering it only
    /// burns page slots and forces pointless `Duplicate` ACKs.
    pub fn events_since_except(
        &self,
        after_seq: i64,
        exclude: &DeviceId,
        limit: usize,
    ) -> Result<Vec<SyncEvent>, StoreError> {
        self.events_after(after_seq, Some(exclude.as_str()), limit)
    }

    fn events_after(
        &self,
        after_seq: i64,
        exclude: Option<&str>,
        limit: usize,
    ) -> Result<Vec<SyncEvent>, StoreError> {
        let sql = match exclude {
            Some(_) => "SELECT event_id, entity_kind, entity_id, op, hlc, device_id, payload_json, created_at, ai_hlc, ai_device
                        FROM sync_events WHERE seq > ?1 AND device_id != ?2 ORDER BY seq ASC LIMIT ?3",
            None => "SELECT event_id, entity_kind, entity_id, op, hlc, device_id, payload_json, created_at, ai_hlc, ai_device
                     FROM sync_events WHERE seq > ?1 ORDER BY seq ASC LIMIT ?2",
        };
        let map = |row: &rusqlite::Row| -> rusqlite::Result<Vec<String>> {
            Ok(vec![
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, String>(4)?,
                row.get::<_, String>(5)?,
                row.get::<_, String>(6)?,
                row.get::<_, Option<String>>(7)?.unwrap_or_default(),
                row.get::<_, Option<String>>(8)?.unwrap_or_default(),
                row.get::<_, Option<String>>(9)?.unwrap_or_default(),
            ])
        };
        let mut stmt = self.conn.prepare(sql)?;
        let rows = match exclude {
            Some(device) => stmt.query_map(params![after_seq, device, limit as i64], map)?,
            None => stmt.query_map(params![after_seq, limit as i64], map)?,
        };

        let mut events = Vec::new();
        for row in rows {
            let c = row?;
            // Reverse the 0008 storage spelling (sync_prefs, speaker_profile)
            // back to the real wire kind and entity id.
            let (entity_kind, entity_id) = crate::sync::decode_log_kind_and_id(&c[1], &c[2])
                .ok_or(StoreError::Corrupt("sync_events.entity_kind"))?;
            events.push(SyncEvent {
                event_id: EntityId::parse(&c[0])
                    .map_err(|_| StoreError::Corrupt("sync_events.event_id"))?,
                entity_kind,
                entity_id,
                op: Op::parse(&c[3]).ok_or(StoreError::Corrupt("sync_events.op"))?,
                hlc: Hlc::decode(&c[4]).map_err(|_| StoreError::Corrupt("sync_events.hlc"))?,
                ai_hlc: (!c[8].is_empty())
                    .then(|| Hlc::decode(&c[8]))
                    .transpose()
                    .map_err(|_| StoreError::Corrupt("sync_events.ai_hlc"))?,
                ai_device: (!c[9].is_empty())
                    .then(|| DeviceId::parse(&c[9]))
                    .transpose()
                    .map_err(|_| StoreError::Corrupt("sync_events.ai_device"))?,
                device_id: DeviceId::parse(&c[5])
                    .map_err(|_| StoreError::Corrupt("sync_events.device_id"))?,
                payload: serde_json::from_str(&c[6]).map_err(|_| StoreError::Encoding)?,
                created_at: (!c[7].is_empty()).then(|| c[7].clone()),
            });
        }
        Ok(events)
    }

    /// Every event in the log, oldest first (vault merge reads the
    /// whole log to re-seal it; workspace logs are device-scale).
    pub fn all_events(&self) -> Result<Vec<SyncEvent>, StoreError> {
        self.events_after(0, None, 1_000_000_000)
    }

    /// Replaces sealed payloads in place by event id, in one
    /// transaction (vault merge). Only `payload_json` changes —
    /// ids, stamps, seq order, and peer cursors are untouched.
    pub fn reseal_event_payloads(
        &mut self,
        updates: &[(EntityId, SealedEnvelope)],
    ) -> Result<(), StoreError> {
        let tx = self.conn.transaction()?;
        for (event_id, payload) in updates {
            let encoded = serde_json::to_string(payload).map_err(|_| StoreError::Encoding)?;
            tx.execute(
                "UPDATE sync_events SET payload_json = ?1 WHERE event_id = ?2",
                params![encoded, event_id.to_string()],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// The log `seq` of one event id, or `None` if it is not in the log.
    ///
    /// The transport needs this to turn a peer's `event_id` ACK into a resume
    /// cursor: cursors are `seq` values, and only the log's author knows them.
    pub fn event_seq(&self, event_id: &EntityId) -> Result<Option<i64>, StoreError> {
        Ok(self
            .conn
            .query_row(
                "SELECT seq FROM sync_events WHERE event_id = ?1",
                params![event_id.to_string()],
                |row| row.get(0),
            )
            .optional()?)
    }

    /// Whether an event id is already in the log (idempotency check).
    pub fn event_exists(&self, event_id: &EntityId) -> Result<bool, StoreError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM sync_events WHERE event_id = ?1",
            params![event_id.to_string()],
            |row| row.get(0),
        )?;
        Ok(count > 0)
    }

    /// The sync stamp currently stored for one entity, if the row exists.
    pub fn local_stamp(
        &self,
        kind: EntityKind,
        entity_id: &str,
    ) -> Result<Option<SyncStamp>, StoreError> {
        if kind == EntityKind::SyncPrefs {
            // Singleton prefs live in vault_meta, not a table: the
            // stamp is genuinely absent until a prefs event lands
            // (legacy-stamped defaults would lose to every write).
            let hlc = self.meta("sync.prefs.hlc")?;
            return Ok(match hlc {
                Some(raw) => Some(SyncStamp {
                    hlc: Hlc::decode(&raw).unwrap_or(Hlc::ZERO),
                    device: self
                        .meta("sync.prefs.device")?
                        .and_then(|device| DeviceId::parse(&device).ok())
                        .unwrap_or_else(DeviceId::legacy),
                    deleted: false,
                }),
                None => None,
            });
        }
        if kind == EntityKind::SpeakerProfile {
            let row = self
                .conn
                .query_row(
                    "SELECT hlc, device_id, deleted FROM speaker_profiles WHERE id = ?1",
                    params![entity_id],
                    |row| {
                        Ok((
                            row.get::<_, String>(0)?,
                            row.get::<_, String>(1)?,
                            row.get::<_, i64>(2)?,
                        ))
                    },
                )
                .optional()?;
            return Ok(row.map(|(hlc, device, deleted)| SyncStamp {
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
                deleted: deleted != 0,
            }));
        }
        let (table, column) = match kind {
            EntityKind::Capture => ("captures", "capture_id"),
            EntityKind::Task => ("tasks", "task_id"),
            EntityKind::SpaceEvent => ("events", "event_id"),
            EntityKind::Collection => ("collections", "collection_id"),
            // Handled above.
            EntityKind::SyncPrefs | EntityKind::SpeakerProfile => {
                unreachable!("handled above")
            }
        };
        let sql = format!("SELECT hlc, origin_device, deleted FROM {table} WHERE {column} = ?1");
        let row = self
            .conn
            .query_row(&sql, params![entity_id], |row| {
                Ok((
                    row.get::<_, Option<String>>(0)?,
                    row.get::<_, Option<String>>(1)?,
                    row.get::<_, i64>(2)?,
                ))
            })
            .optional()?;
        Ok(row.map(|(hlc, device, deleted)| SyncStamp {
            hlc: hlc
                .as_deref()
                .and_then(|raw| Hlc::decode(raw).ok())
                .unwrap_or(Hlc::ZERO),
            device: device
                .as_deref()
                .and_then(|raw| DeviceId::parse(raw).ok())
                .unwrap_or_else(DeviceId::legacy),
            deleted: deleted != 0,
        }))
    }

    /// Highest log sequence number (0 when empty).
    pub fn last_event_seq(&self) -> Result<i64, StoreError> {
        Ok(self
            .conn
            .query_row("SELECT COALESCE(MAX(seq), 0) FROM sync_events", [], |row| {
                row.get(0)
            })?)
    }

    /// Sealed events in the log (0 when empty). Callers use it to tell an empty
    /// vault from one that only holds tombstones or paired devices.
    pub fn event_count(&self) -> Result<u64, StoreError> {
        let count: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM sync_events", [], |row| row.get(0))?;
        Ok(u64::try_from(count).unwrap_or(0))
    }

    /// Records a paired device (idempotent on device id).
    pub fn upsert_device(
        &mut self,
        device_id: &DeviceId,
        label: &str,
        x25519_public: &[u8],
        node_id: Option<&str>,
        server_url: Option<&str>,
    ) -> Result<(), StoreError> {
        self.conn.execute(
            "INSERT INTO paired_devices (device_id, label, x25519_public, node_id, server_url, paired_at)
             VALUES (?1, ?2, ?3, ?4, ?5, datetime('now'))
             ON CONFLICT(device_id) DO UPDATE SET
                label = excluded.label, x25519_public = excluded.x25519_public,
                node_id = excluded.node_id, server_url = excluded.server_url",
            params![device_id.as_str(), label, x25519_public, node_id, server_url],
        )?;
        Ok(())
    }

    /// The paired-device row for one device id, if paired.
    ///
    /// Transports use this to authenticate a connecting peer: the remote
    /// iroh `EndpointId` must match `node_id` for the claimed device id
    /// (ADR-0003) before any batch is applied.
    pub fn paired_device(&self, device_id: &DeviceId) -> Result<Option<PairedDevice>, StoreError> {
        Ok(self
            .conn
            .query_row(
                "SELECT device_id, label, node_id, server_url FROM paired_devices WHERE device_id = ?1",
                params![device_id.as_str()],
                |row| {
                    Ok(PairedDevice {
                        device_id: row.get(0)?,
                        label: row.get(1)?,
                        node_id: row.get(2)?,
                        server_url: row.get(3)?,
                    })
                },
            )
            .optional()?)
    }

    /// Removes a paired device (unpair). Already-applied sealed events
    /// from that device stay in the log (history is append-only); the
    /// device simply loses future authentication/GC-quorum standing
    /// (ADR-0005 §5, ADR-0007 §5). Also clears that peer's outbound
    /// resume cursor (`sync.cursor.<device>`) so re-pairing with a
    /// wiped or freshly reset peer replays full history from seq 0.
    pub fn remove_device(&mut self, device_id: &DeviceId) -> Result<bool, StoreError> {
        let removed = self.conn.execute(
            "DELETE FROM paired_devices WHERE device_id = ?1",
            params![device_id.as_str()],
        )?;
        self.conn.execute(
            "DELETE FROM vault_meta WHERE key = ?1",
            params![format!("sync.cursor.{}", device_id.as_str())],
        )?;
        Ok(removed > 0)
    }

    /// All paired devices, in pairing order.
    pub fn paired_devices(&self) -> Result<Vec<PairedDevice>, StoreError> {
        let mut stmt = self.conn.prepare(
            "SELECT device_id, label, node_id, server_url FROM paired_devices ORDER BY paired_at, device_id",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(PairedDevice {
                device_id: row.get(0)?,
                label: row.get(1)?,
                node_id: row.get(2)?,
                server_url: row.get(3)?,
            })
        })?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
    }

    /// Stores a small local setting (device label, last HLC, sync cursor...).
    pub fn set_meta(&mut self, key: &str, value: &str) -> Result<(), StoreError> {
        Self::set_meta_on(&self.conn, key, value)
    }

    pub(crate) fn set_meta_on(conn: &Connection, key: &str, value: &str) -> Result<(), StoreError> {
        conn.execute(
            "INSERT INTO vault_meta (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    /// Remembers sync events that failed to apply (audit fix,
    /// ack-past semantics made visible): capped newest-last list
    /// of `(event_id, reason)` under one meta key, no schema
    /// change. Reasons are the generic secret-free `SyncError`
    /// labels; tabs/newlines are flattened defensively.
    pub fn record_sync_failures(&mut self, failures: &[(String, String)]) {
        if failures.is_empty() {
            return;
        }
        let mut lines: Vec<String> = self
            .meta(SYNC_FAILURES_META_KEY)
            .ok()
            .flatten()
            .map(|value| value.lines().map(str::to_string).collect())
            .unwrap_or_default();
        for (event_id, reason) in failures {
            let reason: String = reason
                .chars()
                .map(|c| if c == '\t' || c == '\n' { ' ' } else { c })
                .collect();
            lines.push(format!("{event_id}\t{reason}"));
        }
        let excess = lines.len().saturating_sub(SYNC_FAILURES_CAP);
        if excess > 0 {
            lines.drain(..excess);
        }
        let _ = self.set_meta(SYNC_FAILURES_META_KEY, &lines.join("\n"));
    }

    /// The remembered failed sync events, oldest first.
    pub fn sync_failures(&self) -> Result<Vec<(String, String)>, StoreError> {
        let mut failures = Vec::new();
        if let Some(value) = self.meta(SYNC_FAILURES_META_KEY)? {
            for line in value.lines() {
                if let Some((event_id, reason)) = line.split_once('\t') {
                    failures.push((event_id.to_string(), reason.to_string()));
                }
            }
        }
        Ok(failures)
    }

    /// Forgets the remembered failed sync events (user dismissed
    /// the list in Settings > Sync).
    pub fn clear_sync_failures(&mut self) -> Result<(), StoreError> {
        self.conn.execute(
            "DELETE FROM vault_meta WHERE key = ?1",
            params![SYNC_FAILURES_META_KEY],
        )?;
        Ok(())
    }

    /// Reads a small local setting.
    pub fn meta(&self, key: &str) -> Result<Option<String>, StoreError> {
        Ok(self
            .conn
            .query_row(
                "SELECT value FROM vault_meta WHERE key = ?1",
                params![key],
                |row| row.get(0),
            )
            .optional()?)
    }
}

enum AssetColumn {
    Audio,
    Image,
}

fn stamp_from(hlc: Option<String>, device: Option<String>, deleted: i64) -> SyncStamp {
    SyncStamp {
        hlc: hlc
            .as_deref()
            .and_then(|raw| Hlc::decode(raw).ok())
            .unwrap_or(Hlc::ZERO),
        device: device
            .as_deref()
            .and_then(|raw| DeviceId::parse(raw).ok())
            .unwrap_or_else(DeviceId::legacy),
        deleted: deleted != 0,
    }
}

fn row_to_task(row: &rusqlite::Row<'_>) -> rusqlite::Result<Task> {
    let status: String = row.get(4)?;
    let capture_id: Option<String> = row.get(5)?;
    Ok(Task {
        id: EntityId::parse(row.get::<_, String>(0)?).map_err(|_| rusqlite::Error::InvalidQuery)?,
        source_id: row.get(1)?,
        title: row.get(2)?,
        due_label: row.get(3)?,
        status: TaskStatus::parse(&status).ok_or(rusqlite::Error::InvalidQuery)?,
        capture_id: capture_id
            .map(EntityId::parse)
            .transpose()
            .map_err(|_| rusqlite::Error::InvalidQuery)?,
        due_at: row.get(6)?,
        stamp: stamp_from(row.get(7)?, row.get(8)?, row.get(9)?),
    })
}

fn row_to_collection(row: &rusqlite::Row<'_>) -> rusqlite::Result<Collection> {
    let kind: String = row.get(3)?;
    Ok(Collection {
        id: EntityId::parse(row.get::<_, String>(0)?).map_err(|_| rusqlite::Error::InvalidQuery)?,
        source_id: row.get(1)?,
        name: row.get(2)?,
        kind: CollectionKind::parse(&kind).ok_or(rusqlite::Error::InvalidQuery)?,
        rule: row.get(4)?,
        stamp: stamp_from(row.get(5)?, row.get(6)?, row.get(7)?),
    })
}

fn row_to_space_event(row: &rusqlite::Row<'_>) -> rusqlite::Result<SpaceEvent> {
    Ok(SpaceEvent {
        id: EntityId::parse(row.get::<_, String>(0)?).map_err(|_| rusqlite::Error::InvalidQuery)?,
        source_id: row.get(1)?,
        title: row.get(2)?,
        time_label: row.get(3)?,
        location: row.get(4)?,
        stamp: stamp_from(row.get(5)?, row.get(6)?, row.get(7)?),
    })
}

pub(crate) fn row_to_capture(row: &rusqlite::Row<'_>) -> rusqlite::Result<Capture> {
    let kind: String = row.get(2)?;
    let hlc: Option<String> = row.get(14)?;
    let device: Option<String> = row.get(15)?;
    let capture_id: String = row.get(0)?;
    let ai_hlc: Option<String> = row.get(18)?;
    let ai_device: Option<String> = row.get(19)?;
    Ok(Capture {
        id: EntityId::parse(capture_id).map_err(|_| rusqlite::Error::InvalidQuery)?,
        source_id: row.get(1)?,
        kind: CaptureKind::parse(&kind).ok_or(rusqlite::Error::InvalidQuery)?,
        title: row.get(3)?,
        summary: row.get(4)?,
        body: row.get(5)?,
        audio_duration: row.get(6)?,
        image_caption: row.get(7)?,
        image_asset: row.get(8)?,
        created_at: row.get(9)?,
        audio_path: row.get(10)?,
        transcript: row.get(11)?,
        ai_status: row.get(12)?,
        ai_discarded_image: row.get::<_, i64>(13)? != 0,
        tags: Vec::new(),
        ai_stamp: match (ai_hlc.as_deref(), ai_device.as_deref()) {
            (Some(raw_hlc), Some(raw_device)) => AiStamp {
                hlc: Hlc::decode(raw_hlc).unwrap_or(Hlc::ZERO),
                device: DeviceId::parse(raw_device).unwrap_or_else(|_| DeviceId::legacy()),
            },
            _ => AiStamp::legacy(),
        },
        links: Vec::new(),
        audio_asset: row.get(20)?,
        collection_ids: Vec::new(),
        trashed_at: row.get(17)?,
        tape_segments: None,
        stamp: SyncStamp {
            hlc: hlc
                .as_deref()
                .and_then(|raw| Hlc::decode(raw).ok())
                .unwrap_or(Hlc::ZERO),
            // Legacy rows (pre-sync migrations) carry no origin device; pin
            // them to the reserved all-zero id instead of inventing one, so
            // conflict resolution stays deterministic across devices.
            device: device
                .as_deref()
                .and_then(|raw| DeviceId::parse(raw).ok())
                .unwrap_or_else(DeviceId::legacy),
            deleted: row.get::<_, i64>(16)? != 0,
        },
    })
}

/// Builds a safe FTS5 query: every whitespace token is quoted and
/// prefix-matched (implicit AND). Tokens with zero alphanumeric
/// characters after stripping quotes (`!!!`, `—`, `🔥`, `*`) are
/// dropped (T29): quoted, they would reach FTS5 as an empty phrase
/// and error the whole search instead of matching nothing. When no
/// token survives the query is `None` and search returns empty.
/// Tokens that merely contain punctuation (`title:foo`, `NEAR`,
/// `-foo`) keep working: quoting neutralizes the FTS5 operators.
fn fts_query(raw: &str) -> Option<String> {
    let tokens: Vec<String> = raw
        .split_whitespace()
        .map(|token| token.replace('"', ""))
        .filter(|token| token.chars().any(|c| c.is_alphanumeric()))
        .map(|token| format!("\"{token}\"*"))
        .collect();
    if tokens.is_empty() {
        None
    } else {
        Some(tokens.join(" "))
    }
}

/// Question words stripped by the Ask Vault relaxed leg (T28) — the
/// words a natural question carries that vault items rarely repeat.
/// Ask-only: the Search tab's strict AND never strips anything.
const ASK_STOPWORDS: &[&str] = &[
    "what", "when", "where", "who", "why", "how", "which", "did", "do", "does", "was", "were",
    "is", "are", "can", "could", "would", "should", "the", "a", "an", "to", "for", "of", "in",
    "on", "at", "by", "about", "with", "from", "my", "me", "i", "we", "our", "you", "your", "it",
    "this", "that", "have", "has", "had", "be", "been",
];

/// Cap on relaxed Ask terms (T28): bounds the OR query (and its BM25
/// cost) for rambling questions. When a question carries more terms,
/// the longest survive — length is the cheap specificity proxy
/// ("appointment" over "go") — with question order breaking ties.
const ASK_RELAXED_MAX_TERMS: usize = 12;

/// The relaxed Ask terms of a question (T28): alphanumeric tokens
/// (split on any non-alphanumeric, lowercased, deduplicated),
/// stopwords stripped, capped at [`ASK_RELAXED_MAX_TERMS`] longest
/// first. Empty when the question carries no content word.
fn ask_relaxed_terms(query: &str) -> Vec<String> {
    let mut terms: Vec<String> = Vec::new();
    for token in query.split(|c: char| !c.is_alphanumeric()) {
        if token.is_empty() {
            continue;
        }
        let term = token.to_lowercase();
        if ASK_STOPWORDS.contains(&term.as_str()) || terms.contains(&term) {
            continue;
        }
        terms.push(term);
    }
    // Stable sort: longest (most specific) first, question order
    // preserved among equal lengths, then the cap drops the tail.
    terms.sort_by_key(|term| std::cmp::Reverse(term.chars().count()));
    terms.truncate(ASK_RELAXED_MAX_TERMS);
    terms
}

/// The relaxed Ask FTS5 query (T28): `"term"* OR "term"* ...` over
/// [`ask_relaxed_terms`], so BM25 ranks captures matching more (and
/// rarer) question terms first. Terms are alphanumeric-only, so the
/// quoting can never be escaped. `None` when no term survives.
fn ask_relaxed_fts_query(query: &str) -> Option<String> {
    let terms = ask_relaxed_terms(query);
    if terms.is_empty() {
        None
    } else {
        Some(
            terms
                .iter()
                .map(|term| format!("\"{term}\"*"))
                .collect::<Vec<_>>()
                .join(" OR "),
        )
    }
}

/// Storage failures.
#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    /// SQLite error.
    #[error(transparent)]
    Sqlite(#[from] rusqlite::Error),
    /// A stored row was unparseable (corrupt database or version skew).
    #[error("corrupt row in {0}")]
    Corrupt(&'static str),
    /// JSON encoding of an event payload failed.
    #[error("failed to encode event payload")]
    Encoding,
    /// Caller supplied invalid data (e.g. blank speaker name or id).
    #[error("invalid input: {0}")]
    InvalidInput(String),
    /// The database was written by a newer Essencia than this build:
    /// its schema version exceeds the newest known migration, so
    /// opening it could misread or corrupt rows. The database is
    /// left untouched; upgrading the app is the way forward.
    #[error(
        "This database uses schema version {found}. This app supports version {supported}. Upgrade Essencia, then open it again."
    )]
    UnsupportedSchemaVersion {
        /// Schema version recorded in the database.
        found: i64,
        /// Newest migration version this build knows.
        supported: i64,
    },
}

#[cfg(test)]
#[path = "store_tests.rs"]
mod tests;
