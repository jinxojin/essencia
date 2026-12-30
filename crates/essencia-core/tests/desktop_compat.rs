//! Cross-repo guard: the copied desktop migrations must stay byte-identical.
//!
//! `migrations/0001..0007` are copies of `essencia-desktop/migrations/`. If the
//! desktop team revises them, this test fails locally until they are re-copied
//! (and the sync migration is reviewed against the change). It skips cleanly
//! when the desktop checkout is absent, so CI and fresh clones still pass.
//!
//! Override the desktop path with `ESSENCIA_DESKTOP_REPO`.

use std::path::{Path, PathBuf};

const SHARED: [&str; 10] = [
    "0001_initial.sql",
    "0002_timestamps.sql",
    "0003_capture_media_and_ai.sql",
    "0004_capture_tags.sql",
    "0005_drop_seeded_demo_events.sql",
    "0006_capture_trash.sql",
    "0007_drop_seeded_smart_collections.sql",
    "0008_sync_columns.sql",
    "0009_local_search_index.sql",
    "0010_tape_speakers.sql",
];

fn desktop_migrations() -> Option<PathBuf> {
    let root = std::env::var_os("ESSENCIA_DESKTOP_REPO")
        .map(PathBuf::from)
        .unwrap_or_else(|| Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../essencia-desktop"));
    let dir = root.join("migrations");
    dir.is_dir().then_some(dir)
}

#[test]
fn shared_migrations_are_byte_identical_to_desktop() {
    let Some(desktop) = desktop_migrations() else {
        eprintln!("desktop checkout not found; skipping shared-migration check");
        return;
    };
    for name in SHARED {
        let local_path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("migrations")
            .join(name);
        let remote_path = desktop.join(name);
        let local = std::fs::read(&local_path).expect("local migration readable");
        let remote = std::fs::read(&remote_path).expect("desktop migration readable");
        assert_eq!(
            local, remote,
            "{name} drifted from the desktop copy; re-copy it instead of editing"
        );
    }
}
