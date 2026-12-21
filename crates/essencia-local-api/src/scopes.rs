//! Opt-in mutable scopes (ADR-0106).
//!
//! ADR-0105 shipped a strictly read-only server. ADR-0106 adds three
//! mutable scopes — `write`, `update`, `delete` — every one **default
//! OFF**: a server with no scope enabled behaves exactly like v1. The
//! read scope is implicit and always on. Scopes are decided once at
//! `start` (from the Android shell's persisted settings) and enforced
//! per operation by the shared mutation layer (`mutate.rs`) plus the
//! MCP tool catalog (`tools/list` only advertises authorized tools).

/// One enforceable scope. `Read` is implicit (always on) and exists so
/// the health/discover payloads can name every enabled scope uniformly.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Scope {
    /// Implicit, always enabled: every `GET` route and read tool.
    Read,
    /// Opt-in: `create_capture`, `create_task`, `create_collection`.
    Write,
    /// Opt-in: `update_capture`, `update_task`, `rename_collection`,
    /// `restore_capture`.
    Update,
    /// Opt-in: `trash_capture`, `delete_task`, `delete_collection`.
    Delete,
}

impl Scope {
    /// Wire/JSON name (`read`, `write`, `update`, `delete`).
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Read => "read",
            Self::Write => "write",
            Self::Update => "update",
            Self::Delete => "delete",
        }
    }
}

/// The three opt-in mutable scopes. All default `false`: the v1
/// read-only contract is the default configuration of this crate.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct LocalApiScopes {
    /// `create_*` operations.
    pub write: bool,
    /// `update_*` / `rename_*` / `restore_*` operations.
    pub update: bool,
    /// `trash_*` / `delete_*` operations.
    pub delete: bool,
}

impl LocalApiScopes {
    /// The v1 configuration: every mutable scope off.
    pub const READ_ONLY: Self = Self {
        write: false,
        update: false,
        delete: false,
    };

    /// Whether `scope` is authorized. `Scope::Read` is always true.
    pub fn allows(&self, scope: Scope) -> bool {
        match scope {
            Scope::Read => true,
            Scope::Write => self.write,
            Scope::Update => self.update,
            Scope::Delete => self.delete,
        }
    }

    /// True when no mutable scope is enabled (the v1 contract).
    pub fn read_only(&self) -> bool {
        !self.write && !self.update && !self.delete
    }

    /// True when at least one mutable scope is enabled.
    pub fn any_mutable(&self) -> bool {
        !self.read_only()
    }

    /// Enabled scope names in canonical order (`read` first), for
    /// `GET /v1/health` and the MCP `serverInfo.scopes` payload.
    pub fn enabled(&self) -> Vec<&'static str> {
        let mut names = vec![Scope::Read.as_str()];
        if self.write {
            names.push(Scope::Write.as_str());
        }
        if self.update {
            names.push(Scope::Update.as_str());
        }
        if self.delete {
            names.push(Scope::Delete.as_str());
        }
        names
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_are_read_only() {
        let scopes = LocalApiScopes::default();
        assert!(scopes.read_only());
        assert!(!scopes.any_mutable());
        assert_eq!(scopes.enabled(), vec!["read"]);
        assert!(scopes.allows(Scope::Read));
        assert!(!scopes.allows(Scope::Write));
        assert!(!scopes.allows(Scope::Update));
        assert!(!scopes.allows(Scope::Delete));
    }

    #[test]
    fn enabled_names_follow_canonical_order() {
        let scopes = LocalApiScopes {
            write: true,
            update: false,
            delete: true,
        };
        assert!(!scopes.read_only());
        assert_eq!(scopes.enabled(), vec!["read", "write", "delete"]);
        assert!(scopes.allows(Scope::Write));
        assert!(!scopes.allows(Scope::Update));
        assert!(scopes.allows(Scope::Delete));
    }
}
