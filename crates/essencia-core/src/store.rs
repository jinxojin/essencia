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

use rusqlite::{Connection, OptionalExtension, params};

use crate::crypto::SealedEnvelope;
use crate::domain::{
    AiStamp, Capture, CaptureKind, CaptureLink, Collection, CollectionKind, SpaceEvent, SyncPrefs,
    SyncStamp, Task, TaskStatus, normalize_tags,
};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};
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
            // Legacy v5-sync DBs skip 0008 below, but the dual-stamp columns
            // (ADR-0005) postdate them — add any that are missing.
            let has_ai_hlc = self
                .conn
                .query_row(
                    "SELECT COUNT(*) FROM pragma_table_info('captures') WHERE name = 'ai_hlc'",
                    [],
                    |row| row.get::<_, i64>(0),
                )
                .unwrap_or(0)
                > 0;
            if !has_ai_hlc {
                self.conn.execute_batch(
                    "ALTER TABLE captures ADD COLUMN ai_hlc TEXT;
                     ALTER TABLE captures ADD COLUMN ai_origin_device TEXT;
                     ALTER TABLE captures ADD COLUMN audio_asset TEXT;
                     ALTER TABLE sync_events ADD COLUMN ai_hlc TEXT;
                     ALTER TABLE sync_events ADD COLUMN ai_device TEXT;",
                )?;
            }
        }
        for (version, sql) in MIGRATIONS {
            if *version <= current || (legacy_sync && *version == 8) {
                continue;
            }
            self.conn.execute_batch(sql)?;
            self.conn.pragma_update(None, "user_version", *version)?;
            current = *version;
        }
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

    /// Number of live captures referencing `hash` as their audio blob
    /// (blob replacement deletes the old file only at zero).
    pub fn captures_with_audio_asset(&self, hash: &str) -> Result<usize, StoreError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM captures WHERE audio_asset = ?1 AND deleted = 0",
            params![hash],
            |row| row.get(0),
        )?;
        Ok(count.max(0) as usize)
    }

    /// Number of live captures referencing `hash` as their image blob
    /// (ADR-0049: blob replacement deletes the old file only at zero).
    pub fn captures_with_image_asset(&self, hash: &str) -> Result<usize, StoreError> {
        let count: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM captures WHERE image_asset = ?1 AND deleted = 0",
            params![hash],
            |row| row.get(0),
        )?;
        Ok(count.max(0) as usize)
    }

    /// Fills tags, links, and manual collection memberships from their
    /// tables (row mappers leave them empty for `query_map` efficiency).
    pub(crate) fn hydrate(&self, capture: &mut Capture) -> Result<(), StoreError> {
        capture.tags = self.tags(&capture.id)?;
        capture.links = self.links(&capture.id)?;
        capture.collection_ids = self.collection_ids(&capture.id)?;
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
    pub fn search(&self, query: &str, limit: usize) -> Result<Vec<Capture>, StoreError> {
        let Some(fts) = fts_query(query) else {
            return Ok(Vec::new());
        };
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
    /// or its due label. `LIKE` wildcards in the query (`%`, `_`,
    /// `\`) are escaped literally via `ESCAPE '\'`; tombstoned tasks
    /// never match. Newest first, capped at `limit`; a blank query
    /// matches nothing.
    pub fn search_tasks(&self, query: &str, limit: usize) -> Result<Vec<Task>, StoreError> {
        let tokens: Vec<String> = query
            .split_whitespace()
            .map(|token| {
                format!(
                    "%{}%",
                    token
                        .replace('\\', "\\\\")
                        .replace('%', "\\%")
                        .replace('_', "\\_")
                )
            })
            .collect();
        if tokens.is_empty() {
            return Ok(Vec::new());
        }
        let mut sql = String::from(
            "SELECT task_id, source_id, title, due_label, status, capture_id, due_at, hlc, origin_device, deleted FROM tasks WHERE deleted = 0",
        );
        for (index, _) in tokens.iter().enumerate() {
            sql.push_str(&format!(
                " AND (LOWER(title) LIKE ?{slot} ESCAPE '\\' OR LOWER(COALESCE(due_label, '')) LIKE ?{slot} ESCAPE '\\')",
                slot = index + 1
            ));
        }
        sql.push_str(&format!(" ORDER BY rowid DESC LIMIT ?{}", tokens.len() + 1));
        let mut stmt = self.conn.prepare(&sql)?;
        let mut values: Vec<rusqlite::types::Value> = tokens
            .iter()
            .map(|token| rusqlite::types::Value::Text(token.clone()))
            .collect();
        values.push(rusqlite::types::Value::Integer(limit as i64));
        let rows = stmt.query_map(rusqlite::params_from_iter(values.iter()), row_to_task)?;
        Ok(rows.collect::<Result<Vec<_>, _>>()?)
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

    fn append_event_on(conn: &Connection, event: &SyncEvent) -> Result<i64, StoreError> {
        let payload = serde_json::to_string(&event.payload).map_err(|_| StoreError::Encoding)?;
        // Migration 0008 (immutable, shared with desktop) CHECKs
        // `entity_kind` against the four table kinds, so the
        // sync-prefs singleton — which has no table — is stored
        // under `collection` and recognised on read by its fixed
        // singleton entity id (see `events_after`). The wire format
        // carries the real `sync_prefs` kind; only this local
        // storage spelling differs.
        let stored_kind = match event.entity_kind {
            EntityKind::SyncPrefs => EntityKind::Collection.as_str(),
            kind => kind.as_str(),
        };
        conn.execute(
            "INSERT OR IGNORE INTO sync_events
                (event_id, entity_kind, entity_id, op, hlc, ai_hlc, ai_device, device_id, payload_json, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, COALESCE(?10, datetime('now')))",
            params![
                event.event_id.to_string(),
                stored_kind,
                event.entity_id,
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

    /// Atomically upserts a capture and appends its sync event.
    pub fn upsert_capture_logged(
        &mut self,
        capture: &Capture,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        Self::upsert_capture_on(&tx, capture)?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
    }

    /// Atomically upserts a task and appends its sync event.
    pub fn upsert_task_logged(
        &mut self,
        task: &Task,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        Self::upsert_task_on(&tx, task)?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
    }

    /// Atomically upserts a space event and appends its sync event.
    pub fn upsert_space_event_logged(
        &mut self,
        event_record: &SpaceEvent,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        Self::upsert_event_on(&tx, event_record)?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
    }

    /// Atomically upserts a collection and appends its sync event.
    pub fn upsert_collection_logged(
        &mut self,
        collection: &Collection,
        event: &SyncEvent,
        meta: Option<(&str, &str)>,
    ) -> Result<i64, StoreError> {
        let tx = self.conn.transaction()?;
        Self::upsert_collection_on(&tx, collection)?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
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
        let tx = self.conn.transaction()?;
        Self::upsert_sync_prefs_on(&tx, prefs)?;
        let seq = Self::append_event_on(&tx, event)?;
        if let Some((key, value)) = meta {
            Self::set_meta_on(&tx, key, value)?;
        }
        tx.commit()?;
        Ok(seq)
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
            // Storage spelling for the prefs singleton (see
            // `append_event_on`): a `collection` row whose entity
            // id is the fixed prefs singleton id round-trips back
            // to the real kind.
            let stored_kind =
                EntityKind::parse(&c[1]).ok_or(StoreError::Corrupt("sync_events.entity_kind"))?;
            let entity_kind = if stored_kind == EntityKind::Collection
                && c[2] == crate::domain::SYNC_PREFS_ENTITY_ID
            {
                EntityKind::SyncPrefs
            } else {
                stored_kind
            };
            events.push(SyncEvent {
                event_id: EntityId::parse(&c[0])
                    .map_err(|_| StoreError::Corrupt("sync_events.event_id"))?,
                entity_kind,
                entity_id: c[2].clone(),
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
        let (table, column) = match kind {
            EntityKind::Capture => ("captures", "capture_id"),
            EntityKind::Task => ("tasks", "task_id"),
            EntityKind::SpaceEvent => ("events", "event_id"),
            EntityKind::Collection => ("collections", "collection_id"),
            // Handled above; the singleton has no table row.
            EntityKind::SyncPrefs => unreachable!("sync prefs handled above"),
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

    fn set_meta_on(conn: &Connection, key: &str, value: &str) -> Result<(), StoreError> {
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

/// Builds a safe FTS5 query: every whitespace token is quoted and prefix-matched.
fn fts_query(raw: &str) -> Option<String> {
    let tokens: Vec<String> = raw
        .split_whitespace()
        .map(|token| token.replace('"', ""))
        .filter(|token| !token.is_empty())
        .map(|token| format!("\"{token}\"*"))
        .collect();
    if tokens.is_empty() {
        None
    } else {
        Some(tokens.join(" "))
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
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stamp(device: &DeviceId) -> SyncStamp {
        SyncStamp {
            hlc: Hlc::new(100, 0),
            device: device.clone(),
            deleted: false,
        }
    }

    fn db() -> Database {
        Database::open_in_memory().unwrap()
    }

    fn fts_row_count(db: &Database) -> i64 {
        db.conn
            .query_row("SELECT COUNT(*) FROM captures_fts", [], |row| row.get(0))
            .unwrap()
    }

    #[test]
    fn capture_round_trips_links_collections_trash_and_ai_stamp() {
        let device = DeviceId::generate();
        let mut db = db();
        let mut capture = Capture::note("T", "body", stamp(&device));
        capture.links = vec![CaptureLink {
            url: "https://example.com/a".to_string(),
            title: "A".to_string(),
            domain: "example.com".to_string(),
        }];
        capture.trashed_at = Some("2026-12-10T10:00:00".to_string());
        capture.ai_stamp = AiStamp {
            hlc: Hlc::new(999, 2),
            device: device.clone(),
        };
        let collection = Collection {
            id: EntityId::new(),
            source_id: "local".to_string(),
            name: "Manual".to_string(),
            kind: CollectionKind::Manual,
            rule: None,
            stamp: stamp(&device),
        };
        db.upsert_collection(&collection).unwrap();
        capture.collection_ids = vec![collection.id.clone()];
        db.upsert_capture(&capture).unwrap();

        // capture_raw sees trashed rows (list views hide them).
        let loaded = db.capture_raw(&capture.id).unwrap().unwrap();
        assert_eq!(loaded.links, capture.links);
        assert_eq!(loaded.collection_ids, capture.collection_ids);
        assert_eq!(loaded.trashed_at.as_deref(), Some("2026-12-10T10:00:00"));
        assert_eq!(loaded.ai_stamp, capture.ai_stamp);
        assert!(db.list_captures(10).unwrap().is_empty(), "trashed hidden");
    }

    #[test]
    fn migrations_apply_to_latest_version_and_are_idempotent() {
        let db = db();
        assert_eq!(db.schema_version().unwrap(), 9);
        assert!(db.meta("device_id").unwrap().is_none());
    }

    #[test]
    fn capture_round_trips_with_tags() {
        let mut db = db();
        let device = DeviceId::generate();
        let mut capture = Capture::note("Mural", "shoot the mural on 5th", stamp(&device));
        capture.tags = vec!["Ideas".into(), "ideas".into(), "street".into()];
        db.upsert_capture(&capture).unwrap();

        let loaded = db.capture(&capture.id).unwrap().unwrap();
        assert_eq!(loaded.title, "Mural");
        assert_eq!(loaded.tags, vec!["Ideas", "street"]);
        assert_eq!(loaded.stamp.hlc, capture.stamp.hlc);
    }

    #[test]
    fn soft_deleted_captures_are_invisible() {
        let mut db = db();
        let device = DeviceId::generate();
        let mut capture = Capture::note("gone", "gone", stamp(&device));
        capture.stamp.deleted = true;
        db.upsert_capture(&capture).unwrap();
        assert!(db.capture(&capture.id).unwrap().is_none());
        assert!(db.search("gone", 10).unwrap().is_empty());
    }

    #[test]
    fn list_pages_are_disjoint_complete_and_stable_at_the_head() {
        let mut db = db();
        let device = DeviceId::generate();
        let mut ids = Vec::new();
        for i in 0..5 {
            let capture = Capture::note(format!("n{i}"), "b", stamp(&device));
            ids.push(capture.id.clone());
            db.upsert_capture(&capture).unwrap();
        }
        // Newest first; pages of 2 walk the whole list exactly once.
        let page1 = db.list_captures_page(2, None).unwrap();
        let page2 = db.list_captures_page(2, Some(&page1[1].id)).unwrap();
        let page3 = db.list_captures_page(2, Some(&page2[1].id)).unwrap();
        let walked: Vec<_> = page1
            .iter()
            .chain(&page2)
            .chain(&page3)
            .map(|c| c.id.clone())
            .collect();
        let all = db.list_captures(10).unwrap();
        assert_eq!(walked, all.iter().map(|c| c.id.clone()).collect::<Vec<_>>());
        assert_eq!(walked[0], *ids.last().unwrap());
        // Past the end and unknown cursors are empty pages, not errors.
        assert!(
            db.list_captures_page(2, Some(&page3[0].id))
                .unwrap()
                .is_empty()
        );
        assert!(
            db.list_captures_page(2, Some(&EntityId::new()))
                .unwrap()
                .is_empty()
        );
        // A new head insert does not shift an in-flight page walk.
        db.upsert_capture(&Capture::note("fresh", "b", stamp(&device)))
            .unwrap();
        let again = db.list_captures_page(2, Some(&page1[1].id)).unwrap();
        assert_eq!(again[0].id, page2[0].id);
    }

    #[test]
    fn kind_counts_cover_active_captures_only() {
        let mut db = db();
        let device = DeviceId::generate();
        db.upsert_capture(&Capture::note("a", "b", stamp(&device)))
            .unwrap();
        db.upsert_capture(&Capture::note("b", "b", stamp(&device)))
            .unwrap();
        let mut shot = Capture::note("c", "b", stamp(&device));
        shot.kind = CaptureKind::Screenshot;
        db.upsert_capture(&shot).unwrap();
        let mut trashed = Capture::note("d", "b", stamp(&device));
        trashed.trashed_at = Some("2026-12-12T00:00:00".to_string());
        db.upsert_capture(&trashed).unwrap();

        assert_eq!(
            db.capture_kind_counts().unwrap(),
            vec![("note".to_string(), 2), ("screenshot".to_string(), 1)]
        );
    }

    #[test]
    fn search_finds_body_and_title_and_ignores_deleted() {
        let mut db = db();
        let device = DeviceId::generate();
        db.upsert_capture(&Capture::note(
            "Camera idea",
            "mural at 5th street",
            stamp(&device),
        ))
        .unwrap();
        db.upsert_capture(&Capture::note("Groceries", "milk", stamp(&device)))
            .unwrap();

        assert_eq!(db.search("mural", 10).unwrap().len(), 1);
        assert_eq!(db.search("camera", 10).unwrap().len(), 1);
        assert_eq!(db.search("street", 10).unwrap().len(), 1);
        assert!(db.search("   ", 10).unwrap().is_empty());
        assert!(db.search("zzz", 10).unwrap().is_empty());
    }

    #[test]
    fn v8_migration_backfills_expanded_fts_and_is_idempotent() {
        // Build a populated v8 database on a raw connection (migrations
        // 1..8 only), then migrate up through the store's own path.
        let conn = Connection::open_in_memory().unwrap();
        conn.pragma_update(None, "foreign_keys", "ON").unwrap();
        for (version, sql) in MIGRATIONS.iter().take(8) {
            conn.execute_batch(sql).unwrap();
            conn.pragma_update(None, "user_version", *version).unwrap();
        }
        let active = EntityId::new();
        let trashed = EntityId::new();
        let tombstoned = EntityId::new();
        conn.execute(
            "INSERT INTO captures (capture_id, source_id, kind, title, summary, body,
                                   transcript, image_caption, created_at, deleted, deleted_at)
             VALUES (?1, 'local', 'voice', 'Café plan', 'summary', 'body',
                     'espresso machine', 'lighthouse', '2026-12-01T10:00:00', 0, NULL)",
            params![active.to_string()],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO captures (capture_id, source_id, kind, title, summary, body,
                                   created_at, deleted, deleted_at)
             VALUES (?1, 'local', 'note', 'gone soon', '', '',
                     '2026-12-02T10:00:00', 0, '2026-12-03T10:00:00')",
            params![trashed.to_string()],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO captures (capture_id, source_id, kind, title, summary, body,
                                   created_at, deleted, deleted_at)
             VALUES (?1, 'local', 'note', 'dead row', '', '',
                     '2026-12-04T10:00:00', 1, NULL)",
            params![tombstoned.to_string()],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO capture_tags (capture_id, tag) VALUES (?1, 'gear')",
            params![active.to_string()],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO capture_tags (capture_id, tag) VALUES (?1, 'Crème')",
            params![active.to_string()],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO capture_links (capture_id, url, title, domain, position)
             VALUES (?1, 'https://docs.example.org/pipeline', 'Pipeline',
                     'docs.example.org', 0)",
            params![active.to_string()],
        )
        .unwrap();

        let db = Database::from_connection(conn).unwrap();
        assert_eq!(db.schema_version().unwrap(), 9);
        // Backfill covers active captures only: trashed/tombstoned stay out.
        let indexed: Vec<String> = {
            let mut stmt = db
                .conn
                .prepare("SELECT capture_id FROM captures_fts ORDER BY capture_id")
                .unwrap();
            stmt.query_map([], |row| row.get(0))
                .unwrap()
                .collect::<Result<Vec<_>, _>>()
                .unwrap()
        };
        assert_eq!(indexed, vec![active.to_string()]);
        // Expanded columns match: transcript, tags, image_caption, links.
        assert_eq!(db.search("espresso", 10).unwrap().len(), 1, "transcript");
        assert_eq!(db.search("gear", 10).unwrap().len(), 1, "tags");
        assert_eq!(
            db.search("lighthouse", 10).unwrap().len(),
            1,
            "image_caption"
        );
        assert_eq!(db.search("docs", 10).unwrap().len(), 1, "link domain");
        assert_eq!(db.search("pipeline", 10).unwrap().len(), 1, "link url");
        // Diacritic folding: "cafe" matches "Café" (title) and "Crème" (tag).
        assert_eq!(db.search("cafe", 10).unwrap().len(), 1);
        assert_eq!(db.search("creme", 10).unwrap().len(), 1);
        // Trashed/tombstoned rows never match.
        assert!(db.search("soon", 10).unwrap().is_empty());
        assert!(db.search("dead", 10).unwrap().is_empty());

        // Re-running the batch is idempotent, and reopening migrates
        // nothing while keeping the index intact.
        let migration9 = MIGRATIONS
            .iter()
            .find(|(version, _)| *version == 9)
            .unwrap()
            .1;
        db.conn.execute_batch(migration9).unwrap();
        assert_eq!(fts_row_count(&db), 1);
        let db = Database::from_connection(db.conn).unwrap();
        assert_eq!(db.schema_version().unwrap(), 9);
        assert_eq!(fts_row_count(&db), 1);
        assert_eq!(db.search("espresso", 10).unwrap().len(), 1);
    }

    #[test]
    fn fts_rows_track_trash_and_tombstone_transitions() {
        let device = DeviceId::generate();
        let mut db = db();
        let mut capture = Capture::note("Trail mix", "recipe", stamp(&device));
        db.upsert_capture(&capture).unwrap();
        assert_eq!(db.search("trail", 10).unwrap().len(), 1);

        // Trashed: the FTS row is removed until restore.
        capture.trashed_at = Some("2026-12-20T10:00:00".to_string());
        db.upsert_capture(&capture).unwrap();
        assert!(db.search("trail", 10).unwrap().is_empty());
        assert_eq!(fts_row_count(&db), 0);
        capture.trashed_at = None;
        db.upsert_capture(&capture).unwrap();
        assert_eq!(db.search("trail", 10).unwrap().len(), 1);

        // Tombstoned: same exclusion; clearing the stamp re-inserts.
        capture.stamp.deleted = true;
        db.upsert_capture(&capture).unwrap();
        assert!(db.search("trail", 10).unwrap().is_empty());
        assert_eq!(fts_row_count(&db), 0);
        capture.stamp.deleted = false;
        db.upsert_capture(&capture).unwrap();
        assert_eq!(db.search("trail", 10).unwrap().len(), 1);
    }

    #[test]
    fn capture_embeddings_cascade_and_delete_trigger_cleans_fts() {
        let device = DeviceId::generate();
        let mut db = db();
        let capture = Capture::note("blob", "body", stamp(&device));
        db.upsert_capture(&capture).unwrap();
        // Migration 0009 created the table (FK cascade) and its index.
        let table_sql: String = db
            .conn
            .query_row(
                "SELECT sql FROM sqlite_master
                  WHERE type = 'table' AND name = 'capture_embeddings'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert!(table_sql.contains("ON DELETE CASCADE"));
        assert_eq!(
            db.conn
                .query_row(
                    "SELECT COUNT(*) FROM sqlite_master
                      WHERE type = 'index' AND name = 'idx_capture_embeddings_model'",
                    [],
                    |row| row.get::<_, i64>(0),
                )
                .unwrap(),
            1
        );
        db.conn
            .execute(
                "INSERT INTO capture_embeddings (capture_id, model_id, content_hash, dims, vec)
                 VALUES (?1, 'embed-test', 'hash', 2, ?2)",
                params![capture.id.to_string(), vec![0u8; 8]],
            )
            .unwrap();
        // Hard delete cascades the embedding row away, and the surviving
        // AFTER DELETE trigger cleans the FTS row.
        db.conn
            .execute(
                "DELETE FROM captures WHERE capture_id = ?1",
                params![capture.id.to_string()],
            )
            .unwrap();
        assert_eq!(
            db.conn
                .query_row("SELECT COUNT(*) FROM capture_embeddings", [], |row| row
                    .get::<_, i64>(0),)
                .unwrap(),
            0
        );
        assert_eq!(fts_row_count(&db), 0);
    }

    #[test]
    fn search_tasks_matches_tokens_case_insensitively_and_escapes_wildcards() {
        let mut db = db();
        let device = DeviceId::generate();
        let task = |title: &str, due_label: &str, deleted: bool| Task {
            id: EntityId::new(),
            source_id: "local".to_string(),
            title: title.to_string(),
            due_at: None,
            due_label: due_label.to_string(),
            status: TaskStatus::Upcoming,
            capture_id: None,
            stamp: SyncStamp {
                hlc: Hlc::new(100, 0),
                device: device.clone(),
                deleted,
            },
        };
        db.upsert_task(&task("Buy Milk", "today", false)).unwrap();
        db.upsert_task(&task("Fix the bug", "tomorrow", false))
            .unwrap();
        db.upsert_task(&task("Deep work session", "next week", false))
            .unwrap();
        db.upsert_task(&task("50% off shoes", "someday", false))
            .unwrap();
        db.upsert_task(&task("cat_dog toy", "today", false))
            .unwrap();
        db.upsert_task(&task("gone task", "today", true)).unwrap();

        // Multi-token AND across title/due_label, case-insensitive.
        let hits = db.search_tasks("buy milk", 10).unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].title, "Buy Milk");
        assert_eq!(db.search_tasks("MILK", 10).unwrap().len(), 1);
        // Due-label tokens match too ("tomorrow" appears only there).
        assert_eq!(db.search_tasks("tomorrow", 10).unwrap().len(), 1);
        assert_eq!(db.search_tasks("deep session", 10).unwrap().len(), 1);
        // Blank query matches nothing.
        assert!(db.search_tasks("   ", 10).unwrap().is_empty());
        // Wildcards in the query stay literal: "%" matches only the
        // task that really contains "50% off".
        assert_eq!(db.search_tasks("50% off", 10).unwrap().len(), 1);
        assert_eq!(db.search_tasks("%", 10).unwrap().len(), 1);
        // "_" is literal, not a single-char wildcard.
        assert_eq!(db.search_tasks("cat_dog", 10).unwrap().len(), 1);
        // Tombstoned tasks never match.
        assert!(db.search_tasks("gone", 10).unwrap().is_empty());
        // Limit caps the result count.
        assert_eq!(db.search_tasks("today", 1).unwrap().len(), 1);
    }

    #[test]
    fn has_active_asset_gates_on_trash_and_tombstones() {
        let mut db = db();
        let device = DeviceId::generate();
        let mut active = Capture::screenshot("shot", "aaaabbbb", stamp(&device));
        active.image_asset =
            Some("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string());
        db.upsert_capture(&active).unwrap();
        assert!(
            db.has_active_asset(active.image_asset.as_ref().unwrap())
                .unwrap()
        );

        // Trashed capture: hidden from the gate, but the old refcount
        // helper still sees it (blob-replacement GC semantics unchanged).
        let mut trashed = Capture::screenshot("old", "old", stamp(&device));
        let trashed_hash =
            "1123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string();
        trashed.image_asset = Some(trashed_hash.clone());
        trashed.trashed_at = Some("2026-12-20T10:00:00".to_string());
        db.upsert_capture(&trashed).unwrap();
        assert!(!db.has_active_asset(&trashed_hash).unwrap());
        assert_eq!(db.captures_with_image_asset(&trashed_hash).unwrap(), 1);

        // Tombstoned capture: neither the gate nor the refcount sees it.
        let mut tombstoned = Capture::note("dead", "dead", stamp(&device));
        let tombstoned_hash =
            "2123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string();
        tombstoned.audio_asset = Some(tombstoned_hash.clone());
        tombstoned.stamp.deleted = true;
        db.upsert_capture(&tombstoned).unwrap();
        assert!(!db.has_active_asset(&tombstoned_hash).unwrap());
        assert_eq!(db.captures_with_audio_asset(&tombstoned_hash).unwrap(), 0);

        // Unreferenced hash.
        assert!(
            !db.has_active_asset(
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
            )
            .unwrap()
        );
    }

    #[test]
    fn events_append_once_and_page_in_order() {
        let mut db = db();
        let vault = crate::crypto::VaultKey::generate();
        let device = DeviceId::generate();
        let capture = Capture::note("a", "b", stamp(&device));
        let event = SyncEvent::capture_upsert(&vault, &capture).unwrap();

        let seq_one = db.append_event(&event).unwrap();
        let _ = db.append_event(&event).unwrap();
        assert_eq!(db.last_event_seq().unwrap(), seq_one);

        let events = db.events_since(0, 50).unwrap();
        assert_eq!(events.len(), 1);
        let decoded: Capture = events[0].open(&vault).unwrap();
        assert_eq!(decoded.title, "a");
        assert_eq!(db.event_seq(&event.event_id).unwrap(), Some(seq_one));
        assert_eq!(db.event_seq(&EntityId::new()).unwrap(), None);
    }

    #[test]
    fn events_since_except_skips_peer_authored_rows() {
        let mut db = db();
        let vault = crate::crypto::VaultKey::generate();
        let mine = DeviceId::generate();
        let theirs = DeviceId::generate();
        for (device, title) in [(&mine, "mine A"), (&theirs, "theirs"), (&mine, "mine B")] {
            let capture = Capture::note(title, "b", stamp(device));
            let event = SyncEvent::capture_upsert(&vault, &capture).unwrap();
            db.append_event(&event).unwrap();
        }
        assert_eq!(db.events_since(0, 10).unwrap().len(), 3);
        let outbound = db.events_since_except(0, &theirs, 10).unwrap();
        assert_eq!(outbound.len(), 2, "the peer's own rows never page back");
        assert!(outbound.iter().all(|e| e.device_id == mine));
        assert_eq!(db.events_since_except(2, &theirs, 10).unwrap().len(), 1);
    }

    #[test]
    fn device_and_meta_rows_upsert() {
        let mut db = db();
        let device = DeviceId::generate();
        db.upsert_device(&device, "Pixel 8", &[7u8; 32], Some("node"), None)
            .unwrap();
        db.upsert_device(&device, "Pixel 8a", &[7u8; 32], Some("node"), None)
            .unwrap();
        db.set_meta("device_label", "Pixel 8a").unwrap();
        assert_eq!(
            db.meta("device_label").unwrap().as_deref(),
            Some("Pixel 8a")
        );
    }
}
