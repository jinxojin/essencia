# Security Policy

## Supported Versions

Security fixes target the latest `0.6.x` release line on `master`. Older tags do not receive backports.

## Reporting a Vulnerability

Do **not** open a public GitHub issue for a security vulnerability. This covers key storage, encrypted pairing/sync, backup import parsing, model downloads, and APK self-updates.

Report vulnerabilities privately with [GitHub Security Advisories](https://github.com/jinxojin/essencia/security/advisories/new). Include:

- Affected version/tag (or commit SHA) and device/OS version
- Clear reproduction steps or proof of concept
- Potential impact

Do **not** include personal captures, vault keys, pairing codes, or keystore credentials in reports.

## Security Model Overview

- **Identity & keys:** Essencia wraps the device secret, vault key, and endpoint secret in AES-GCM under an Android Keystore key (`DeviceIdentityStore.kt`).
- **Peer Sync:** Essencia encrypts end to end (`X25519` + `ChaCha20-Poly1305`) over `iroh` QUIC. Sync stays LAN-only unless the user opts into relay.
- **Media & downloads:** Essencia checks synced blobs against their BLAKE3 content address on arrival. Essencia checks curated model downloads and self-update APKs against pinned SHA-256 digests before use or install.
- **Local API:** Every request must present a Bearer token. Essencia rejects requests that carry an `Origin` header. Mutable scopes (`write`, `update`, `delete`) start off. Open Settings > Local API to change them.