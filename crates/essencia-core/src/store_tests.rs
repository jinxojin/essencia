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
    assert_eq!(db.schema_version().unwrap(), 10);
    assert!(db.meta("device_id").unwrap().is_none());
}

/// Unique on-disk path for one test (no `tempfile` dev-dependency:
/// `std::env::temp_dir` + pid + random id is enough). The caller
/// removes the parent directory when done.
fn temp_db_path(test_name: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "essencia-store-test-{test_name}-{}-{}",
        std::process::id(),
        EntityId::new()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir.join("vault.db")
}

fn column_exists(conn: &Connection, table: &str, column: &str) -> bool {
    conn.query_row(
        "SELECT COUNT(*) FROM pragma_table_info(?1) WHERE name = ?2",
        params![table, column],
        |row| row.get::<_, i64>(0),
    )
    .unwrap()
        > 0
}

#[test]
fn on_disk_open_close_reopen_is_idempotent_in_wal_with_busy_timeout() {
    let path = temp_db_path("reopen");
    let device = DeviceId::generate();
    let capture = Capture::note("Persisted", "across reopen", stamp(&device));
    {
        let mut db = Database::open(&path).unwrap();
        assert_eq!(db.schema_version().unwrap(), 10);
        let journal_mode: String = db
            .conn
            .query_row("PRAGMA journal_mode", [], |row| row.get(0))
            .unwrap();
        assert_eq!(journal_mode, "wal");
        let busy_timeout: i64 = db
            .conn
            .query_row("PRAGMA busy_timeout", [], |row| row.get(0))
            .unwrap();
        assert_eq!(busy_timeout, 5000);
        db.upsert_capture(&capture).unwrap();
    }
    // Reopen: no migration re-runs, pragmas are re-applied, data stays.
    let db = Database::open(&path).unwrap();
    assert_eq!(db.schema_version().unwrap(), 10);
    let busy_timeout: i64 = db
        .conn
        .query_row("PRAGMA busy_timeout", [], |row| row.get(0))
        .unwrap();
    assert_eq!(busy_timeout, 5000);
    let loaded = db.capture(&capture.id).unwrap().unwrap();
    assert_eq!(loaded.title, "Persisted");
    drop(db);
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
}

#[test]
fn failed_migration_batch_rolls_back_and_next_open_succeeds() {
    let path = temp_db_path("migration-rollback");
    drop(Database::open(&path).unwrap());

    // Simulate a migration that dies mid-batch: the CREATE lands,
    // then a later statement fails. Both the DDL and the version
    // stamp must roll back together.
    let mut conn = Connection::open(&path).unwrap();
    let result = Database::apply_migration(
        &mut conn,
        11,
        "CREATE TABLE migration_probe (id INTEGER);
         INSERT INTO table_that_does_not_exist VALUES (1);",
    );
    assert!(result.is_err(), "failing batch must surface an error");
    let user_version: i64 = conn
        .query_row("PRAGMA user_version", [], |row| row.get(0))
        .unwrap();
    assert_eq!(user_version, 10, "version stamp rolled back");
    let probe_tables: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'migration_probe'",
            [],
            |row| row.get(0),
        )
        .unwrap();
    assert_eq!(probe_tables, 0, "partial DDL rolled back");
    drop(conn);

    // The vault is not wedged: a normal open still succeeds.
    let db = Database::open(&path).unwrap();
    assert_eq!(db.schema_version().unwrap(), 10);
    drop(db);
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
}

#[test]
fn newer_schema_version_is_rejected_without_touching_the_database() {
    let conn = Connection::open_in_memory().unwrap();
    conn.pragma_update(None, "user_version", 99).unwrap();
    let result = Database::from_connection(conn);
    assert!(
        matches!(
            result,
            Err(StoreError::UnsupportedSchemaVersion {
                found: 99,
                supported: 10
            })
        ),
        "downgrade must fail with the dedicated error"
    );
}

