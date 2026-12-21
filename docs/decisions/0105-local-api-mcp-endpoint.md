# ADR-0105: Local read-only HTTP + MCP endpoint (`essencia-local-api`)

Status: accepted (2026-12-21 maintainer decision)

## Context

Desktop, CLI, and MCP agents need programmatic **read** access to the
vault workspace (captures, tasks, search, content-addressed media
blobs). Today that access exists only through the Android FFI/UniFFI
surface. The API must be strictly read-only in v1, loopback-first, and
authenticated, and it must not grow the dependency graph: `Cargo.lock`
already pins `hyper 1.13.1`, `http 1.6.0`, `http-body-util 0.1.5`,
`hyper-util 0.1.22`, `bytes 1.12.2`, `subtle 2.6.1`, `base64 0.22.1`,
and `tokio 1.54.1` (via the iroh transport graph), while adding
`axum 0.8` would pull a whole new tree (tower & friends) into every
build — including the Android NDK link.

Repo facts verified while writing this ADR:

- `Capture.trashed_at` (trash, `deleted_at` column) is distinct from
  `stamp.deleted` (sync tombstone). `db.capture()` filters tombstones
  only, **not** trash.
- `captures_with_image_asset` / `captures_with_audio_asset` filter
  `deleted = 0` only — blob-replacement GC depends on that semantics
  (a trashed capture still "owns" its blob until permanent delete).
- `Workspace::with` locks **synchronously**; it must never run across
  an `.await`.
- `CORE_VERSION`, `crypto::content_hash`, and
  `crypto::is_valid_blob_hash` (64 lowercase hex) are already exported
  from `essencia-core`.

## Decision

1. **New headless crate `crates/essencia-local-api`; zero axum.** The
   HTTP/1.1 server, router, middleware, and percent-decoded query
   parser are built directly on the already-locked `hyper`, `http`,
   `http-body-util`, `hyper-util` (`TokioIo`), `tokio`, `subtle`, and
   `base64`. **Zero new crates.io packages** enter the graph.
2. **One loopback TCP port, two surfaces.** REST:
   `GET /v1/{health,stats,captures,captures/{id},tasks,search,blobs/{hash}}`
   with `{error, message}` JSON errors; MCP Streamable HTTP:
   `POST /mcp` (JSON-RPC 2.0). v1 is **strictly read-only**; any write
   endpoint requires a future ADR.
3. **MCP protocol versions:** advertise
   `["2026-07-28", "2025-11-25", "2025-03-26"]`. `2026-07-28` is the
   signature surface (`server/discover`, `resultType: "complete"`);
   `2025-11-25`/`2025-03-26` keep stateless `initialize` (no
   `Mcp-Session-Id`), notifications answered `202 Accepted` with an
   empty body, and `ping` → `{}`. The version comes from the
   `MCP-Protocol-Version` header or
   `_meta["io.modelcontextprotocol/protocolVersion"]` (default
   `2026-07-28`); an explicit unsupported version is rejected with
   JSON-RPC `-32022` (`UnsupportedProtocolVersionError`, with
   `data.supportedVersions`). Non-POST `/mcp` → `405` + `Allow: POST`.
   Standard codes: `-32700` / `-32600` / `-32601` / `-32602`.
4. **Six read-only tools** — `list_captures`, `get_capture`,
   `list_tasks`, `search`, `get_blob`, `get_stats` — each annotated
   `readOnlyHint: true`, `destructiveHint: false`,
   `idempotentHint: true`, `openWorldHint: false`. `get_blob` supports
   `inline_base64` (MCP image content block for `image/*`); payloads
   above `max_inline_blob_bytes` (default 2 MiB) return
   `isError: true` with the `rest_path` fallback.
5. **Auth & hardening (every route, no bypass):** any request carrying
   an `Origin` header is refused `403 forbidden_origin` (DNS-rebinding
   guard); the Bearer token is compared in constant time (BLAKE3
   digest of both sides + `subtle::ConstantTimeEq`; tokens shorter than
   16 characters are rejected at startup; the plaintext is never
   stored or logged); `X-Content-Type-Options: nosniff` on every
   response; default `Cache-Control: no-store` (blobs opt out with
   `private, max-age=31536000, immutable`); request bodies capped at
   256 KiB (`413` beyond).
