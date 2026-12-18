# Security Policy

## Supported Versions

Security fixes target the latest `0.3.x` release line on `master`. Older tags do not receive backports.

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities (especially anything involving key storage, encrypted pairing/sync, backup import parsing, model downloads, or APK self-updates).

Report vulnerabilities privately using [GitHub Security Advisories](https://github.com/jinxojin/essencia/security/advisories/new). Include:

- Affected version/tag (or commit SHA) and device/OS version
- Clear reproduction steps or proof of concept
- Potential impact

Do **not** include personal captures, vault keys, pairing codes, or keystore credentials in reports.

## Security Model Overview

- **Identity & keys:** Device secret, vault key, and endpoint secret are AES-GCM-wrapped under an Android Keystore key (`DeviceIdentityStore.kt`).
- **Peer Sync:** End-to-end encrypted (`X25519` + `ChaCha20-Poly1305`) over `iroh` QUIC; LAN-only by default unless the user opts into relay.
- **Media & downloads:** Synced blobs are BLAKE3 content-addressed and verified on arrival. Curated model downloads and self-update APKs are verified against pinned SHA-256 digests before use/install.
