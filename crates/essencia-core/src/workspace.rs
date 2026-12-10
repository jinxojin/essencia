//! Shared workspace: the one `Database` + `SyncEngine` pair every shell
//! operation goes through (ADR-0006 slice 2).
//!
//! `CoreHandle` (FFI) wraps an `Arc<Workspace>`; the transport session
//! (slice 3) will borrow the same `Arc` and lock **per synchronous
//! operation** — apply a batch, page the next one, check a paired
//! endpoint — never across an `.await`. That keeps capture/save/list
//! responsive while a sync session is running, which holding the lock
//! for the session's whole lifetime would not.
//!
//! This module is behind the `store` feature and has no UniFFI types:
//! the pure `--no-default-features` build (desktop adoption) never
//! compiles it.

use std::sync::{Arc, Mutex, MutexGuard};

use crate::crypto::VaultKey;
use crate::engine::{EngineError, SyncEngine};
use crate::ids::DeviceId;
use crate::store::Database;

/// The guarded pair all workspace access funnels through.
pub struct CoreInner {
    pub db: Database,
    pub engine: SyncEngine,
}

/// Workspace failures.
#[derive(Debug, thiserror::Error)]
pub enum WorkspaceError {
    /// A thread panicked while holding the workspace lock.
    #[error("workspace lock poisoned")]
    Poisoned,
    /// Engine construction failed (initial clock load).
    #[error(transparent)]
    Engine(#[from] EngineError),
}

/// One device's database + sync engine behind a mutex (ADR-0006).
pub struct Workspace {
    inner: Mutex<CoreInner>,
}

impl Workspace {
    /// Opens a workspace over an already-opened `db`, resuming the
    /// engine clock from persisted state.
    pub fn new(
        db: Database,
        device: DeviceId,
        vault: VaultKey,
    ) -> Result<Arc<Self>, WorkspaceError> {
        let mut db = db;
        let engine = SyncEngine::load(&mut db, device, vault)?;
        Ok(Arc::new(Self {
            inner: Mutex::new(CoreInner { db, engine }),
        }))
    }

    /// Locks the workspace for one synchronous operation. Callers must
    /// not hold the guard across async boundaries, blocking calls, or
    /// foreign callbacks.
    pub fn lock(&self) -> Result<MutexGuard<'_, CoreInner>, WorkspaceError> {
        self.inner.lock().map_err(|_| WorkspaceError::Poisoned)
    }

    /// Runs `f` under the lock and returns its value.
    pub fn with<R>(
        &self,
        f: impl FnOnce(&mut Database, &mut SyncEngine) -> R,
    ) -> Result<R, WorkspaceError> {
        let mut inner = self.lock()?;
        let CoreInner { db, engine } = &mut *inner;
        Ok(f(db, engine))
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use super::*;
    use crate::crypto::VaultKey;
    use crate::domain::{Capture, SyncStamp};
    use crate::ids::DeviceId;

    fn workspace() -> Arc<Workspace> {
        Workspace::new(
            Database::open_in_memory().unwrap(),
            DeviceId::generate(),
            VaultKey::generate(),
        )
        .unwrap()
    }

    #[test]
    fn with_saves_and_lists_through_engine() {
        let ws = workspace();
        ws.with(|db, engine| {
            let mut capture = Capture::note("Idea", "body", SyncStamp::legacy());
            engine.save_capture(db, &mut capture).unwrap();
            assert_eq!(db.list_captures(10).unwrap().len(), 1);
        })
        .unwrap();
    }

    #[test]
    fn concurrent_saves_all_land() {
        let ws = workspace();
        let mut joins = Vec::new();
        for n in 0..8 {
            let ws = Arc::clone(&ws);
            joins.push(std::thread::spawn(move || {
                ws.with(|db, engine| {
                    let mut capture =
                        Capture::note(format!("note-{n}"), "body", SyncStamp::legacy());
                    engine.save_capture(db, &mut capture).unwrap();
                })
                .unwrap();
            }));
        }
        for join in joins {
            join.join().unwrap();
        }
        let count = ws
            .with(|db, _engine| db.list_captures(50).unwrap().len())
            .unwrap();
        assert_eq!(count, 8);
    }
}