/// Builds a pre-renumbering legacy database: migrations 0001–0004,
/// then the old sync migration (then numbered 0005, now 0008)
/// *without* the dual-stamp/audio columns that postdate it, stamped
/// `user_version = 5`. With `partial`, only `captures.ai_hlc` of the
/// fix-up set is present — the state the old all-or-nothing fix-up
/// (keyed on that one column) could never repair.
fn legacy_v5_connection(partial: bool) -> Connection {
    let conn = Connection::open_in_memory().unwrap();
    conn.pragma_update(None, "foreign_keys", "ON").unwrap();
    for (_, sql) in MIGRATIONS.iter().take(4) {
        conn.execute_batch(sql).unwrap();
    }
    conn.execute_batch(
        "ALTER TABLE captures ADD COLUMN hlc TEXT;
         ALTER TABLE captures ADD COLUMN origin_device TEXT;
         ALTER TABLE captures ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
         ALTER TABLE tasks ADD COLUMN hlc TEXT;
         ALTER TABLE tasks ADD COLUMN origin_device TEXT;
         ALTER TABLE tasks ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
         ALTER TABLE events ADD COLUMN hlc TEXT;
         ALTER TABLE events ADD COLUMN origin_device TEXT;
         ALTER TABLE events ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
         ALTER TABLE collections ADD COLUMN hlc TEXT;
         ALTER TABLE collections ADD COLUMN origin_device TEXT;
         ALTER TABLE collections ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
         CREATE TABLE sync_events (
             seq INTEGER PRIMARY KEY AUTOINCREMENT,
             event_id TEXT NOT NULL UNIQUE,
             entity_kind TEXT NOT NULL
                 CHECK (entity_kind IN ('capture', 'task', 'event', 'collection')),
             entity_id TEXT NOT NULL,
             op TEXT NOT NULL CHECK (op IN ('upsert', 'delete')),
             hlc TEXT NOT NULL,
             device_id TEXT NOT NULL,
             payload_json TEXT NOT NULL,
             created_at TEXT NOT NULL DEFAULT (datetime('now'))
         );
         CREATE TABLE paired_devices (
             device_id TEXT PRIMARY KEY,
             label TEXT NOT NULL DEFAULT '',
             x25519_public BLOB NOT NULL,
             node_id TEXT,
             server_url TEXT,
             paired_at TEXT NOT NULL DEFAULT (datetime('now')),
             last_seen_hlc TEXT
         );
         CREATE TABLE vault_meta (
             key TEXT PRIMARY KEY,
             value TEXT NOT NULL
         );",
    )
    .unwrap();
    if partial {
        conn.execute_batch("ALTER TABLE captures ADD COLUMN ai_hlc TEXT")
            .unwrap();
    }
    conn.execute(
        "INSERT INTO captures (capture_id, source_id, kind, title, summary, body, created_at)
         VALUES (?1, 'local', 'note', 'Legacy note', '', 'from before', '2026-12-01T10:00:00')",
        params![EntityId::new().to_string()],
    )
    .unwrap();
    conn.pragma_update(None, "user_version", 5).unwrap();
    conn
}

#[test]
fn legacy_v5_sync_database_gains_every_missing_column() {
    for partial in [false, true] {
        let db = Database::from_connection(legacy_v5_connection(partial)).unwrap();
        assert_eq!(db.schema_version().unwrap(), 10, "partial={partial}");
        for (table, column) in [
            ("captures", "ai_hlc"),
            ("captures", "ai_origin_device"),
            ("captures", "audio_asset"),
            ("sync_events", "ai_hlc"),
            ("sync_events", "ai_device"),
        ] {
            assert!(
                column_exists(&db.conn, table, column),
                "{table}.{column} missing after fix-up (partial={partial})"
            );
        }
        // The pre-existing row survives and is searchable (0009 ran).
        assert_eq!(db.list_captures(10).unwrap().len(), 1, "partial={partial}");
        assert_eq!(
            db.search("Legacy", 10).unwrap().len(),
            1,
            "partial={partial}"
        );
    }
}

