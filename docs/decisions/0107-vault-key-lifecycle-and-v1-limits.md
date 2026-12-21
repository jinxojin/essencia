# ADR-0107: Vault-key lifecycle — v1 storage, explicit v1 limits, v2 recovery proposal

Status: accepted as the v1 documentation decision (2026-12-21). The v2
encrypted recovery export + rotation UX in §4 is a **proposal only**: no
envelope format is ratified and no key-export/rotation crypto or UI is
implemented until maintainer sign-off. This ADR closes the pre-M1
"vault-key recovery UX" open item (PRINCIPLES §6, TASKS.md pre-M1 list)
by documenting the v1 limits honestly instead of shipping unratified
export UI.

## 1. Context — what v1 actually does (verified in-repo)

Storage of the vault key on Android:

- `DeviceIdentityStore.kt` keeps the device id in plain preferences (it
  is public pairing material) and stores the device secret, vault key,
  and iroh endpoint secret in `SharedPreferences essencia_identity`
  **only** as AES-GCM ciphertext (`base64(iv):base64(ciphertext)`,
  `VaultCipher.kt`). The wrapping key is an Android Keystore
  AES-256-GCM key (alias `essencia_vault_key`, encrypt/decrypt
  purpose); per the store's contract, secrets never touch disk in the
  clear and never enter the database.
- Platform exclusion: `AndroidManifest.xml` sets `allowBackup="false"`,
  `fullBackupContent=@xml/backup_rules`, and
  `dataExtractionRules=@xml/data_extraction_rules`; both rule files
  exclude every domain (`root`, `file`, `database`, `sharedpref`,
  `external`) from cloud backup, device transfer, and full backup. The
  vault-key ciphertext and the Keystore wrapper therefore never leave
  the device via any platform path.

Key flow in v1:

- Fresh install: `WorkspaceSession.openWorkspace()` generates a fresh
  vault key and persists it through `DeviceIdentityStore.save`.
- Pairing: the ESSA QR/code payload carries the peer's `vault_key`
  (`crates/essencia-core/src/pairing.rs`); the QR is the trust channel
  (`docs/SYNC_PROTOCOL.md`), so a scanning device adopts the peer's
  vault key into its identity store (`WorkspaceSession.kt` saves the
  adopted/merged vault).
- Vault conflict on pairing (ADR-0090): the user chooses **merge** —
  `core.rewrapVault(peerVault)` re-seals the whole local log under the
  peer vault (`PairingScreen.kt` "Merge & pair") — or **erase & adopt**.
- `SyncEngine::rewrap_vault` (`crates/essencia-core/src/engine.rs`)
  re-seals every sealed event to the new vault atomically (event ids,
  headers, and seq order preserved; one unopenable event aborts with
  the log untouched), is covered by
  `engine::tests::rewrap_vault_reseals_log_and_keeps_records`, and is
  exposed over FFI (`ffi/handle.rs rewrap_vault`). Its only shipped
  caller is the ADR-0090 pairing-merge choice.
- Unpair: `Database::remove_device` (`crates/essencia-core/src/store.rs`)
  deletes the `paired_devices` row and that peer's outbound resume
  cursor; already-applied sealed events stay in the append-only log and
  the device loses future authentication/GC-quorum standing.

## 2. Decision — v1 limits are documented, not hidden

The v1 vault-key lifecycle has exactly these properties, stated
plainly in README, Settings → Sync, and this ADR:

1. **No revocation.** Unpairing removes authentication standing but
   cannot take the key back: the unpaired device keeps its own copy of
   the vault key (nothing in core invalidates a retained key — there is
   no revocation code path). The only practical containment for a
   retained key is rotating the vault (§4.2) and re-pairing everyone
   under the new vault.
2. **Uninstall loses the key unless a paired peer remains.** Platform
   backup and device transfer are fully excluded and the Keystore
   wrapper dies with the app, so there is no platform recovery path.
   Reinstalling recovers the key **only** by re-pairing with a device
   that still holds the vault (QR/code carries it out of band). With no
   paired peer, the vault key and all device-local data are lost.
3. **`backup.json` is not key recovery.** The export/import-merge folder
   (ADR-0036/0075/0096) is a records-only plaintext export
   (Markdown + JSON + `media/<hash>` sidecars); it never contains the
   vault key, and PRINCIPLES §6 forbids silently treating it as an
   encrypted recovery path.
4. **No in-app key export or rotation UI in v1.** The vault key enters
   or leaves a device only through the pairing QR/copyable pairing code.
   `rewrap_vault` exists in core + FFI but ships only wired into the
   ADR-0090 pairing-merge choice.

## 3. What this ADR does NOT do

- No new cryptography, no key-export UI, no rotation UI, no new
  dependencies, no manifest/extraction-rule changes.
- No claim of capability that does not exist in code.

## 4. v2 proposal (pending maintainer sign-off — do not implement yet)

1. **Encrypted recovery export/import.** A user-initiated export writes
   a sealed envelope carrying the vault key (and, per
   `docs/DESKTOP_HANDOFF.md` D12, optionally a sealed `sync_events`
   snapshot for restore-to-new-device bootstrap), protected by a
   user-chosen passphrase via a KDF, saved to a user location. Import
   on a fresh install restores the key, re-pairs, and converges
   without the old device (D12 acceptance). The envelope format and
   KDF choice need a ratified amendment plus shared golden vectors
   across both repos. Never plaintext inside `backup.json`.
2. **Rotation UX.** User-initiated vault rotation reusing the tested
   `rewrap_vault` on each device, with the new vault key distributed
   through pairing; honest caveat: previously sealed events remain
   readable under the old key, so rotation limits future exposure but
   does not retroactively protect old events. Desktop mirror required
   (TASKS.md coordination item).
3. **Revocation model.** True revocation of a retained key needs a
   signed-revocation channel that v1 does not have; the interim
   containment is rotate + re-pair (item 2). A standalone revocation
   design stays a future ADR.

## 5. Consequences

- README, `docs/decisions/README.md`, TASKS.md, and Settings → Sync
  carry the honest v1 limits (no volatile counts).
- TASKS.md keeps the v2 encrypted recovery-export/rotation UI open,
  explicitly pending maintainer approval of the envelope format.
- Zero code-behavior change in this slice: documentation + one
  minimal honesty line in Settings → Sync.