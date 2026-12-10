# ADR-0007: QR pairing dependencies — ZXing core + zxing-android-embedded

- **Status:** Accepted
- **Date:** 2026-12-10
- **Scope:** Android QR pairing UI (M3): rendering our `ESSA1:` pairing
  payload as a scannable QR code and scanning a peer's QR with the
  camera. No Rust/wire change — the payload format is ADR-0001-era
  `ESSA1` (SYNC_PROTOCOL §2) and already generated/decoded by
  `essencia-core` FFI (`encode_pairing_payload` /
  `decode_pairing_payload`).

## Context

Pairing is the trust bootstrap for the whole sync system
(SYNC_PROTOCOL §2): one QR scan carries device id, X25519 public key,
vault key, and iroh node id out-of-band, and both screens show a
comparable fingerprint. The mobile shell currently has no QR capability
in either direction, and no camera code at all.

Constraints (AGENTS.md): any new dependency needs this ADR first;
Apache-2.0/MIT only without extra review (GPL-3.0-or-later project);
no dependency that phones home (camera/QR libraries are on-device);
the shell must stay thin — QR *rendering/scanning* is presentation and
platform access, while payload semantics stay in `essencia-core`.

## Decision

1. **Add `com.google.zxing:core` (Apache-2.0)** for QR *generation*
   (`QRCodeWriter` → `BitMatrix`, rendered to a Compose `Image` via
   `Bitmap`) — and as the decode engine under the scanner.
2. **Add `com.journeyapps:zxing-android-embedded` (Apache-2.0)** for
   *scanning*: its `ScanContract`/`ScanOptions` ActivityResult API and
   scanner activity (camera handling + permission request live inside
   the library). Results come back as plain text into the same FFI
   decode path as everything else.
3. The QR matrix conversion (pure ZXing `BitMatrix` ↔ booleans) is a
   shell utility with a JVM unit test (encode → decode round-trip);
   Bitmap creation stays in Android code, untestable headlessly like
   the rest of the shell.
4. **Vault adoption rule (v1):** scanning a peer whose payload vault
   differs from ours is allowed only when this device has no local
   captures yet; then the scanned vault key replaces ours in
   Keystore-wrapped storage and the workspace reopens under it.
   With local captures present it is refused with an honest message
   (a reset flow is a later step) — silently mixing vaults would
   strand sealed events undecryptable by the peer. Same-vault
   pairing (re-pair, phone-shows-QR flow) always just records the
   paired device.
5. **Unpair:** add `remove_paired_device` to core store + FFI
   (DELETE row; the peer's sealed events already applied stay — they
   are history, per PRINCIPLES §5 tombstone rule; unpairing removes
   the device from future auth/GC quorum per ADR-0005).

## Consequences

- **Positive:** both pairing directions work (show ours, scan theirs)
  with one well-known, license-clean, offline library pair; payload
  semantics remain single-sourced in Rust; fingerprint comparison
  happens before anything is persisted.
- **Negative / accepted:** two Gradle dependencies to track (notices
  below); `zxing-android-embedded` brings its own scanner activity +
  camera permission flow, whose runtime behavior cannot be verified
  on this machine (no emulator/device) — compile/lint/unit-verified
  only, exactly like the rest of the shell; the embedded scanner's
  camera stack is heavier than hand-rolled Camera2 would be, traded
  for not hand-rolling a camera pipeline unverifiably.

## Rejected alternatives

- **Hand-rolled QR encoder/decoder:** QR encoding/decoding is
  error-prone to implement correctly (Reed–Solomon, masking, modes);
  unaudited hand-rolled crypto-adjacent code for the trust bootstrap
  is the wrong place to save a dependency.
- **CameraX + ZXing-core decode by hand:** viable but several hundred
  lines of lifecycle/permission/frame plumbing that cannot be
  exercised without a device; the embedded library is the boring,
  maintained path.
- **Text-only payload paste (no camera):** kept as the honest error
  path for invalid scans, but as the *only* path it fails the
  product's core pairing promise ("one QR scan", SYNC_PROTOCOL §2).
- **Rust `qrcode` crate for generation:** would put presentation
  (bitmap sizing) in Rust and still need a Kotlin scanner; splitting
  the two directions across languages doubles the surface for no gain.