/// Ids of the rows seeded into the v9 fixture vault.
struct V9Seed {
    device: DeviceId,
    note: EntityId,
    voice: EntityId,
    trashed: EntityId,
    tombstone: EntityId,
    task: EntityId,
    event: EntityId,
    collection: EntityId,
}

/// Builds a vault exactly as v0.7.1 left it: migrations 0001–0009
/// (byte-identical in v0.7.1 and current HEAD; 0010 is the only
/// schema delta since) stamped `user_version = 9`, with the
/// representative rows a real vault carries — an AI-enriched note
/// with tags/link/collection membership, a pre-diarisation voice
/// tape, a trashed capture, a sync tombstone, a linked task, an
/// event, a sync log entry, a paired device, vault meta and a
/// local embedding. FTS rows are seeded by hand because at v9 the
/// index is maintained transactionally by the store, not triggers.
fn seed_v9_vault(path: &std::path::Path) -> V9Seed {
    let conn = Connection::open(path).unwrap();
    conn.pragma_update(None, "foreign_keys", "ON").unwrap();
    for (version, sql) in MIGRATIONS.iter().take_while(|(v, _)| *v <= 9) {
        conn.execute_batch(sql).unwrap();
        conn.pragma_update(None, "user_version", version).unwrap();
    }

    let seed = V9Seed {
        device: DeviceId::generate(),
        note: EntityId::new(),
        voice: EntityId::new(),
        trashed: EntityId::new(),
        tombstone: EntityId::new(),
        task: EntityId::new(),
        event: EntityId::new(),
        collection: EntityId::new(),
    };
    let device = seed.device.to_string();
    let hlc = Hlc::new(1_700_000_000_000, 3).encode();
    let ai_hlc = Hlc::new(1_700_000_060_000, 0).encode();

    conn.execute(
        "INSERT INTO captures (capture_id, source_id, kind, title, summary, body,
             created_at, ai_status, hlc, origin_device, ai_hlc, ai_origin_device)
         VALUES (?1, 'local', 'note', 'Upgrade note', 'seeded summary',
             'seeded before tape speakers', '2026-12-20T09:00:00', 'done',
             ?2, ?3, ?4, ?3)",
        params![seed.note.to_string(), hlc, device, ai_hlc],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO captures (capture_id, source_id, kind, title, body,
             audio_duration, audio_path, transcript, created_at, ai_status,
             hlc, origin_device, audio_asset)
         VALUES (?1, 'local', 'voice', 'Tape before speakers', '',
             '0:42', '/vault/audio/tape.wav', 'hello from the tape',
             '2026-12-20T10:00:00', 'done', ?2, ?3, 'audio-hash-1')",
        params![seed.voice.to_string(), hlc, device],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO captures (capture_id, source_id, kind, title, body,
             created_at, hlc, origin_device, deleted_at)
         VALUES (?1, 'local', 'note', 'In the trash', 'restore me',
             '2026-12-19T09:00:00', ?2, ?3, '2026-12-21T09:00:00')",
        params![seed.trashed.to_string(), hlc, device],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO captures (capture_id, source_id, kind, title, body,
             created_at, hlc, origin_device, deleted)
         VALUES (?1, 'local', 'note', 'Tombstone', 'deleted on a peer',
             '2026-12-18T09:00:00', ?2, ?3, 1)",
        params![seed.tombstone.to_string(), hlc, device],
    )
    .unwrap();
    for tag in ["upgrade", "migration"] {
        conn.execute(
            "INSERT INTO capture_tags (capture_id, tag) VALUES (?1, ?2)",
            params![seed.note.to_string(), tag],
        )
        .unwrap();
    }
    conn.execute(
        "INSERT INTO capture_links (capture_id, url, title, domain, position)
         VALUES (?1, 'https://example.com/upgrade', 'Upgrade', 'example.com', 0)",
        params![seed.note.to_string()],
    )
    .unwrap();
    // Active captures only, mirroring the v9 search visibility rule.
    conn.execute(
        "INSERT INTO captures_fts (capture_id, title, summary, body, transcript,
             image_caption, tags, links)
         VALUES (?1, 'Upgrade note', 'seeded summary',
             'seeded before tape speakers', '', '', 'migration upgrade',
             'https://example.com/upgrade Upgrade example.com')",
        params![seed.note.to_string()],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO captures_fts (capture_id, title, summary, body, transcript,
             image_caption, tags, links)
         VALUES (?1, 'Tape before speakers', '', '', 'hello from the tape',
             '', '', '')",
        params![seed.voice.to_string()],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO capture_embeddings (capture_id, model_id, content_hash, dims, vec)
         VALUES (?1, 'seed-model', 'hash-1', 2, ?2)",
        params![seed.note.to_string(), vec![0u8; 8]],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO tasks (task_id, source_id, title, due_at, status,
             capture_id, hlc, origin_device)
         VALUES (?1, 'local', 'Verify the upgrade', '2026-12-22T09:00:00',
             'upcoming', ?2, ?3, ?4)",
        params![seed.task.to_string(), seed.note.to_string(), hlc, device],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO events (event_id, source_id, title, time_label, location,
             hlc, origin_device)
         VALUES (?1, 'local', 'Release day', 'Fri 09:00', 'Desk', ?2, ?3)",
        params![seed.event.to_string(), hlc, device],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO collections (collection_id, source_id, name, kind,
             hlc, origin_device)
         VALUES (?1, 'local', 'Upgrades', 'manual', ?2, ?3)",
        params![seed.collection.to_string(), hlc, device],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO collection_captures (collection_id, capture_id) VALUES (?1, ?2)",
        params![seed.collection.to_string(), seed.note.to_string()],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO sync_events (event_id, entity_kind, entity_id, op, hlc,
             device_id, payload_json)
         VALUES (?1, 'capture', ?2, 'upsert', ?3, ?4, '{\"sealed\":true}')",
        params![
            EntityId::new().to_string(),
            seed.note.to_string(),
            hlc,
            device
        ],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO paired_devices (device_id, label, x25519_public)
         VALUES (?1, 'Desktop', ?2)",
        params![DeviceId::generate().to_string(), vec![7u8; 32]],
    )
    .unwrap();
    conn.execute(
        "INSERT INTO vault_meta (key, value) VALUES ('device_label', 'Pixel')",
        [],
    )
    .unwrap();
    seed
}

