# ARCHITECTURE.md — Essencia Mobile + shared core

## Crate and component graph

```
┌──────────────────────┐        ┌───────────────────────────┐
│ Essencia Desktop     │        │ Essencia Mobile           │
│ Rust + Iced 0.14     │        │ Kotlin + Compose          │
│ ../essencia-desktop  │        │ android/                  │
└──────────┬───────────┘        └─────────────┬─────────────┘
           │ path/git dep                     │ UniFFI (cargo-ndk .so)
           └───────────► essencia-core ◄──────┘
                            │
                    ┌───────┴────────┐
                    │ migrations/*.sql│  (shared text, both engines)
                    └────────────────┘

essencia-core (this repo, M0)
  diarization (pure, unconditional)
  domain ──▶ hlc ──▶ crypto ──▶ sync ──▶ store (+ store_speakers)
                                     └─▶ ffi
```

`essencia-transport` (M2) will sit *beside* the core, not inside it:
`sync` produces/consumes `EventBatch`, the transport ships opaque bytes over
`iroh` (LAN/QUIC) or HTTPS to a self-hosted Essencia node.

`essencia-mobile-ffi` (proposed, ADR-0006) is the Android cdylib bridge
crate above core + transport: it owns the `TransportHandle` UniFFI object
so Kotlin drives whole Rust sessions without a second transport
implementation, sharing the core `Workspace` (lock-per-operation) with
`CoreHandle`.

## Layer rules inside `essencia-core`

| Module | May import | Must never |
|---|---|---|
| `ids` | std, uuid, serde | anything else |
| `hlc` | std, serde | crypto, store |
| `domain` | ids, hlc | crypto, store, network |
| `crypto` | ids | domain, store, network |
| `sync` | domain, crypto, hlc, ids | store, network |
| `diarization` | std, serde, thiserror | store, ffi, network |
| `store` / `store_speakers` | domain, sync, diarization, rusqlite | ffi, network |
| `ffi` | crypto, ids, pairing, store, engine, sync | rusqlite types leaking out |

The FFI module is a *leaf*: it is allowed to call downward, nothing calls into
it.

## Storage

The desktop owns a SQLx pool; the core owns a `rusqlite` connection. They share
one schema textually:

* `migrations/0001..0010` — byte-for-byte copies of the desktop files
  (`0001_initial`, `0002_timestamps`, `0003_capture_media_and_ai`,
  `0004_capture_tags`, `0005_drop_seeded_demo_events`, `0006_capture_trash`,
  `0007_drop_seeded_smart_collections`, `0008_sync_columns.sql`,
  `0009_local_search_index.sql` [ADR-0109 expanded `captures_fts` +
  `capture_embeddings`], and `0010_tape_speakers.sql` [ADR-0112 local
  `speaker_profiles` + `tape_segments`]). Re-copy, never edit.

`PRAGMA user_version` records the applied migration. WAL and
`foreign_keys = ON` are set on every open.

**Why two engines:** `sqlx` gives the desktop compile-checked async queries but
drags a Tokio runtime into every Android call. `rusqlite` is synchronous, has no
runtime, and its bundled SQLite (with FTS5) builds for every Android ABI without
pulling Tokio. Keeping *schema* shared and *engine* local preserves both
properties (ADR-0001).

## Sync pipeline (as implemented in M0)

```
mutation → HlcClock::tick()                    (hlc.rs)
         → SyncStamp{hlc, device, deleted}     (domain.rs)
         → local row upsert + tags rewrite     (store.rs)
         → serde payload → SealedEnvelope      (sync.rs, crypto.rs)
         → INSERT INTO sync_events             (store.rs)
```

Receive path:

```
peer batch → dedupe by event_id (UNIQUE)
           → open envelope with vault key + AAD(device,event)
           → compare SyncStamp vs local (should_apply)
           → apply row or drop
           → HlcClock::observe(event.hlc)
```

The vault key never leaves the device except inside a QR code. A transport peer
sees only `(event_id, kind, id, op, hlc, device, nonce, ciphertext)`.

## Android shell (M1/M2 — built)

* Thin host, single activity: `EssenciaActivity` (lifecycle, theme state,
  intent extraction) + `ScaffoldScreen` (workspace open, tabs, dock,
  inspector hosting) + per-feature packages (`home/`, `library/`,
  `search/`, `settings/`, `capture/`, `pairing/`, `models/`, `sync/`, …);
  see the shell map in `AGENTS.md`. No fragments; no XML layouts beyond
  the manifest. Tabs mirror desktop (For You / Library / Search /
  Settings, ADR-0013).
* Capture entry points: Quick Settings `TileService` (opens the app),
  `ACTION_SEND`/`SEND_MULTIPLE` share targets (text/image),
  `AccessibilityService.takeScreenshot()` (Android 11+), Essential Key
  scanCode 250 and volume-down gestures, notification actions, and the
  VoiceInteraction assistant. Screenshot combos open the standalone
  composer activity directly (ADR-0039); saving is deferred to send
  (ADR-0052) and processing runs automatically in the foreground
  (ADR-0010) via on-device llama/whisper packs (ADR-0008).
* Capture writes only to the local DB and enqueues an event; sync runs
  in a user-visible foreground session (or on demand) and is cancellable.
* `AccessibilityService` (`canRequestFilterKeyEvents="true"`) runs a
  configurable key state machine (single/hold/double/triple =
  Text/Voice/Open/None, ADR-0037/0038) with hold-to-talk submit on key
  lift (ADR-0065). Shizuku automation is deliberately not shipped;
  freeing single-press is a guided, user-confirmed flow with a
  one-tap restore (ADR-0012).

## Platform / license constraints

* GPL-3.0-or-later for the core, the shells, and the transports; no permissive
  relicensing of upstream code because nothing is forked (see product doc).
* No telemetry, no analytics, no crash SDK, `allowBackup=false`.
* Nothing MCP integration is not the phone's job — that lives on the desktop.