6. **Blob serving gate:** a blob is served only when an **active**
   capture references it. New `Database::has_active_asset(hash)`
   filters `deleted = 0 AND deleted_at IS NULL`; the existing refcount
   helpers keep their `deleted = 0`-only semantics untouched (GC
   depends on them). `get_capture` additionally requires
   `trashed_at.is_none()`; trashed, tombstoned, and unknown ids are
   `404`. Hash inputs must be exactly 64 lowercase hex characters.
7. **Task search:** new `Database::search_tasks(query, limit)` —
   whitespace multi-token, case-insensitive `LIKE` over title and
   due label with `ESCAPE '\'` (query `%`/`_`/`\` stay literal),
   `deleted = 0`, `rowid DESC`, blank query → empty.
8. **Sync hygiene:** every `Workspace::with` runs inside
   `tokio::task::spawn_blocking`; DTOs never emit `hlc`,
   `origin_device`, `ai_stamp`, `VaultKey`, or the local `audio_path`.
9. **Graceful shutdown:** a oneshot signal closes the accept loop
   immediately (the listener drops, so new TCP connects are refused at
   once); in-flight connections finish naturally.

## Alternatives considered

- **`axum 0.8` (`default-features = false`)** — rejected: new
  dependency tree, lockfile churn, and a larger NDK footprint for
  ~300 lines of routing/middleware/query parsing on hyper.
- **Write endpoints in v1** — deferred: read-only keeps the attack
  surface minimal; writes need trash/merge semantics review first.
- **Unix socket / Android-only bind** — rejected: loopback TCP is the
  common denominator for desktop, CLI, and MCP clients.

## Consequences

- **Positive:** scriptable read access and MCP agent integration with
  zero dependency churn; small, fully TCP-tested attack surface (27
  integration tests on `127.0.0.1:0` after the 2026-12-21 audit pass,
  up from 19 at acceptance).
- **Negative:** hand-rolled routing and query parsing (bounded,
  covered by tests); blobs are fully buffered in v1 (no streaming);
  MCP sessions are stateless (no resume).
- **Follow-ups (phases 2–4):** UniFFI `LocalApiHandle`, foreground
  `LocalApiService`, Settings > Local API UI, device verification.

## Implementation status (2026-12-21)

Phases 1–3 are implemented and live-verified:

- **Phase 1** — `crates/essencia-local-api` (commit `6314488`) plus an
  audit-hardening pass in the working tree: connection semaphore cap
  (32 concurrent), 10 s header-read timeout (slowloris), MCP method
  check before body read, nested-path (`/v1/blobs/a/b`) 404s, clamped
  list/search limits, dynamic `405` Allow message. 27 integration
  tests passing.
- **Phase 2** — UniFFI `LocalApiHandle` +
  `generate_local_api_token` (`crates/essencia-mobile-ffi/src/local_api.rs`);
  Android `localapi/` package: `LocalApiService` (user-started
  foreground service, default OFF, no background restart),
  `LocalApiStore` (Keystore-wrapped token, masked display),
  `LocalApiStateHolder`. `LocalApiStoreTest` 6/6.
- **Phase 3** — Settings > Local API page (`SettingsLocalApiPage.kt`),
  exactly two cards: **Local API server** (run toggle, Loopback/ADB vs
  LAN reach, port) and **Access** (generate/copy token, copyable plain
  MCP endpoint URL with Bearer header hint — never embedding the real
  secret; client-specific config recipes live in `README.md`).
- **Live verification** — 2026-12-21, Nothing Phone 3a over Tailscale
  (LAN reach mode): 7/7 REST+MCP checks passed; OpenCode v2.6.4
  connected, confirmed all six tools, and executed a live `get_stats`.
  **Resolved (2026-12-21):** MCP `2026-07-28` cache metadata
  (`ttlMs: 300_000`, `cacheScope: "private"`) is now emitted at the top
  level of both `DiscoverResult` (`server/discover`) and
  `ListToolsResult` (`tools/list`) per SEP-2549 so OpenCode connects
  natively without `protocol: "legacy"`.
- **Android 15+ FGS timeout (2026-12-21):** `LocalApiService` overrides
  `onTimeout(startId, fgsType)` to stop cleanly with an honest error
  state/notification instead of faulting at the 6-hour `dataSync` cap.
- **Phase 4** (write endpoints) remains deferred to a future ADR.