fn table_exists(conn: &Connection, table: &str) -> bool {
    conn.query_row(
        "SELECT COUNT(*) FROM sqlite_master WHERE type IN ('table', 'index') AND name = ?1",
        params![table],
        |row| row.get::<_, i64>(0),
    )
    .unwrap()
        > 0
}

#[test]
fn v9_vault_upgrades_to_v10_with_data_intact_and_reopens_idempotently() {
    let path = temp_db_path("v9-to-v10-upgrade");
    let seed = seed_v9_vault(&path);

    // The fixture really is a pre-0010 vault.
    {
        let conn = Connection::open(&path).unwrap();
        let user_version: i64 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .unwrap();
        assert_eq!(user_version, 9);
        assert!(!table_exists(&conn, "speaker_profiles"));
        assert!(!table_exists(&conn, "tape_segments"));
    }

    // First open with the current store runs only migration 0010.
    {
        let db = Database::open(&path).unwrap();
        assert_eq!(db.schema_version().unwrap(), 10);
        for object in [
            "speaker_profiles",
            "tape_segments",
            "idx_speaker_profiles_active",
            "idx_tape_segments_capture_cluster",
        ] {
            assert!(table_exists(&db.conn, object), "{object} missing at v10");
        }
        for table in ["speaker_profiles", "tape_segments"] {
            let count: i64 = db
                .conn
                .query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |row| {
                    row.get(0)
                })
                .unwrap();
            assert_eq!(count, 0, "{table} starts empty");
        }

        // Seeded captures survive with stamps, tags, links, membership.
        let note = db.capture(&seed.note).unwrap().unwrap();
        assert_eq!(note.title, "Upgrade note");
        assert_eq!(note.body, "seeded before tape speakers");
        assert_eq!(note.tags, vec!["upgrade", "migration"]);
        assert_eq!(note.links.len(), 1);
        assert_eq!(note.links[0].url, "https://example.com/upgrade");
        assert_eq!(note.collection_ids, vec![seed.collection.clone()]);
        assert_eq!(note.stamp.device, seed.device);
        assert_eq!(note.ai_stamp.device, seed.device);
        let voice = db.capture(&seed.voice).unwrap().unwrap();
        assert_eq!(voice.transcript.as_deref(), Some("hello from the tape"));
        assert_eq!(voice.audio_asset.as_deref(), Some("audio-hash-1"));
        // Trash and tombstone states are preserved, not resurrected.
        let trashed = db.capture_raw(&seed.trashed).unwrap().unwrap();
        assert_eq!(trashed.trashed_at.as_deref(), Some("2026-12-21T09:00:00"));
        assert!(db.capture(&seed.tombstone).unwrap().is_none());
        assert!(
            db.capture_raw(&seed.tombstone)
                .unwrap()
                .unwrap()
                .stamp
                .deleted
        );
        assert_eq!(db.list_captures(10).unwrap().len(), 2);
        // The v9 FTS index still answers after the upgrade.
        assert_eq!(db.search("seeded", 10).unwrap().len(), 1);
        assert_eq!(db.search("tape", 10).unwrap().len(), 2);

        // Task, event, collection, sync log, pairing, meta, embedding.
        let tasks = db.list_tasks(10).unwrap();
        assert_eq!(tasks.len(), 1);
        assert_eq!(tasks[0].id, seed.task);
        assert_eq!(tasks[0].capture_id.as_ref(), Some(&seed.note));
        let events = db.list_space_events(10).unwrap();
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].id, seed.event);
        let collections = db.list_collections(10).unwrap();
        assert_eq!(collections.len(), 1);
        assert_eq!(collections[0].id, seed.collection);
        assert_eq!(db.event_count().unwrap(), 1);
        assert_eq!(db.meta("device_label").unwrap().as_deref(), Some("Pixel"));
        for table in ["paired_devices", "capture_embeddings"] {
            let count: i64 = db
                .conn
                .query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |row| {
                    row.get(0)
                })
                .unwrap();
            assert_eq!(count, 1, "{table} row lost in upgrade");
        }

        // The new tables are usable against the pre-existing tape:
        // a Voice ID profile plus a segment referencing the v9 capture.
        db.conn
            .execute(
                "INSERT INTO speaker_profiles (id, display_name, is_self, embedding_blob)
                 VALUES ('profile-1', 'Me', 1, ?1)",
                params![vec![1u8; 16]],
            )
            .unwrap();
        db.conn
            .execute(
                "INSERT INTO tape_segments (capture_id, seq, start_ms, end_ms,
                     cluster_id, speaker_profile_id, speaker_label, text)
                 VALUES (?1, 0, 0, 42000, 0, 'profile-1', 'Me', 'hello from the tape')",
                params![seed.voice.to_string()],
            )
            .unwrap();
    }

    // Reopen: no migration re-runs and nothing is duplicated or lost.
    let db = Database::open(&path).unwrap();
    assert_eq!(db.schema_version().unwrap(), 10);
    assert_eq!(db.list_captures(10).unwrap().len(), 2);
    assert_eq!(
        db.capture(&seed.note).unwrap().unwrap().title,
        "Upgrade note"
    );
    for table in ["speaker_profiles", "tape_segments", "sync_events"] {
        let count: i64 = db
            .conn
            .query_row(&format!("SELECT COUNT(*) FROM {table}"), [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(count, 1, "{table} changed across reopen");
    }
    drop(db);
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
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
fn tag_counts_cover_active_captures_only() {
    let mut db = db();
    let device = DeviceId::generate();
    let mut meeting = Capture::note("standup", "b", stamp(&device));
    meeting.tags = vec!["meeting".to_string()];
    db.upsert_capture(&meeting).unwrap();
    let mut plain = Capture::note("groceries", "b", stamp(&device));
    plain.tags = vec!["errands".to_string()];
    db.upsert_capture(&plain).unwrap();
    let mut trashed = Capture::note("old", "b", stamp(&device));
    trashed.tags = vec!["meeting".to_string()];
    trashed.trashed_at = Some("2026-12-12T00:00:00".to_string());
    db.upsert_capture(&trashed).unwrap();

    // Case-insensitive lookup (the client filter is ignoreCase) and
    // trashed captures excluded, matching capture_kind_counts.
    assert_eq!(db.count_captures_with_tag("meeting").unwrap(), 1);
    assert_eq!(db.count_captures_with_tag("MEETING").unwrap(), 1);
    assert_eq!(db.count_captures_with_tag("errands").unwrap(), 1);
    assert_eq!(db.count_captures_with_tag("nope").unwrap(), 0);

    // The Tape Mode read-compat count (slice 1): the canonical `tape`
    // and the legacy `meeting` spellings both match, case-insensitively,
    // and a capture carrying both still counts once.
    let mut canonical = Capture::note("tape note", "b", stamp(&device));
    canonical.tags = vec!["tape".to_string()];
    db.upsert_capture(&canonical).unwrap();
    let mut both = Capture::note("both spellings", "b", stamp(&device));
    both.tags = vec!["tape".to_string(), "meeting".to_string()];
    db.upsert_capture(&both).unwrap();
    assert_eq!(
        db.count_captures_with_tags(&["tape", "meeting"]).unwrap(),
        3
    );
    assert_eq!(
        db.count_captures_with_tags(&["TAPE", "Meeting"]).unwrap(),
        3
    );
    assert_eq!(db.count_captures_with_tags(&["tape"]).unwrap(), 2);
    assert_eq!(db.count_captures_with_tags(&["meeting"]).unwrap(), 2);
    assert_eq!(db.count_captures_with_tags(&[]).unwrap(), 0);
    assert_eq!(db.count_captures_with_tags(&["nope"]).unwrap(), 0);

    // Unicode (non-ASCII) case folding matches in Rust, not SQLite's
    // ASCII-only LOWER().
    let mut cyrillic = Capture::note("заметка", "b", stamp(&device));
    cyrillic.tags = vec!["Привет".to_string()];
    db.upsert_capture(&cyrillic).unwrap();
    assert_eq!(db.count_captures_with_tag("привет").unwrap(), 1);
    assert_eq!(db.count_captures_with_tag("ПРИВЕТ").unwrap(), 1);
    assert_eq!(db.count_captures_with_tag("ПриВет").unwrap(), 1);
    assert_eq!(db.count_captures_with_tags(&["ПРИВЕТ"]).unwrap(), 1);
    assert_eq!(db.count_captures_with_tag("другое").unwrap(), 0);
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
    assert_eq!(db.schema_version().unwrap(), 10);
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
    assert_eq!(db.schema_version().unwrap(), 10);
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
    db.upsert_task(&task("Купить Молоко", "Завтра", false))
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
    // Unicode (non-ASCII) case folding matches in Rust, not SQLite's
    // ASCII-only LOWER().
    assert_eq!(db.search_tasks("купить молоко", 10).unwrap().len(), 1);
    assert_eq!(db.search_tasks("МОЛОКО", 10).unwrap().len(), 1);
    assert_eq!(db.search_tasks("завтра", 10).unwrap().len(), 1);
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
        !db.has_active_asset("ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff")
            .unwrap()
    );
}

#[test]
fn event_count_tracks_the_log() {
    let mut db = db();
    let vault = crate::crypto::VaultKey::generate();
    let device = DeviceId::generate();
    let capture = Capture::note("a", "b", stamp(&device));
    let event = SyncEvent::capture_upsert(&vault, &capture).unwrap();

    assert_eq!(db.event_count().unwrap(), 0);
    db.append_event(&event).unwrap();
    assert_eq!(db.event_count().unwrap(), 1);
    // Re-appending the same event id is ignored, so the count stays put.
    db.append_event(&event).unwrap();
    assert_eq!(db.event_count().unwrap(), 1);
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

#[test]
fn search_punctuation_only_queries_return_empty_not_fts_errors() {
    // T29: tokens with zero alphanumeric characters are dropped; when
    // none survive, search is empty — never an FTS5 syntax error.
    let mut db = db();
    let device = DeviceId::generate();
    db.upsert_capture(&Capture::note(
        "Dentist visit",
        "near the clinic, foo included",
        stamp(&device),
    ))
    .unwrap();
    db.upsert_capture(&Capture::note(
        "title foo",
        "column syntax notes",
        stamp(&device),
    ))
    .unwrap();

    for query in ["!!!", "—", "🔥", "*", "\"!!!\"", "!!! — 🔥"] {
        assert_eq!(fts_query(query), None, "query {query:?}");
        assert!(
            db.search(query, 10).unwrap().is_empty(),
            "query {query:?} must be empty, not an error"
        );
        assert!(
            db.search_captures_for_ask(query, 10).unwrap().is_empty(),
            "ask query {query:?} must be empty, not an error"
        );
    }
    // Punctuation beside a real token is dropped, the token still hits.
    assert_eq!(fts_query("dentist !!!"), Some("\"dentist\"*".to_string()));
    assert_eq!(db.search("dentist !!!", 10).unwrap().len(), 1);
    // FTS5 operator spellings stay safely quoted literal searches:
    // `title:foo` is not a column filter, `NEAR` is not the operator,
    // `-foo` is not a negation — all match their literal text.
    assert_eq!(db.search("title:foo", 10).unwrap().len(), 1);
    assert_eq!(db.search("NEAR", 10).unwrap().len(), 1);
    assert_eq!(db.search("-foo", 10).unwrap().len(), 2);
}

#[test]
fn ask_search_relaxes_natural_questions_but_strict_search_does_not() {
    // T28 FTS-only fixture: the question's content words only partly
    // appear in the capture, so strict AND finds nothing while the
    // Ask pairing retrieves it via the relaxed OR leg.
    let mut db = db();
    let device = DeviceId::generate();
    let dentist = Capture::note("Dentist visit", "Chose Tuesday morning", stamp(&device));
    db.upsert_capture(&dentist).unwrap();
    db.upsert_capture(&Capture::note("Groceries", "milk and eggs", stamp(&device)))
        .unwrap();

    let question = "What did I decide about the dentist appointment?";
    assert!(
        db.search(question, 5).unwrap().is_empty(),
        "Search tab strict AND is unchanged"
    );
    let hits = db.search_captures_for_ask(question, 5).unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].id, dentist.id);

    // Stopword-only questions have no relaxed terms and stay empty.
    assert!(
        db.search_captures_for_ask("what did I do?", 5)
            .unwrap()
            .is_empty()
    );
    assert!(db.search_captures_for_ask("   ", 5).unwrap().is_empty());
    assert!(db.search_captures_for_ask(question, 0).unwrap().is_empty());
}

