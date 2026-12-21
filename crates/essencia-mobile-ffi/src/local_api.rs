//! Local API domain (ADR-0105 phase 2a): the UniFFI bridge over the
//! read-only `essencia-local-api` server. The handle shares the live
//! SQLite `Workspace` behind `CoreHandle::workspace()` (same `Arc` the
//! transport bridge borrows), so every read serves current data. The
//! handle owns a dedicated tokio runtime — `start`/`stop`/`status` are
//! safe synchronous calls from Kotlin service threads.
//!
//! Strictly read-only in v1 (no write endpoints exist to expose). The
//! bearer token enters only through `start`, is validated for length
//! here and again inside the crate, and never surfaces in
//! [`LocalApiStatusFfi`], error messages, or logs.

use std::net::SocketAddr;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use essencia_core::ffi::{CoreError, CoreHandle};
use essencia_core::workspace::Workspace;
use essencia_local_api::{LocalApiConfig, LocalApiServer};
use tokio::runtime::Runtime;

use crate::failure;

/// Minimum bearer token length (matches `essencia-local-api`'s guard).
const MIN_TOKEN_LEN: usize = 16;

/// Server status snapshot for the shell. Carries only the public bind
/// address — never the bearer token, never secrets.
#[derive(Clone, Debug, uniffi::Record)]
pub struct LocalApiStatusFfi {
    /// True while the listener is live.
    pub running: bool,
    /// The actual bound "host:port" ("" when not running).
    pub bind_addr: String,
    /// Last start/stop failure message (secret-free), if any.
    pub error: Option<String>,
}

/// The live server plus its bound address (the real port, for port 0).
struct RunningServer {
    bind_addr: String,
    server: LocalApiServer,
}

/// Blocking local API façade for Kotlin (ADR-0105 phase 2a): owns a
/// dedicated tokio runtime and at most one running server over the
/// shared workspace. One handle per process; `start` restarts in place
/// so config/token changes take effect immediately.
#[derive(uniffi::Object)]
pub struct LocalApiHandle {
    workspace: Arc<Workspace>,
    runtime: Mutex<Option<Arc<Runtime>>>,
    server: Mutex<Option<RunningServer>>,
    last_error: Mutex<Option<String>>,
}

/// Locks a mutex, recovering through poisoning: status/stop paths must
/// never fail the caller because another thread panicked holding a lock.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Creates the local API handle for an opened workspace. Reads share
/// the same `Workspace` the handle's `CoreHandle` uses.
#[uniffi::export]
pub fn new_local_api_handle(core: Arc<CoreHandle>) -> Arc<LocalApiHandle> {
    Arc::new(LocalApiHandle {
        workspace: core.workspace(),
        runtime: Mutex::new(None),
        server: Mutex::new(None),
        last_error: Mutex::new(None),
    })
}

/// Generates a fresh 256-bit bearer token as 64 lowercase hex characters
/// from the OS CSPRNG. The shell persists the result Keystore-wrapped
/// (`LocalApiStore`) — never in the database, logs, or backups — and
/// passes it to [`LocalApiHandle::start`].
#[uniffi::export]
pub fn generate_local_api_token() -> String {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).expect("OS CSPRNG unavailable");
    let mut token = String::with_capacity(64);
    for byte in bytes {
        token.push_str(&format!("{byte:02x}"));
    }
    token
}

#[uniffi::export]
impl LocalApiHandle {
    /// Starts the server on `bind_addr` ("host:port", e.g.
    /// "127.0.0.1:8765"). If one is already running it is stopped
    /// first, so bind/token changes restart in place. Blocks only for
    /// the bind — call from the IO dispatcher, never the UI thread.
    /// Errors are secret-free.
    pub fn start(
        &self,
        bind_addr: String,
        bearer_token: String,
        blob_dir: String,
    ) -> Result<(), CoreError> {
        if bearer_token.chars().count() < MIN_TOKEN_LEN {
            return Err(failure("bearer token must be at least 16 characters"));
        }
        if blob_dir.trim().is_empty() {
            return Err(failure("blob directory is required"));
        }
        let addr: SocketAddr = bind_addr
            .parse()
            .map_err(|_| failure("bind address must be host:port, e.g. 127.0.0.1:8765"))?;
        std::fs::create_dir_all(&blob_dir)
            .map_err(|_| failure("failed to create blob directory"))?;
        let runtime = self.runtime()?;
        // Restart semantics: a config or token change replaces the
        // running server atomically from the caller's point of view.
        self.stop()?;
        let config = LocalApiConfig::new(addr, bearer_token, blob_dir);
        let server = runtime
            .block_on(LocalApiServer::start(Arc::clone(&self.workspace), config))
            .map_err(|error| {
                let text = format!("local API could not start: {error}");
                self.record_error(&text);
                failure(&text)
            })?;
        let bound = server.local_addr().to_string();
        *lock(&self.server) = Some(RunningServer {
            bind_addr: bound,
            server,
        });
        self.clear_error();
        Ok(())
    }

