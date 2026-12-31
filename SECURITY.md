# Security Policy

## Supported Versions

Security fixes target `master` and the latest release line. The latest release is `v0.7.1` on the `0.7.x` line. Older tags do not receive backports.

## Reporting a Vulnerability

Do **not** open a public GitHub issue for a security vulnerability. This covers key storage, encrypted pairing/sync, backup import parsing, model downloads, custom endpoint handling, and APK self-updates.

Report vulnerabilities privately with [GitHub Security Advisories](https://github.com/jinxojin/essencia/security/advisories/new). Include:

- Affected version/tag (or commit SHA) and device/OS version
- Clear reproduction steps or proof of concept
- Potential impact

Do **not** include personal captures, vault keys, pairing codes, or keystore credentials in reports.

## Security Model Overview

- **Identity & keys:** Essencia wraps the device secret, vault key, and endpoint secret in AES-GCM under an Android Keystore key (`DeviceIdentityStore.kt`).
- **Peer Sync:** Essencia encrypts end to end (`X25519` + `ChaCha20-Poly1305`) over `iroh` QUIC. Sync stays LAN-only unless the user opts into relay.
- **Media & downloads:** Essencia checks synced blobs against their BLAKE3 content address on arrival. Essencia checks curated model downloads and self-update APKs against pinned SHA-256 digests before use or install.
- **Local API:** Every request must present a Bearer token. Essencia rejects requests that carry an `Origin` header. Mutable scopes (`write`, `update`, `delete`) start off. Open Settings > Local API to change them. The Local API binds loopback by default. LAN bind exposes it to your whole network. LAN mode uses plain HTTP. Network observers can then read traffic and the token.
- **Custom endpoint (opt-in):** AI runs on-device by default. You can set a custom OpenAI-compatible endpoint instead. Essencia then sends each capture it processes to that endpoint. Screenshots go too when vision is on. Ask Vault sends its question and matching capture text too. A public provider can read that content under its own policy. Essencia cannot protect content after you send it there.
- **Custom endpoint transport:** Public hosts must use HTTPS. Plain HTTP works only for loopback, LAN, Tailscale, and `.local` hosts. Plain HTTP has no transport encryption. Other devices on that network can read it. Essencia does not follow endpoint redirects.
- **Cleartext exception:** `network_security_config.xml` permits cleartext at platform level. App code limits cleartext to private hosts. Model downloads and update checks still require HTTPS in code. Only the system trust store can verify TLS calls.
- **Endpoint API key:** Essencia encrypts the endpoint API key with AES-256-GCM. An Android Keystore key protects that encryption. Essencia sends the key only in the `Authorization` header. Essencia does not log the key. Essencia scrubs the key from error text.