#[test]
fn ask_search_keeps_strict_hits_first_and_fills_deduped_to_limit() {
    // T28: strict hits rank ahead of relaxed fills; a capture matched
    // by both legs appears once; the limit is a hard cap.
    let mut db = db();
    let device = DeviceId::generate();
    let strict = Capture::note("Dentist appointment", "booked", stamp(&device));
    let relaxed_only = Capture::note("Dentist visit", "Chose Tuesday morning", stamp(&device));
    let also_relaxed = Capture::note("Appointment notes", "bring the card", stamp(&device));
    for capture in [&strict, &relaxed_only, &also_relaxed] {
        db.upsert_capture(capture).unwrap();
    }

    // Strict AND ("dentist" + "appointment") hits only `strict`; the
    // relaxed OR leg fills the rest without duplicating it.
    let hits = db
        .search_captures_for_ask("dentist appointment", 3)
        .unwrap();
    assert_eq!(hits.len(), 3);
    assert_eq!(hits[0].id, strict.id);
    let ids: Vec<_> = hits.iter().map(|hit| &hit.id).collect();
    assert!(ids.contains(&&relaxed_only.id));
    assert!(ids.contains(&&also_relaxed.id));

    // Limit caps the combined result, strict hit still first.
    let capped = db
        .search_captures_for_ask("dentist appointment", 1)
        .unwrap();
    assert_eq!(capped.len(), 1);
    assert_eq!(capped[0].id, strict.id);
}

