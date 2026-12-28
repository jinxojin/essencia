# ADR-0110: Vault-key recovery envelope (ESSAKEY1) and rotation UX

Status: accepted (2026-12-28) — the maintainer signed off on the
envelope format, the Argon2id KDF, and the single `argon2` 0.6
dependency on 2026-12-28, so Step 2b (§6) executes. Step 2b-1 shipped
the core codec and the narrow FFI functions; §6.3 Android UI
(Step 2b-2) and the §6.4 desktop mirror plus the shared golden vector
(desktop Phase 6c) both landed 2026-12-28, closing HANDOFF D12 — the
release gate on the shared vector run is cleared.

Related: ADR-0107 (vault-key lifecycle — this ADR ratifies its §4
proposal), ADR-0036/0075/0096 (backup export/import — the plaintext
path this envelope must never join), ADR-0090 (vault merge on pairing),
ADR-0091 (ESSA2 pairing payload), ADR-0108 (first-install onboarding —
the restore entry point), `docs/DESKTOP_HANDOFF.md` D12 (shared golden
vectors + restore acceptance), PRINCIPLES §6.

## 1. Gate — why this ADR exists

ADR-0107 §4 gates vault-key recovery crypto and UI on maintainer
sign-off before adding a crate or writing code. This ADR is that
sign-off request: it fixes the envelope format, the KDF choice, the
dependency addition, the hard invariants, and the Step 2b UX plan, so
the maintainer approves one concrete slice instead of an open-ended
"export UI" item. Until sign-off: no crate, no FFI, no UI, no manifest
change.

## 2. Repo facts verified before drafting

- Workspace crypto deps (root `Cargo.toml`, `[workspace.dependencies]`):
  `chacha20poly1305 = "0.11"`, `blake3 = "1.8"`, `getrandom = "0.4"`,
  `base64 = "0.23"`, `zeroize = "1.9"`. **No KDF crate exists** — no
  argon2, scrypt, or pbkdf2 anywhere in `Cargo.lock`.
- The vault key is 32 bytes (`crates/essencia-core/src/crypto.rs`
  `KEY_LEN = 32`), carried as a URL-safe base64 string in the pairing
  payload (`crates/essencia-core/src/pairing.rs` `vault_key`,
  `URL_SAFE_NO_PAD`).
- `SyncEngine::rewrap_vault` (`crates/essencia-core/src/engine.rs`)
  re-seals the whole log atomically under a new vault key; it is tested
  and FFI-exposed, and its only shipped caller is the ADR-0090
  pairing-merge choice.
- v1 key storage stays as ADR-0107 §1 documents it: Keystore-wrapped
  AES-GCM in `DeviceIdentityStore.kt` / `VaultCipher.kt`, platform
  backup fully excluded, `backup.json` never carries the key.
- `chacha20poly1305` 0.11 exports `XChaCha20Poly1305` and `XNonce`
  (192-bit / 24-byte nonce) — the AEAD for this envelope needs **zero**
  new crates beyond the KDF.

## 3. Decision — the ESSAKEY1 envelope

A user-initiated export writes one JSON file named `.essencia-key` to a
user-chosen location (Storage Access Framework). Nothing else ships:
no sidecar, no companion entry inside the backup folder.

### 3.1 Outer envelope (plaintext fields)

```json
{
  "format": "ESSAKEY1",
  "kdf": {
    "alg": "argon2id",
    "memory_kib": 65536,
    "iterations": 3,
    "parallelism": 1,
    "salt_b64": "<16 random bytes, base64>"
  },
  "cipher": {
    "alg": "xchacha20poly1305",
    "nonce_b64": "<24 random bytes, base64>"
  },
  "ciphertext_b64": "<sealed payload>"
}
```

- `format` is the magic string; import rejects any other value with one
  honest error.
- KDF parameters live in the envelope so import can verify them and a
  future ADR can migrate parameters without breaking old files.
- `salt_b64`: 16 random bytes from `getrandom` 0.4.
- `nonce_b64`: 24 random bytes from `getrandom` 0.4, fresh per export.

### 3.2 Sealed payload (decrypted JSON)

```json
{
  "vault_key_b64": "<URL-safe base64 of the 32-byte vault key>",
  "created_at": "<RFC 3339 UTC export timestamp>",
  "device_id": "<exporting device public pairing id>"
}
```

`vault_key_b64` uses the same encoding as the pairing payload's
`vault_key`. The payload carries exactly these three fields — no
records, no secrets beyond the key itself.

### 3.3 KDF — Argon2id

- New workspace dependency: `argon2 = "0.6"` — the **only** crate this
  ADR adds. Version 0.6.0, license MIT OR Apache-2.0 (both permitted by
  inherited rule 1), pure Rust, MSRV 1.85 vs the workspace floor 1.94 —
  no conflict.
- Parameters: Argon2id, memory 65536 KiB (64 MiB), iterations 3,
  parallelism 1 — above the OWASP password-storage minimum (19 MiB / 2
  iterations), feasible on current phones.
- The 32-byte KDF output is the sealing key. Zeroize the derived key and
  every passphrase buffer after use (`zeroize` 1.9, already in the
  workspace).

