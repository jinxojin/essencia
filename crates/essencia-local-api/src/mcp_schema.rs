//! MCP tool schema catalog and annotations (ADR-0105, ADR-0106).
//!
//! String/array caps in the schemas (`maxLength`/`maxItems`) mirror
//! the server-side bounds via the shared constants, so a client that
//! validates against the schema never sends input the server would
//! reject. Fields the server does not cap (id/cursor strings)
//! advertise no cap.

use serde_json::{Value, json};

use crate::mutate::{
    MAX_BODY_BYTES, MAX_COLLECTION_IDS, MAX_COLLECTION_NAME_CHARS, MAX_DUE_LABEL_CHARS,
    MAX_LINK_DOMAIN_CHARS, MAX_LINK_TITLE_CHARS, MAX_LINK_URL_CHARS, MAX_LINKS, MAX_TAG_CHARS,
    MAX_TAGS, MAX_TITLE_CHARS, TIMESTAMP_CHARS,
};
use crate::query::{LocalApiService, MAX_SEARCH_QUERY_CHARS};
use crate::scopes::Scope;

/// The `links` argument shape shared by `create_capture` and
/// `update_capture`, capped exactly as `normalize_links` enforces.
fn links_schema() -> Value {
    json!({
        "type": "array",
        "maxItems": MAX_LINKS,
        "items": {
            "type": "object",
            "properties": {
                "url": { "type": "string", "maxLength": MAX_LINK_URL_CHARS },
                "title": { "type": "string", "maxLength": MAX_LINK_TITLE_CHARS },
                "domain": { "type": "string", "maxLength": MAX_LINK_DOMAIN_CHARS }
            }
        }
    })
}

/// The `tags` argument shape shared by `create_capture` and
/// `update_capture`, capped exactly as `normalize_tags` enforces.
fn tags_schema() -> Value {
    json!({
        "type": "array",
        "maxItems": MAX_TAGS,
        "items": { "type": "string", "maxLength": MAX_TAG_CHARS }
    })
}

/// The `collection_ids` argument shape shared by `create_capture`
/// and `update_capture`.
fn collection_ids_schema() -> Value {
    json!({
        "type": "array",
        "maxItems": MAX_COLLECTION_IDS,
        "items": { "type": "string" }
    })
}

/// MCP tool annotation hints (ADR-0105 / ADR-0106).
fn tool_annotations(read_only: bool, destructive: bool, idempotent: bool) -> Value {
    json!({
        "readOnlyHint": read_only,
        "destructiveHint": destructive,
        "idempotentHint": idempotent,
        "openWorldHint": false,
    })
}

/// The eight always-advertised read tools (the six v1 tools plus
/// `list_collections` + `list_trashed_captures`, ADR-0106).
fn read_tool_definitions() -> Value {
    let annotations = tool_annotations(true, false, true);
    json!([
        {
            "name": "list_captures",
            "description": "List active captures, newest first, with kind/tag/since filters and a cursor for the next page.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "limit": { "type": "integer", "minimum": 1, "maximum": 100 },
                    "cursor": { "type": "string", "description": "next_cursor from a previous page" },
                    "kind": { "type": "string", "enum": ["note", "voice", "screenshot", "web"] },
                    "tag": { "type": "string", "maxLength": MAX_TAG_CHARS },
                    "since": { "type": "string", "maxLength": TIMESTAMP_CHARS, "description": "floating-local YYYY-MM-DDTHH:MM:SS lower bound on created_at" }
                }
            },
            "annotations": annotations
        },
        {
            "name": "get_capture",
            "description": "One active capture with body, transcript, caption, links, collections, and extracted tasks.",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "list_tasks",
            "description": "Active tasks filtered by status (pending/done/all) and optionally one capture.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "status": { "type": "string", "enum": ["pending", "done", "all"] },
                    "capture_id": { "type": "string" },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 200 }
                }
            },
            "annotations": annotations
        },
        {
            "name": "search",
            "description": "Full-text search over captures and tasks.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "q": { "type": "string", "maxLength": MAX_SEARCH_QUERY_CHARS },
                    "scope": { "type": "string", "enum": ["all", "captures", "tasks"] },
                    "limit": { "type": "integer", "minimum": 1, "maximum": 50 }
                },
                "required": ["q"]
            },
            "annotations": annotations
        },
        {
            "name": "get_blob",
            "description": "Content-addressed blob metadata, or the bytes inline as base64 for images.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "hash": { "type": "string", "maxLength": 64, "description": "64 lowercase hex BLAKE3 hash" },
                    "inline_base64": { "type": "boolean" }
                },
                "required": ["hash"]
            },
            "annotations": annotations
        },
        {
            "name": "get_stats",
            "description": "Workspace counters: captures by kind, tasks pending/done, collections, events, schema version.",
            "inputSchema": { "type": "object", "properties": {} },
            "annotations": annotations
        },
        {
            "name": "list_collections",
            "description": "Active collections (manual and smart), each with id, name, kind, and rule.",
            "inputSchema": {
                "type": "object",
                "properties": { "limit": { "type": "integer", "minimum": 1, "maximum": 100 } }
            },
            "annotations": annotations
        },
        {
            "name": "list_trashed_captures",
            "description": "Trashed captures (soft delete), most recently trashed first, with their trashed_at stamp.",
            "inputSchema": {
                "type": "object",
                "properties": { "limit": { "type": "integer", "minimum": 1, "maximum": 100 } }
            },
            "annotations": annotations
        },
    ])
}