#[test]
fn ask_relaxed_terms_strip_stopwords_dedupe_and_cap_longest_first() {
    // T28 term hygiene: stopwords out, duplicates out, punctuation
    // splits, cap keeps the 12 longest (most specific) terms.
    assert_eq!(
        ask_relaxed_terms("What did I decide about the dentist appointment?"),
        vec!["appointment", "dentist", "decide"]
    );
    assert_eq!(
        ask_relaxed_terms("dentist, dentist! DENTIST"),
        vec!["dentist"]
    );
    assert!(ask_relaxed_terms("what when where who why how").is_empty());

    let rambling = "aa bbb cccc ddddd eeeeee fffffff gggggggg hhhhhhhhh \
                    iiiiiiiiii jjjjjjjjjjj kkkkkkkkkkkk lllllllllllll \
                    mmmmmmmmmmmmmm nnnnnnnnnnnnnnn";
    let terms = ask_relaxed_terms(rambling);
    assert_eq!(terms.len(), ASK_RELAXED_MAX_TERMS);
    // The two shortest terms are the ones the cap drops.
    assert!(!terms.contains(&"aa".to_string()));
    assert!(!terms.contains(&"bbb".to_string()));
    assert_eq!(terms[0], "nnnnnnnnnnnnnnn");
}

