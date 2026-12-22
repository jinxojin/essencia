//! Local API domain (ADR-0105 phase 2a, extended by ADR-0106): the
//! UniFFI bridge over the `essencia-local-api` server. The handle
//! shares the live SQLite `Workspace` behind `CoreHandle::workspace()`
//! (same `Arc` the transport bridge borrows), so every read serves
//! current data. The handle owns a dedicated tokio runtime —
//! `start`/`stop`/`status` are safe synchronous calls from Kotlin
//! service threads.
//!
//! ADR-0106: `start` keeps the v1 read-only contract;
//! `start_with_scopes` opts into the `write`/`update`/`delete` scopes
//! (all default OFF) and registers the shell's
//! [`LocalApiMutationObserver`] — fired strictly after each committed
//! mutation, once the workspace lock is released. The bearer token
//! enters only through `start`, is validated for length here and again
//! inside the crate, and never surfaces in [`LocalApiStatusFfi`],
//! error messages, or logs.

use std::net::SocketAddr;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use essencia_core::ffi::{CoreError, CoreHandle};
use essencia_core::workspace::Workspace;
use essencia_local_api::mutate::{MutationKind, MutationObserver};
use essencia_local_api::scopes::LocalApiScopes;
use essencia_local_api::{ClientActivityObserver, LocalApiConfig, LocalApiServer};
use tokio::runtime::Runtime;

use crate::failure;

/// Opt-in mutable scopes (ADR-0106). Every field defaults `false`:
/// the v1 read-only contract. The read scope is implicit and always
/// on; these three gate the mutation tools/routes.
#[derive(Clone, Copy, Debug, Default, uniffi::Record)]
pub struct LocalApiScopesFfi {
    /// `create_capture` / `create_task` / `create_collection`.
    pub write: bool,
    /// `update_capture` / `update_task` / `rename_collection` /
    /// `restore_capture`.
    pub update: bool,
    /// `trash_capture` / `delete_task` / `delete_collection`.
    pub delete: bool,
}

impl From<LocalApiScopesFfi> for LocalApiScopes {
    fn from(scopes: LocalApiScopesFfi) -> Self {
        Self {
            write: scopes.write,
            update: scopes.update,
            delete: scopes.delete,
        }
    }
}

/// Minimum bearer token length (matches `essencia-local-api`'s guard).
const MIN_TOKEN_LEN: usize = 16;

/// Which entity family a committed mutation touched (drives the
/// shell's debounced refresh).
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum LocalApiMutationKindFfi {
    /// A capture was created, updated, restored, or trashed.
    Capture,
    /// A task was created, updated, or deleted.
    Task,
    /// A collection was created, renamed, or deleted.
    Collection,
}

/// Shell-side observer for committed mutations (ADR-0106). Fired once
/// per committed mutation, strictly after the workspace lock is
/// released — never on validation or scope errors, never on
/// idempotent no-ops. Implementations must not block: the call runs
/// on the local API's tokio runtime.
#[uniffi::export(with_foreign)]
pub trait LocalApiMutationObserver: Send + Sync {
    /// One mutation committed.
    fn on_mutation(&self, kind: LocalApiMutationKindFfi);
}

/// Adapts the Kotlin [`LocalApiMutationObserver`] to the crate's
/// [`MutationObserver`] trait (the crate cannot depend on uniffi).
struct ObserverBridge(Arc<dyn LocalApiMutationObserver>);

impl MutationObserver for ObserverBridge {
    fn on_mutation(&self, kind: MutationKind) {
        let kind = match kind {
            MutationKind::Capture => LocalApiMutationKindFfi::Capture,
            MutationKind::Task => LocalApiMutationKindFfi::Task,
            MutationKind::Collection => LocalApiMutationKindFfi::Collection,
        };
        self.0.on_mutation(kind);
    }
}

/// Shell-side observer for authenticated client activity (ADR-0108
/// phase 1). Fired strictly after the Bearer/Origin guards pass —
/// never on 401/403/rejected Origin. Implementations must not block:
/// the call runs on the local API's tokio runtime. Callbacks receive
/// only a sanitized client label and the surface (`"mcp"`/`"rest"`) —
/// never tokens, headers, bodies, or payloads.
#[uniffi::export(with_foreign)]
pub trait LocalApiClientObserver: Send + Sync {
    /// One authenticated client request on one surface.
    fn on_client_activity(&self, client_name: String, surface: String);
}

