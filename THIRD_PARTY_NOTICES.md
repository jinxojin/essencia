# THIRD_PARTY_NOTICES.md — Essencia Mobile

Essencia Mobile and `essencia-core` are GPL-3.0-or-later (see `LICENSE`).
This file tracks third-party licenses for the crates actually declared in
this workspace. Update it whenever a dependency is added, removed, or
re-licensed (per `docs/PRINCIPLES.md` §10). Versions/licenses below were
read from the resolved `Cargo.lock` / crates.io manifests; the full
transitive graph is in `Cargo.lock`.

## Core dependencies (`crates/essencia-core`)

| Crate | Version | License | Notes |
|---|---|---|---|
| base64 | 0.22.1 | MIT OR Apache-2.0 | |
| blake3 | 1.8.9 | CC0-1.0 OR Apache-2.0 OR Apache-2.0 WITH LLVM-exception | Content hashing |
| chacha20poly1305 | 0.11.0 | Apache-2.0 OR MIT | Sealed envelopes |
| getrandom | 0.3.4 | MIT OR Apache-2.0 | |
| rusqlite | 0.43.0 | MIT | Bundled SQLite |
| libsqlite3-sys | 0.40.0 | MIT | via rusqlite `bundled` |
| serde / serde_json | 1.0.230 / 1.0.157 | MIT OR Apache-2.0 | |
| thiserror | 2.0.21 | MIT OR Apache-2.0 | |
| uniffi | 0.33.0 | **MPL-2.0** | UniFFI boundary. **License-review item:** ADR-0001 described the set as "MIT/Apache-2.0 or dual" — `uniffi` is MPL-2.0. Its notices must ship with distributions and the combination needs explicit MPL §5.2 review before first release (see TASKS pre-M1). |
| uuid | 1.29.3 | Apache-2.0 OR MIT | v7 ids |
| x25519-dalek | 3.0.0 | BSD-3-Clause | Device identity |
| zeroize | 1.9.2 | Apache-2.0 OR MIT | Key hygiene |

## Transport dependencies (`crates/essencia-transport`, feature-gated)

| Crate | Version | License | Notes |
|---|---|---|---|
| blake3 | 1.8.9 | CC0-1.0 OR Apache-2.0 OR Apache-2.0 WITH LLVM-exception | Direct dep for incremental hashing in the streaming blob sender (slice 7); already used via essencia-core |
| iroh | 1.6.0 | MIT OR Apache-2.0 | Optional, feature `iroh` (ADR-0002/0003) |
| tokio | 1.54.1 | MIT | Optional, only via the `iroh` feature |
| mdns-sd | 0.22.1 | Apache-2.0 OR MIT | Optional, feature `lan-discovery` (ADR-0004) |

## Bridge crate (`crates/essencia-mobile-ffi`, Android only)

No new dependencies: it composes `essencia-core` (`store`+`ffi`) and
`essencia-transport` (`iroh`+`lan-discovery`) above — see ADR-0006.

## Android shell dependencies (`android/app/build.gradle.kts`)

| Dependency | Version | License | Notes |
|---|---|---|---|
| JNA (`net.java.dev.jna:jna` @aar) | 5.14.0 | Apache-2.0 / LGPL-2.1-or-later | Required by UniFFI Kotlin bindings on Android |
| ZXing core (`com.google.zxing:core`) | 3.5.3 | Apache-2.0 | QR generation for pairing (ADR-0007) |
| zxing-android-embedded (`com.journeyapps`) | 4.3.0 | Apache-2.0 | QR scanning activity/contract for pairing (ADR-0007) |

## Fonts, assets, references

- No fonts or media assets are bundled in this repo yet. The Android shell
  must reuse the desktop's OFL-1.1 families (Geist, Geist Mono, Doto,
  Newsreader — see desktop `THIRD_PARTY_NOTICES.md`) rather than bundling
  new copies; **never** bundle Nothing proprietary typefaces (NDot/NType/
  Lettera) or any Nothing assets/trademarks.
- Nothing OS / Essential Space are referenced in docs as design
  inspiration only. No affiliation with Nothing Technology Ltd.