    /// Stops the running server: closes the listener and joins the
    /// accept loop (in-flight connections finish naturally).
    /// Idempotent; blocks until the task exits. Call from IO.
    pub fn stop(&self) -> Result<(), CoreError> {
        let running = lock(&self.server).take();
        let Some(running) = running else {
            return Ok(());
        };
        let runtime = {
            let slot = lock(&self.runtime);
            slot.clone()
        };
        match runtime {
            Some(runtime) => runtime
                .block_on(running.server.shutdown())
                .map_err(|error| {
                    let text = format!("local API stop failed: {error}");
                    self.record_error(&text);
                    failure(&text)
                }),
            None => Ok(()),
        }
    }

    /// Live status snapshot (never contains the token).
    pub fn status(&self) -> LocalApiStatusFfi {
        let running = lock(&self.server);
        LocalApiStatusFfi {
            running: running.is_some(),
            bind_addr: running
                .as_ref()
                .map(|server| server.bind_addr.clone())
                .unwrap_or_default(),
            error: lock(&self.last_error).clone(),
        }
    }

    /// The bound "host:port" (real port), or "" when not running.
    pub fn local_addr(&self) -> String {
        lock(&self.server)
            .as_ref()
            .map(|server| server.bind_addr.clone())
            .unwrap_or_default()
    }
}

impl LocalApiHandle {
    fn runtime(&self) -> Result<Arc<Runtime>, CoreError> {
        let mut slot = lock(&self.runtime);
        if let Some(runtime) = slot.as_ref() {
            return Ok(Arc::clone(runtime));
        }
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|_| failure("failed to start local API runtime"))?;
        let runtime = Arc::new(runtime);
        *slot = Some(Arc::clone(&runtime));
        Ok(runtime)
    }

    fn record_error(&self, text: &str) {
        *lock(&self.last_error) = Some(text.to_string());
    }

    fn clear_error(&self) {
        *lock(&self.last_error) = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn core() -> Arc<CoreHandle> {
        use essencia_core::crypto::VaultKey;
        CoreHandle::open_in_memory(
            essencia_core::ids::DeviceId::generate().to_string(),
            VaultKey::generate().to_base64(),
        )
        .unwrap()
    }

    fn temp_blob_dir(tag: &str) -> String {
        std::env::temp_dir()
            .join(format!(
                "essencia-local-api-ffi-{tag}-{}",
                std::process::id()
            ))
            .to_string_lossy()
            .into_owned()
    }

    #[test]
    fn token_is_64_lowercase_hex_and_unpredictable() {
        let token = generate_local_api_token();
        assert_eq!(token.len(), 64);
        assert!(
            token
                .chars()
                .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
        );
        assert_ne!(token, generate_local_api_token());
    }

    #[test]
    fn start_local_addr_status_stop_cycle() {
        let handle = new_local_api_handle(core());
        assert!(!handle.status().running);
        assert_eq!(handle.local_addr(), "");

        handle
            .start(
                "127.0.0.1:0".to_string(),
                generate_local_api_token(),
                temp_blob_dir("cycle"),
            )
            .unwrap();

        let status = handle.status();
        assert!(status.running);
        assert!(status.error.is_none());
        let addr = handle.local_addr();
        assert!(addr.starts_with("127.0.0.1:"));
        assert_ne!(addr, "127.0.0.1:0");
        assert!(!addr.contains(&generate_local_api_token()));

        handle.stop().unwrap();
        // Idempotent: a second stop is a no-op, not an error.
        handle.stop().unwrap();
        assert!(!handle.status().running);
        assert_eq!(handle.local_addr(), "");
    }

    #[test]
    fn start_rejects_short_token_and_bad_address() {
        let handle = new_local_api_handle(core());
        let err = handle
            .start(
                "127.0.0.1:0".to_string(),
                "short".to_string(),
                temp_blob_dir("short"),
            )
            .unwrap_err();
        assert!(matches!(err, CoreError::Failure { .. }));
        assert!(!handle.status().running);

        let err = handle
            .start(
                "not-an-address".to_string(),
                generate_local_api_token(),
                temp_blob_dir("addr"),
            )
            .unwrap_err();
        assert!(matches!(err, CoreError::Failure { .. }));
        assert!(!handle.status().running);
    }

    #[test]
    fn restart_replaces_the_running_server() {
        let handle = new_local_api_handle(core());
        handle
            .start(
                "127.0.0.1:0".to_string(),
                generate_local_api_token(),
                temp_blob_dir("restart"),
            )
            .unwrap();
        let first = handle.local_addr();
        handle
            .start(
                "127.0.0.1:0".to_string(),
                generate_local_api_token(),
                temp_blob_dir("restart"),
            )
            .unwrap();
        let status = handle.status();
        assert!(status.running);
        assert_ne!(handle.local_addr(), first);
        handle.stop().unwrap();
    }
}