/// Adapts the Kotlin [`LocalApiClientObserver`] to the crate's
/// [`ClientActivityObserver`] trait (the crate cannot depend on uniffi).
struct ClientObserverBridge(Arc<dyn LocalApiClientObserver>);

impl ClientActivityObserver for ClientObserverBridge {
    fn on_client_activity(&self, client_name: &str, surface: &str) {
        self.0
            .on_client_activity(client_name.to_string(), surface.to_string());
    }
}

/// Server status snapshot for the shell. Carries only the public bind
/// address and the enabled scope names — never the bearer token, never
/// secrets.
#[derive(Clone, Debug, uniffi::Record)]
pub struct LocalApiStatusFfi {
    /// True while the listener is live.
    pub running: bool,
    /// The actual bound "host:port" ("" when not running).
    pub bind_addr: String,
    /// Last start/stop failure message (secret-free), if any.
    pub error: Option<String>,
    /// Enabled scope names (`read` first; empty when not running).
    pub scopes: Vec<String>,
}

/// The live server plus its bound address (the real port, for port 0)
/// and its scope set (for the status snapshot).
struct RunningServer {
    bind_addr: String,
    scopes: Vec<String>,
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
    /// "127.0.0.1:8765") with the v1 read-only contract: every mutable
    /// scope off, no observer. If one is already running it is stopped
    /// first, so bind/token changes restart in place. Blocks only for
    /// the bind — call from the IO dispatcher, never the UI thread.
    /// Errors are secret-free.
    pub fn start(
        &self,
        bind_addr: String,
        bearer_token: String,
        blob_dir: String,
    ) -> Result<(), CoreError> {
        self.start_with_scopes(
            bind_addr,
            bearer_token,
            blob_dir,
            LocalApiScopesFfi::default(),
            None,
            None,
        )
    }

