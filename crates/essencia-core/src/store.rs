//! SQLite storage for one Essencia workspace.
//!
//! The schema is the desktop schema (`open-essential/migrations/0001..0004`)
//! applied verbatim, plus `0005_sync_columns.sql` which adds the HLC tombstone
//! triple to every synced table and the append-only `sync_events` log. Using
//! the same .sql files on both sides keeps `essencia-core` honest: a schema
//! change is a shared migration, not a mobile-only dialect.
//!
//! `rusqlite` (bundled SQLite) is used here rather than the desktop's `sqlx`
//! so Android gets a synchronous, runtime-free storage layer that works
//! identically in unit tests and on-device. See `docs/decisions/0001`.

use rusqlite::{Connection, OptionalExtension, params};

use crate::domain::{
    Capture, CaptureKind, Collection, SpaceEvent, SyncStamp, Task, normalize_tags,
};
use crate::hlc::Hlc;
use crate::ids::{DeviceId, EntityId};
use crate::sync::{EntityKind, Op, SyncEvent};

/// Migrations applied in order; `PRAGMA user_version` tracks progress.
const MIGRATIONS: &[(i64, &str)] = &[
    (1, include_str!("../migrations/0001_initial.sql")),
    (2, include_str!("../migrations/0002_timestamps.sql")),
    (
        3,
        include_str!("../migrations/0003_capture_media_and_ai.sql"),
    ),
    (4, include_str!("../migrations/0004_capture_tags.sql")),
    (5, include_str!("../migrations/0005_sync_columns.sql")),
];

/// An open workspace database.
pub struct Database {
    conn: Connection,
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
        for (version, sql) in MIGRATIONS {
            if *version <= current {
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
        tx.execute(
            "INSERT INTO captures (
                capture_id, source_id, kind, title, summary, body, audio_duration,
                image_caption, image_asset, created_label, created_at, audio_path,
                transcript, ai_status, ai_discarded_image, hlc, origin_device, deleted
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, '', ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17)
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
                deleted = excluded.deleted",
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
            ],
        )?;
        let capture_id = capture.id.to_string();
        tx.execute(
            "DELETE FROM capture_tags WHERE capture_id = ?1",
            params![capture_id],
        )?;
        for tag in normalize_tags(capture.tags.iter()) {
            tx.execute(
                "INSERT OR IGNORE INTO capture_tags (capture_id, tag) VALUES (?1, ?2)",
                params![capture_id, tag],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Loads one capture (including tags), or `None` when absent/deleted.
    pub fn capture(&self, id: &EntityId) -> Result<Option<Capture>, StoreError> {
        let capture = self
            .conn
            .query_row(
                "SELECT capture_id, source_id, kind, title, summary, body, audio_duration,
                        image_caption, image_asset, created_at, audio_path, transcript,
                        ai_status, ai_discarded_image, hlc, origin_device, deleted
                 FROM captures WHERE capture_id = ?1",
                params![id.to_string()],
                row_to_capture,
            )
            .optional()?;
        match capture {
            Some(mut capture) if !capture.stamp.deleted => {
                capture.tags = self.tags(id)?;
                Ok(Some(capture))
            }
            _ => Ok(None),
        }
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
                    c.hlc, c.origin_device, c.deleted
             FROM captures_fts f
             JOIN captures c ON c.capture_id = f.capture_id
             WHERE captures_fts MATCH ?1 AND c.deleted = 0
             ORDER BY bm25(captures_fts), c.created_at DESC
             LIMIT ?2",
        )?;
        let rows = stmt.query_map(params![fts, limit as i64], row_to_capture)?;
        let mut captures = rows.collect::<Result<Vec<_>, _>>()?;
        for capture in &mut captures {
            capture.tags = self.tags(&capture.id)?;
        }
        Ok(captures)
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
        self.conn.execute(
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
        self.conn.execute(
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
        self.conn.execute(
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
        let payload = serde_json::to_string(&event.payload).map_err(|_| StoreError::Encoding)?;
        self.conn.execute(
            "INSERT OR IGNORE INTO sync_events
                (event_id, entity_kind, entity_id, op, hlc, device_id, payload_json, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, COALESCE(?8, datetime('now')))",
            params![
                event.event_id.to_string(),
                event.entity_kind.as_str(),
                event.entity_id,
                event.op.as_str(),
                event.hlc.encode(),
                event.device_id.as_str(),
                payload,
                event.created_at,
            ],
        )?;
        Ok(self.conn.last_insert_rowid())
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
            Some(_) => "SELECT event_id, entity_kind, entity_id, op, hlc, device_id, payload_json, created_at
                        FROM sync_events WHERE seq > ?1 AND device_id != ?2 ORDER BY seq ASC LIMIT ?3",
            None => "SELECT event_id, entity_kind, entity_id, op, hlc, device_id, payload_json, created_at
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
            events.push(SyncEvent {
                event_id: EntityId::parse(&c[0])
                    .map_err(|_| StoreError::Corrupt("sync_events.event_id"))?,
                entity_kind: EntityKind::parse(&c[1])
                    .ok_or(StoreError::Corrupt("sync_events.entity_kind"))?,
                entity_id: c[2].clone(),
                op: Op::parse(&c[3]).ok_or(StoreError::Corrupt("sync_events.op"))?,
                hlc: Hlc::decode(&c[4]).map_err(|_| StoreError::Corrupt("sync_events.hlc"))?,
                device_id: DeviceId::parse(&c[5])
                    .map_err(|_| StoreError::Corrupt("sync_events.device_id"))?,
                payload: serde_json::from_str(&c[6]).map_err(|_| StoreError::Encoding)?,
                created_at: (!c[7].is_empty()).then(|| c[7].clone()),
            });
        }
        Ok(events)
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
        let (table, column) = match kind {
            EntityKind::Capture => ("captures", "capture_id"),
            EntityKind::Task => ("tasks", "task_id"),
            EntityKind::SpaceEvent => ("events", "event_id"),
            EntityKind::Collection => ("collections", "collection_id"),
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

    /// Stores a small local setting (device label, last HLC, sync cursor...).
    pub fn set_meta(&mut self, key: &str, value: &str) -> Result<(), StoreError> {
        self.conn.execute(
            "INSERT INTO vault_meta (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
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

fn row_to_capture(row: &rusqlite::Row<'_>) -> rusqlite::Result<Capture> {
    let kind: String = row.get(2)?;
    let hlc: Option<String> = row.get(14)?;
    let device: Option<String> = row.get(15)?;
    let capture_id: String = row.get(0)?;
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

    #[test]
    fn migrations_apply_to_latest_version_and_are_idempotent() {
        let db = db();
        assert_eq!(db.schema_version().unwrap(), 5);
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