/// `write`-scope tools (ADR-0106): creation only, manual note/web
/// captures, tasks, and collections.
fn write_tool_definitions() -> Value {
    let annotations = tool_annotations(false, false, false);
    json!([
        {
            "name": "create_capture",
            "description": "Create a manual note or web capture (title or body required; kind note/web only).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "title": { "type": "string", "maxLength": MAX_TITLE_CHARS },
                    // Server caps body at 64 KiB of UTF-8 bytes;
                    // maxLength counts characters, so this is the
                    // character ceiling of the same bound.
                    "body": { "type": "string", "maxLength": MAX_BODY_BYTES },
                    "kind": { "type": "string", "enum": ["note", "web"] },
                    "tags": tags_schema(),
                    "links": links_schema(),
                    "collection_ids": collection_ids_schema(),
                    "created_at": { "type": "string", "maxLength": TIMESTAMP_CHARS, "description": "floating-local YYYY-MM-DDTHH:MM:SS; defaults to now" }
                }
            },
            "annotations": annotations
        },
        {
            "name": "create_task",
            "description": "Create a task with title (required) and optional capture link, due label/time, status.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "title": { "type": "string", "maxLength": MAX_TITLE_CHARS },
                    "capture_id": { "type": "string" },
                    "due_label": { "type": "string", "maxLength": MAX_DUE_LABEL_CHARS },
                    "due_at": { "type": "string", "maxLength": TIMESTAMP_CHARS, "description": "floating-local YYYY-MM-DDTHH:MM:SS" },
                    "status": { "type": "string", "enum": ["upcoming", "pending", "done", "completed"] }
                },
                "required": ["title"]
            },
            "annotations": annotations
        },
        {
            "name": "create_collection",
            "description": "Create a manual collection with a name.",
            "inputSchema": {
                "type": "object",
                "properties": { "name": { "type": "string", "maxLength": MAX_COLLECTION_NAME_CHARS } },
                "required": ["name"]
            },
            "annotations": annotations
        },
    ])
}

/// `update`-scope tools (ADR-0106).
fn update_tool_definitions() -> Value {
    let annotations = tool_annotations(false, false, true);
    json!([
        {
            "name": "update_capture",
            "description": "Patch a capture: title/body/tags/links/collection_ids (omitted keys preserved, null clears where allowed). AI fields and blobs are never touched.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string" },
                    "title": { "type": "string", "maxLength": MAX_TITLE_CHARS },
                    "body": { "type": "string", "maxLength": MAX_BODY_BYTES },
                    "tags": tags_schema(),
                    "links": links_schema(),
                    "collection_ids": collection_ids_schema()
                },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "update_task",
            "description": "Patch a task: title/status/due_label/due_at (null clears due_label/due_at only).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string" },
                    "title": { "type": "string", "maxLength": MAX_TITLE_CHARS },
                    "status": { "type": "string", "enum": ["upcoming", "pending", "done", "completed"] },
                    "due_label": { "type": "string", "maxLength": MAX_DUE_LABEL_CHARS },
                    "due_at": { "type": "string", "maxLength": TIMESTAMP_CHARS, "description": "floating-local YYYY-MM-DDTHH:MM:SS" }
                },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "rename_collection",
            "description": "Rename a manual or smart collection.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": { "type": "string" },
                    "name": { "type": "string", "maxLength": MAX_COLLECTION_NAME_CHARS }
                },
                "required": ["id", "name"]
            },
            "annotations": annotations
        },
        {
            "name": "restore_capture",
            "description": "Restore a trashed capture to the active library (idempotent when already active).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
    ])
}

/// `delete`-scope tools (ADR-0106): soft delete only — captures go to
/// Trash, tasks/collections are tombstoned through the sync engine.
fn delete_tool_definitions() -> Value {
    let annotations = tool_annotations(false, true, true);
    json!([
        {
            "name": "trash_capture",
            "description": "Move a capture to Trash (soft delete, restorable; idempotent when already trashed).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "delete_task",
            "description": "Tombstone a task through the sync engine (never a hard delete).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
        {
            "name": "delete_collection",
            "description": "Tombstone a manual collection (smart collections are refused: their membership is derived).",
            "inputSchema": {
                "type": "object",
                "properties": { "id": { "type": "string" } },
                "required": ["id"]
            },
            "annotations": annotations
        },
    ])
}

/// The tools advertised for one scope set: eight read tools always,
/// then the mutation tools of every enabled scope (ADR-0106).
pub(crate) fn tool_definitions(service: &LocalApiService) -> Value {
    let mut tools = read_tool_definitions();
    let mut extra = |value: Value| {
        tools
            .as_array_mut()
            .expect("tool catalog is a JSON array")
            .extend(value.as_array().expect("tool group is an array").clone());
    };
    if service.scopes.allows(Scope::Write) {
        extra(write_tool_definitions());
    }
    if service.scopes.allows(Scope::Update) {
        extra(update_tool_definitions());
    }
    if service.scopes.allows(Scope::Delete) {
        extra(delete_tool_definitions());
    }
    tools
}
