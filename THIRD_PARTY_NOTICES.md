# THIRD_PARTY_NOTICES.md — Essencia Mobile

Essencia Mobile and `essencia-core` are GPL-3.0-or-later (see `LICENSE`).
This file tracks third-party licenses for the crates actually declared in
this workspace. Update it whenever a dependency is added, removed, or
re-licensed (per `docs/PRINCIPLES.md` §10). Versions/licenses below were
read from the resolved `Cargo.lock` / crates.io manifests; the full
transitive graph is in `Cargo.lock`. `scripts/check-notices.py`
(wired into release Gate A) fails when a table version drifts from
`Cargo.lock` or the Gradle pins.

## Core dependencies (`crates/essencia-core`)

| Crate | Version | License | Notes |
|---|---|---|---|
| argon2 | 0.6.0 | MIT OR Apache-2.0 | Argon2id passphrase KDF for the ESSAKEY1 recovery envelope (ADR-0110 §4, the one crate that slice adds). Transitive: base64ct 1.8.3 (Apache-2.0 OR MIT), blake2 0.11.0, cpufeatures 0.3.1, password-hash 0.6.1 (all MIT OR Apache-2.0). Pure Rust; `essencia-core` only, so it never enters a transport build. |
| base64 | 0.23.1 | MIT OR Apache-2.0 | |
| blake3 | 1.8.9 | CC0-1.0 OR Apache-2.0 OR Apache-2.0 WITH LLVM-exception | Content hashing |
| chacha20poly1305 | 0.11.0 | Apache-2.0 OR MIT | Sealed envelopes |
| getrandom | 0.4.4 | MIT OR Apache-2.0 | |
| chrono | 0.4.46 | MIT OR Apache-2.0 | Timestamps (store feature) |
| rusqlite | 0.44.0 | MIT | Bundled SQLite |
| libsqlite3-sys | 0.41.0 | MIT | via rusqlite `bundled` |
| serde / serde_json | 1.0.230 / 1.0.157 | MIT OR Apache-2.0 | |
| thiserror | 2.0.27 | MIT OR Apache-2.0 | |
| uniffi + family (uniffi, uniffi_bindgen, uniffi_core, uniffi_internal_macros, uniffi_macros, uniffi_meta, uniffi_parse_rs, uniffi_pipeline, uniffi_udl) | 0.33.0 | **MPL-2.0** | UniFFI boundary (behind the optional `ffi` feature in `essencia-core`; desktop consumes the core with `default-features = false` and links none of it). Reviewed 2026-12-15 in ADR-0100: Essencia is a Larger Work under MPL §3.3 distributed under GPL-3.0-or-later; no crate in the family carries the Exhibit B "Incompatible With Secondary Licenses" notice, so recipients may further distribute the `uniffi` portions under MPL-2.0 **or** GPL-3.0-or-later. See "MPL-2.0 (`uniffi` family)" below. |
| uuid | 1.30.0 | Apache-2.0 OR MIT | v7 ids |
| x25519-dalek | 3.0.0 | BSD-3-Clause | Device identity |
| zeroize | 1.9.2 | Apache-2.0 OR MIT | Key hygiene |

## MPL-2.0 (`uniffi` family)

The nine `uniffi*` 0.33.0 crates above are used **unmodified**
(pinned in `Cargo.lock`, fetched from crates.io; no patches or
vendoring). This Source Code Form is subject to the terms of the
Mozilla Public License, v. 2.0. If a copy of the MPL was not
distributed with this file, you can obtain one at
https://mozilla.org/MPL/2.0/ (Exhibit A notice, reproduced per
MPL §3.4).

How to obtain the Source Code Form (MPL §3.1/§3.2): each crate at
version 0.33.0 from crates.io (`cargo` registry source
`index.crates.io`) or from the upstream project,
https://github.com/mozilla/uniffi, at the 0.33.0 release. This
project's own GPL-3.0-or-later source for any release is the public
repository at that release tag, with `Cargo.lock` pinning the exact
`uniffi*` versions above. Essencia as a whole is a Larger Work
(MPL §3.3): it is distributed under GPL-3.0-or-later, and because
no `uniffi*` crate is "Incompatible With Secondary Licenses", you
may further distribute the `uniffi` portions under MPL-2.0 or
under GPL-3.0-or-later, at your option. Full review: ADR-0100.

## Transport dependencies (`crates/essencia-transport`, feature-gated)

| Crate | Version | License | Notes |
|---|---|---|---|
| blake3 | 1.8.9 | CC0-1.0 OR Apache-2.0 OR Apache-2.0 WITH LLVM-exception | Direct dep for incremental hashing in the streaming blob sender (slice 7); already used via essencia-core |
| iroh | 1.7.0 | MIT OR Apache-2.0 | Optional, feature `iroh` (ADR-0002/0003) |
| tokio | 1.55.0 | MIT | Optional, only via the `iroh` feature |
| mdns-sd | 0.23.1 | Apache-2.0 OR MIT | Optional, feature `lan-discovery` (ADR-0004) |

## Inference dependencies (`crates/essencia-inference`, feature-gated)

Only compiled with `native-llama` / `native-whisper` (ADR-0008 slice 1
spike, 2026-12-11); the default build links none of this. Both sys
crates compile pinned C/C++ sources at build time via CMake — those
bundled sources carry their own licenses below.

