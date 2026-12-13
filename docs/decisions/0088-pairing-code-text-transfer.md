# ADR-0088: Pairing code as copyable text + paste entry on mobile

Status: accepted (2026-12-13)

## Context

Desktop-readiness audit for the phone↔desktop LAN gate (2026-12-13)
found the human code-transfer path broken in both directions
despite a compatible protocol: desktop shows its `ESSA1:` code as
copyable text but renders no QR in its UI, while mobile ingested
pairing codes by camera scan only and showed its own code only as
a QR image. No convenient way existed to move a code from one
device into the other, which blocks the ADR-0003 §5 gate test
before transport even starts.

## Decision

Mobile-side fix (desktop QR display remains a desktop-team
coordination item):

1. **Show the code as text.** The SHOW CODE card keeps the QR and
   fingerprint, and adds the full `ESSA1:` string in a selectable
   mono block with a "Copy pairing code" button (explicit tap,
   confirmation message). Desktop ingests by paste, so this is
   the phone→desktop transfer path.
2. **Paste entry.** The SCAN card gains a labelled paste field +
   "Pair from code" button feeding the *same* decode → confirm
   dialog → persist flow as a scan (one shared `onCodeText`
   path; draft clears on successful decode). This is the
   desktop→phone path while desktop shows text only.
3. No protocol or payload change: same `ESSA1` format, same
   fingerprint gate, same vault-adoption rules.

## Consequences

- Either direction now has a working transfer path once the
  desktop app binds/serves sync sessions (its remaining WIP).
- The LAN gate test can be driven end-to-end by hand: copy code
  one way, paste/scan the other, compare fingerprints, sync.
- Desktop rendering its QR in Settings (service function already
  exists) would additionally enable scan-only phone→desktop;
  tracked as a coordination item, not a mobile blocker.