### 3.4 AEAD — XChaCha20-Poly1305

- `XChaCha20Poly1305` from the existing `chacha20poly1305 = "0.11"`
  with a 24-byte `XNonce` — zero new crates.
- Import re-derives the key from the stored parameters, opens the
  envelope, and on success adopts the vault key into
  `DeviceIdentityStore`. A wrong passphrase fails Poly1305
  authentication; import shows one copyable error and never
  distinguishes "wrong passphrase" from "corrupt file" (no oracle).

### 3.5 Optional D12 extension (not in the ratified minimum)

`docs/DESKTOP_HANDOFF.md` D12 asks for an optionally sealed
`sync_events` snapshot so a restored device can bootstrap without the
old device. That field stays out of the ESSAKEY1 minimum above; it
ships only together with the shared golden-vector suite both repos run
(D12 acceptance). The three-field payload above is what sign-off
ratifies.

## 4. Dependency addition (needs this sign-off)

| Crate | Version | License | Role |
| --- | --- | --- | --- |
| argon2 | 0.6.0 | MIT OR Apache-2.0 | Argon2id passphrase KDF for the recovery envelope |

On sign-off: add `argon2 = "0.6"` to `[workspace.dependencies]`, wire
it into `essencia-core` only (transports and the pure-core boundary stay
untouched), and record it in `THIRD_PARTY_NOTICES.md` in the same
commit (repo rule 4 / inherited rule 1).

## 5. Hard invariants

1. **Never plaintext inside `backup.json`.** No vault-key material —
   plaintext or ESSAKEY1 envelope — enters `backup.json`, the backup
   folder, or any ADR-0036/0075/0096 export path. The envelope exists
   only where the user puts it (PRINCIPLES §6; ADR-0107 §2.3).
2. **Passphrase floor with honest feedback.** Export requires at least
   12 characters. The sheet shows a live entropy estimate in bits and
   blocks export below a 60-bit floor with a copyable error. The
   passphrase is never logged, never persisted, and zeroized after
   derivation.
3. **Honest rotation caveat.** Rotation re-seals the current log via
   `rewrap_vault` and issues a new vault key through pairing. Events
   sealed earlier remain readable under the old key: rotation limits
   future exposure and does not retroactively protect old events (ADR-0107
   §4.2). The UI states this before the user confirms.
4. **Explicit user action only.** Export, import, and rotation are
   user-initiated foreground actions — never automatic, never
   background, no wake lock, no polling (battery rules).
5. **Import never silently replaces a live vault key.** On a device that
   already holds a vault, import requires explicit confirmation of the
   overwrite; on a fresh install it restores the key and re-pairs
   (ADR-0108 onboarding entry point; D12 acceptance).
6. **Desktop parity before either side ships.** Identical envelope
   format and shared golden vectors — fixed-key sealed envelopes both
   repos run — are a precondition (ADR-0107 §4.1; D12).

## 6. Step 2b implementation plan (after sign-off only)

1. **Core:** `essencia-core` gains a `vault_envelope` module — seal /
   unseal, the Argon2id KDF wrapper, unit tests, and the golden-vector
   fixtures. Add `argon2 = "0.6"` to the workspace.
2. **FFI:** narrow plain-data functions only — export takes the
   passphrase and returns envelope bytes; import takes envelope bytes
   and the passphrase and returns the vault key. Errors stay
   secret-free `CoreError` values.
3. **Android UI (Step 2b):** Settings → Sync gains a "Vault key backup"
   group (existing detail-page pattern, ADR-0014/0028 — no new screen
   family):
   - **Export recovery key** → passphrase sheet (passphrase, confirm,
     entropy meter) → SAF create-document `.essencia-key`.
   - **Restore recovery key** → fresh-install onboarding path plus
     Settings: pick file → passphrase → adopt key → re-pair.
   - **Rotate vault key** → caveat dialog (invariant 3) → generate new
     key → `rewrap_vault` on this device → distribute through the
     pairing QR/code → offer a fresh envelope export.
   - Every error and status banner copyable or one-tap Copy (design
     rules); Execute-yellow budget respected (one Execute action per
     sheet).
4. **Docs and parity:** README, `docs/COMPONENTS.md`, the UI skill, and
   affected screenshots per repo rule 8; TASKS.md closes the open v2
   recovery/rotation item when the feature ships; desktop mirror runs
   the golden-vector suite (D12).
5. **Verification:** core envelope tests + both-repo vector suite,
   Paparazzi goldens for the new sheets, and the device E2E
   restore-to-new-device flow.

## 7. What this ADR does NOT do

- No revocation model — ADR-0107 §4.3 keeps it a future ADR.
- No change to the pairing payload, the SQL schema, or the `backup.json`
  format.
- No crate added, no code written, no UI shipped before sign-off.

## 8. Consequences

- **On sign-off:** one new workspace dependency (`argon2` 0.6), a
  `THIRD_PARTY_NOTICES.md` entry, the core envelope module, the
  Settings → Sync UI above, and the desktop mirror with shared vectors.
- **On rejection:** the ADR-0107 v1 limits stay as documented; nothing
  in this repo changes.