| Crate | Version | License | Notes |
|---|---|---|---|
| llama-cpp-2 | 0.1.161 | MIT OR Apache-2.0 | Text engine bindings (feature `native-llama`) |
| llama-cpp-sys-2 | 0.1.161 | MIT OR Apache-2.0 | Bundles llama.cpp + ggml sources (MIT, see its `llama.cpp/LICENSE`) built via CMake; `android-static-stdcxx` + `common` features used |
| whisper-rs | 0.16.0 | Unlicense | Speech bindings (feature `native-whisper`) |
| whisper-rs-sys | 0.15.0 | Unlicense | Bundles whisper.cpp + ggml sources (MIT, see its `whisper.cpp/LICENSE`) built via CMake |

Build-time only (not linked into shipped binaries): `cmake` 0.1.58
(MIT OR Apache-2.0) and `bindgen` 0.72.1 (BSD-3-Clause) generated by the
sys crates above are superseded — actual resolved versions are in
`Cargo.lock`. NOTE for the slice-3 bridge wiring: the two sys crates
each bundle a *separate* ggml copy; they cannot be statically linked
into one binary (duplicate `ggml_*` symbols — spike finding), so
deployment is two shared libraries (see ADR-0008 spike outcome).

## Local API dependencies (`crates/essencia-local-api`)

Zero new crates.io packages were added for the local HTTP + MCP server
(ADR-0105/0106): all six crates below already enter the workspace
`Cargo.lock` transitively via `iroh`, and `chrono` is already locked
via `essencia-core`'s `store` feature.

| Crate | Version | License | Notes |
|---|---|---|---|
| bytes | 1.12.2 | MIT | HTTP body buffers |
| http | 1.6.0 | MIT OR Apache-2.0 | HTTP types |
| http-body-util | 0.1.5 | MIT | Body combinators |
| hyper | 1.13.1 | MIT | HTTP/1.1 server |
| hyper-util | 0.1.22 | MIT | Tokio integration |
| subtle | 2.6.1 | BSD-3-Clause | Constant-time bearer token comparison |

## Bridge crate (`crates/essencia-mobile-ffi`, Android only)

| Crate | Version | License | Notes |
|---|---|---|---|
| libc | (Cargo.lock) | MIT OR Apache-2.0 | `dlopen`/`dlsym` for the whisper facade (ADR-0008 slice 4) |

Otherwise it composes `essencia-core` (`store`+`ffi`) and
`essencia-transport` (`iroh`+`lan-discovery`) above — see ADR-0006.
The sibling `crates/essencia-whisper-ffi` cdylib adds no dependencies
beyond the inference table above; it links whisper.cpp's `libc++`
dynamically on Android, and Gradle packages `libc++_shared.so`
(via cargo-ndk `--link-libcxx-shared`) alongside it.

## Android shell dependencies (`android/app/build.gradle.kts`)

| Dependency | Version | License | Notes |
|---|---|---|---|
| JNA (`net.java.dev.jna:jna` @aar) | 5.19.1 | Apache-2.0 / LGPL-2.1-or-later | Required by UniFFI Kotlin bindings on Android |
| ZXing core (`com.google.zxing:core`) | 3.6.0 | Apache-2.0 | QR generation for pairing (ADR-0007) |
| zxing-android-embedded (`com.journeyapps`) | 4.3.0 | Apache-2.0 | QR scanning activity/contract for pairing (ADR-0007) |
| AndroidX core-ktx / activity-compose | 1.17.0 / 1.11.0 | Apache-2.0 | AndroidX runtime + activity Compose integration |
| Jetpack Compose BOM (ui, ui-graphics, material3, ui-tooling-preview) | 2025.09.00 | Apache-2.0 | Compose UI libraries |
| kotlinx-coroutines-android | 1.11.0 | Apache-2.0 | Coroutines (forced by `resolutionStrategy` under Kotlin 2.5.0) |
| LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`) | 0.21.0 | Apache-2.0 | Experimental on-device engine for Gemma 4 E2B `.litertlm` bundles (ADR-0104) |
| sherpa-onnx (`sherpa-onnx-2.0.4.aar`, SHA-256 verified at build time) | 2.0.4 | Apache-2.0 | Offline speaker diarization and voice embedding extraction (`OfflineSpeakerDiarization` + `SpeakerEmbeddingExtractor`, ADR-0112); bundles ONNX Runtime (MIT) |

Optional speaker models (user-downloaded, never bundled in APK):
`sherpa-onnx-pyannote-segmentation-3-0.onnx` (MIT) and
`wespeaker_en_voxceleb_resnet34_LM.onnx` (Apache-2.0), SHA-256 verified
in `ModelCatalog.kt` (ADR-0112).

## Fonts, assets, references

- **Doto Medium** (`Doto-Medium.ttf`, bundled verbatim from the desktop's
  `assets/fonts/doto/` at `android/app/src/main/res/font/doto_medium.ttf`)
  is licensed under the **SIL Open Font License 1.1** (see desktop
  `assets/fonts/doto/OFL.txt` / desktop `THIRD_PARTY_NOTICES.md`). No
  other fonts or media assets are bundled in this repo yet; the Android
  shell must reuse the desktop's OFL-1.1 families (Geist, Geist Mono,
  Newsreader — see desktop `THIRD_PARTY_NOTICES.md`) rather than bundling
  new copies; **never** bundle Nothing proprietary typefaces (NDot/NType/
  Lettera) or any Nothing assets/trademarks.
- Nothing OS / Essential Space are referenced in docs as design
  inspiration only. No affiliation with Nothing Technology Ltd.
