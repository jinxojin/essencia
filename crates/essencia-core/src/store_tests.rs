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