#[test]
fn ask_task_search_relaxes_natural_questions_but_strict_does_not() {
    // T28 tasks: same strict-first, relaxed-fill contract as captures.
    let mut db = db();
    let device = DeviceId::generate();
    let task = |title: &str, due_label: &str| Task {
        id: EntityId::new(),
        source_id: "local".to_string(),
        title: title.to_string(),
        due_at: None,
        due_label: due_label.to_string(),
        status: TaskStatus::Upcoming,
        capture_id: None,
        stamp: stamp(&device),
    };
    let dentist = task("Book dentist", "Tuesday");
    db.upsert_task(&dentist).unwrap();
    db.upsert_task(&task("Buy milk", "today")).unwrap();
    db.upsert_task(&task("Позвонить маме", "Сегодня")).unwrap();

    let question = "What did I decide about the dentist appointment?";
    assert!(
        db.search_tasks(question, 5).unwrap().is_empty(),
        "strict task search is unchanged"
    );
    let hits = db.search_tasks_for_ask(question, 5).unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].id, dentist.id);

    // Strict hits stay first and are never duplicated by the fill.
    let hits = db
        .search_tasks_for_ask("book dentist appointment", 5)
        .unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].id, dentist.id);

    // Stopword-only / blank / zero-limit questions stay empty.
    assert!(
        db.search_tasks_for_ask("what did I do?", 5)
            .unwrap()
            .is_empty()
    );
    assert!(db.search_tasks_for_ask("   ", 5).unwrap().is_empty());
    assert!(db.search_tasks_for_ask(question, 0).unwrap().is_empty());

    // Relaxed Unicode terms fold case-insensitively too.
    let hits = db.search_tasks_for_ask("What about ПОЗВОНИТЬ?", 5).unwrap();
    assert_eq!(hits.len(), 1);
    assert_eq!(hits[0].title, "Позвонить маме");
}