    /// Like [`Self::start`] but opts into the ADR-0106 mutable scopes
    /// (each default OFF) and registers the shell's committed-mutation
    /// observer (`None` = no observer). `client_observer` (ADR-0108
    /// phase 1) receives sanitized client-activity notifications after
    /// auth (`None` = no observer). Scope decisions are fixed for the
    /// server's lifetime; changing them restarts the server.
    pub fn start_with_scopes(
        &self,
        bind_addr: String,
        bearer_token: String,
        blob_dir: String,
        scopes: LocalApiScopesFfi,
        observer: Option<Arc<dyn LocalApiMutationObserver>>,
        client_observer: Option<Arc<dyn LocalApiClientObserver>>,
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
        // Restart semantics: a config, token, or scope change replaces
        // the running server atomically from the caller's point of view.
        self.stop()?;
        let scopes: LocalApiScopes = scopes.into();
        let enabled: Vec<String> = scopes.enabled().into_iter().map(str::to_string).collect();
        let config = LocalApiConfig {
            observer: observer
                .map(|observer| Arc::new(ObserverBridge(observer)) as Arc<dyn MutationObserver>),
            client_observer: client_observer.map(|observer| {
                Arc::new(ClientObserverBridge(observer)) as Arc<dyn ClientActivityObserver>
            }),
            ..LocalApiConfig::new(addr, bearer_token, blob_dir).with_scope(scopes)
        };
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
            scopes: enabled,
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
            scopes: running
                .as_ref()
                .map(|server| server.scopes.clone())
                .unwrap_or_default(),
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
        // Not running: no scope names at all.
        assert!(handle.status().scopes.is_empty());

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
        // `start` keeps the v1 contract: read-only scope set.
        assert_eq!(status.scopes, vec!["read".to_string()]);
        let addr = handle.local_addr();
        assert!(addr.starts_with("127.0.0.1:"));
        assert_ne!(addr, "127.0.0.1:0");
        assert!(!addr.contains(&generate_local_api_token()));

        handle.stop().unwrap();
        // Idempotent: a second stop is a no-op, not an error.
        handle.stop().unwrap();
        assert!(!handle.status().running);
        assert_eq!(handle.local_addr(), "");
        assert!(handle.status().scopes.is_empty());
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

    /// Records every observer notification (Rust-side implementation
    /// of the foreign callback trait).
    #[derive(Default)]
    struct KindRecorder {
        kinds: Mutex<Vec<LocalApiMutationKindFfi>>,
    }

    impl LocalApiMutationObserver for KindRecorder {
        fn on_mutation(&self, kind: LocalApiMutationKindFfi) {
            lock(&self.kinds).push(kind);
        }
    }

    /// Minimal blocking HTTP/1.1 exchange (no client dep in this
    /// crate): write the request, read to EOF (`Connection: close`).
    fn raw_exchange(addr: &str, token: &str, method: &str, path: &str, body: &str) -> String {
        use std::io::{Read, Write};
        let mut stream = std::net::TcpStream::connect(addr).unwrap();
        let request = format!(
            "{method} {path} HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        stream.write_all(request.as_bytes()).unwrap();
        let mut response = String::new();
        stream.read_to_string(&mut response).unwrap();
        response
    }

    #[test]
    fn start_with_scopes_reports_scopes_and_fires_the_observer() {
        let handle = new_local_api_handle(core());
        let recorder = Arc::new(KindRecorder::default());
        let token = generate_local_api_token();
        handle
            .start_with_scopes(
                "127.0.0.1:0".to_string(),
                token.clone(),
                temp_blob_dir("scoped"),
                LocalApiScopesFfi {
                    write: true,
                    update: false,
                    delete: false,
                },
                Some(Arc::clone(&recorder) as Arc<dyn LocalApiMutationObserver>),
                None,
            )
            .unwrap();
        let status = handle.status();
        assert!(status.running);
        assert_eq!(status.scopes, vec!["read", "write"]);
        let addr = handle.local_addr();

        // Write enabled: the capture is created and the observer fires.
        let response = raw_exchange(
            &addr,
            &token,
            "POST",
            "/v1/captures",
            r#"{"title":"ffi note"}"#,
        );
        assert!(
            response.starts_with("HTTP/1.1 201"),
            "expected 201, got: {response}"
        );
        assert_eq!(
            lock(&recorder.kinds).clone(),
            vec![LocalApiMutationKindFfi::Capture]
        );

        // Update scope off: the scope gate answers 403 before any id
        // lookup, and no observer event fires.
        let response = raw_exchange(
            &addr,
            &token,
            "PATCH",
            "/v1/tasks/01980000-0000-7000-8000-000000000000",
            "{}",
        );
        assert!(
            response.starts_with("HTTP/1.1 403"),
            "expected 403, got: {response}"
        );
        assert!(response.contains("scope_disabled"));
        assert_eq!(lock(&recorder.kinds).len(), 1);

        handle.stop().unwrap();
    }

    /// Records every client-activity notification (Rust-side
    /// implementation of the foreign callback trait).
    #[derive(Default)]
    struct ClientRecorder {
        events: Mutex<Vec<(String, String)>>,
    }

    impl LocalApiClientObserver for ClientRecorder {
        fn on_client_activity(&self, client_name: String, surface: String) {
            lock(&self.events).push((client_name, surface));
        }
    }

    #[test]
    fn client_observer_fires_for_mcp_initialize_over_tcp() {
        let handle = new_local_api_handle(core());
        let recorder = Arc::new(ClientRecorder::default());
        let token = generate_local_api_token();
        handle
            .start_with_scopes(
                "127.0.0.1:0".to_string(),
                token.clone(),
                temp_blob_dir("client-observer"),
                LocalApiScopesFfi::default(),
                None,
                Some(Arc::clone(&recorder) as Arc<dyn LocalApiClientObserver>),
            )
            .unwrap();
        let addr = handle.local_addr();
        let response = raw_exchange(
            &addr,
            &token,
            "POST",
            "/mcp",
            r#"{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"clientInfo":{"name":"opencode"}}}"#,
        );
        assert!(
            response.starts_with("HTTP/1.1 200"),
            "expected 200, got: {response}"
        );
        assert_eq!(
            lock(&recorder.events).clone(),
            vec![("opencode".to_string(), "mcp".to_string())]
        );
        handle.stop().unwrap();
    }
}
