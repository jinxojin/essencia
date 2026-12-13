# ADR-0091: Pairing payload v2 — compact binary encoding for scan reliability

Status: accepted (2026-12-13)

## Context

Field reports (2026-12-13): scanning a peer's QR from its bright
screen was unreliable — many attempts, rare reads — even after
exposure compensation and focus fixes. The dominant factor is
payload size: v1 JSON is ~410 base64 chars, forcing a
~version-27 QR (≈117×117 modules). At phone-screen scale the
modules are tiny; screen-to-camera capture adds moiré, focus
hunting, and exposure blow-out on top. Scanner-side tuning
(EV, macro focus, try-harder decode) mitigates but cannot fix
module density.

## Decision

Add **payload v2**: `ESSA2:` + base64url of a compact binary
packing (~125–160 bytes total, ≈170–210 chars — under half of
v1):

```
u8 version=2
device_id   8B raw (hex-decoded)
x25519      32B raw
vault       32B raw
node_id     tag: 0=none | 1=raw32 (64-char hex) | 2=len+utf8
server_url  len+utf8 (0=none)
label       len+utf8
created_at  u64 LE
```

- `PairingPayload::new`/`encode` now emit v2. Decode dispatches
  on prefix and **always accepts v1** (`ESSA1:` JSON), so codes
  from older builds keep working; unknown versions are rejected
  on both paths.
- The fingerprint is version-independent (derived from device
  id + vault key + peer key strings), so a device shows the
  same compare-code before/after the upgrade.
- Structural strictness matches v1 validation: exact-consume
  parsing (trailing bytes rejected), key lengths checked, and
  v2 encode refuses malformed key material up front.

Scanner-side companion changes (same day): QR-only formats and
`TRY_HARDER` + `ALSO_INVERTED` decode hints in
`PairingCaptureActivity`, on top of the macro-focus/EV tuning.

## Consequences

- QR module count drops roughly 117² → ~75² at equal EC level:
  modules are ~1.6× wider on the emitting screen — the single
  biggest scan-reliability lever available without new hardware.
- Desktop builds from the shared core by path dependency, so
  their encode/decode pick up v2 on next build; older desktop
  binaries decode only v1 and will reject v2 codes. Acceptable
  pre-release (no shipped pairings exist yet); coordinated by
  rebuilding desktop against current core. Recorded in TASKS §M4.
- Paste transfer (ADR-0088) is unaffected — v2 strings paste
  and decode identically through the shared path.
