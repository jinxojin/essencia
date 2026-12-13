# ADR-0090: Vault conflict on pairing — merge (re-seal) or erase, user chooses

Status: accepted (2026-12-13)

## Context

Pairing with a peer whose vault differs from this phone's was
previously **blocked** whenever the phone held local data
(ADR-0007 adoption rule: adopt only on empty devices; the confirm
dialog offered no path forward). In practice both devices hold
data — the phone has captures made offline, the desktop has its
workspace — so first pairing deadlocked with no remedy short of
deleting app data.

Inspection of the core showed the vault key's actual scope:
local entity rows are plaintext SQLite columns; the vault seals
only `sync_events` payloads (the sync log). `SyncEngine::load`
does not verify the vault against the DB — it simply uses it to
seal new events. Two vaults are therefore not two databases;
they are two sealings of one history format.

## Decision

When pairing presents a different vault and this phone has
local data, the confirm dialog offers a user choice
(maintainer decision 2026-12-13):

1. **Merge & pair (default Execute).** Core `rewrap_vault`:
   every sync-log payload is opened under the current vault and
   re-sealed under the peer vault (`SyncEvent::reseal`), in one
   transaction, then the live engine adopts the peer vault.
   Event ids, headers, seq order, and peer cursors are
   unchanged; all records, stamps, and media blobs are
   preserved. Sync then converges both histories under the one
   vault through the normal HLC merge. The phone persists the
   peer vault key in its identity store (next launch opens
   under it; the live handle needs no reopen). An unopenable
   payload aborts before any write.
2. **Erase this phone & pair (Destructive, two-step arm).**
   The old handle closes, the DB (+WAL/SHM) is deleted, and the
   workspace reopens fresh under the peer vault; the pairing
   record is written on the fresh DB. Phone-only data is lost —
   the warning copy says so and the action is armed in two
   taps. This is "overwrite phone with desktop's vault".
3. Unchanged: same-vault pairing records directly; empty phone
   still adopts directly (no wipe needed).

## Consequences

- First pairing works in the realistic both-have-data case
  without data loss (merge) and with an explicit destructive
  alternative (erase) — no more deadlock.
- **Reverse overwrite is a desktop-side mirror:** making the
  desktop adopt the *phone's* vault (wipe desktop, or re-seal
  desktop log to the phone vault) cannot be done from the
  phone. Tracked as a desktop coordination item (TASKS §M4 /
  DESIGN_SYNC): desktop needs the same `rewrap_vault` offer in
  its pairing UI, which the shared core now provides.
- Migration safety relies on the all-or-nothing re-seal: if any
  logged payload fails to open under the current vault, nothing
  is rewritten and the engine keeps the old vault.
