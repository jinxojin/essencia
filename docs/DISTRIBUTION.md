# Android Distribution

This guide documents how Essencia Mobile (`dev.essencia.mobile`) is packaged, signed, and distributed across channels.

## Primary: GitHub Releases

Stable builds are published by `.github/workflows/release.yml` on `v*.*.*` tag pushes.

- **Artifacts per release:**
  - `essencia-<version>-arm64.apk` — `arm64-v8a` release APK (minified and resource-shrunk).
  - `essencia-<version>-arm64.apk.sha256` — SHA-256 checksum verified by the in-app updater and manual installs.
  - `THIRD_PARTY_NOTICES.md` — license notices, including MPL-2.0 source availability terms for UniFFI.
- **Versioning:** Tag-driven via `-PversionCode` and `-PversionName`. Stable tags (for example `v0.6.4`) publish as full GitHub Releases. Suffixed tags (for example `v1.0.0-rc.1`) publish as prereleases. The workflow computes `versionCode = 10000 + MAJOR*10000 + MINOR*100 + PATCH`.
- **Signing:** CI materializes a persistent release keystore from GitHub Actions secrets (`ESSENCIA_KEYSTORE_BASE64`, `ESSENCIA_KEY_ALIAS`, `ESSENCIA_STORE_PASSWORD`, `ESSENCIA_KEY_PASSWORD`) into a temporary file and `android/keystore.properties`, then scrubs both in an `always()` step. Local builds stay unsigned when `android/keystore.properties` is absent.
- **In-app updates:** Users can check for updates from **Settings > About**. The updater verifies the SHA-256 checksum before launching the installer.

## Obtainium

Obtainium installs and updates Essencia directly from GitHub Releases without requiring Google Play Services.

- **1-click import redirect URL:**
  ```text
  https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22dev.essencia.mobile%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjinxojin%2Fessencia%22%2C%22author%22%3A%22jinxojin%22%2C%22name%22%3A%22Essencia%22%7D
  ```
- **Decoded payload:**
  - `id`: `dev.essencia.mobile`
  - `url`: `https://github.com/jinxojin/essencia`
  - `author`: `jinxojin`
  - `name`: `Essencia`
- **Manual fallback:** Add `https://github.com/jinxojin/essencia` in Obtainium.
- **Update tracking:** By default, Obtainium tracks stable (non-prerelease) GitHub Releases for `jinxojin/essencia`, matches the `arm64` APK asset (`essencia-<version>-arm64.apk`), and verifies that updates keep the same signing certificate.

## IzzyOnDroid

IzzyOnDroid mirrors prebuilt signed APKs from GitHub Releases and runs automated checks on metadata, signatures, and embedded dependencies.

### Submission Checklist

- [x] **Disable Google Play dependency metadata block:** `android/app/build.gradle.kts` sets `dependenciesInfo { includeInApk = false; includeInBundle = false }` so the encrypted Google Play signing block is omitted from release APKs and bundles.
- [x] **Fastlane text metadata:** Plain-text metadata lives under `fastlane/metadata/android/en-US/`:
  - `title.txt` — app name (`Essencia`).
  - `short_description.txt` — single-line summary (`<= 80` characters).
  - `full_description.txt` — plain-text description (`<= 4000` characters).
- [x] **Release APK naming & notices:** Releases publish `essencia-<version>-arm64.apk`, `essencia-<version>-arm64.apk.sha256`, and `THIRD_PARTY_NOTICES.md`.
- [x] **Persistent signing key verification:** Verified on `v0.6.4` and `v0.7.0` release APKs (APK Signature Scheme v2, 1 signer, RSA 4096-bit). Both releases share DN `CN=Essencia, O=Essencia Project` and SHA-256 fingerprint `7d82e12f7ef9bf0a5501c06e8a3831a67ad79d6bdf2988d38bfb7a5b16532d43`.
- [x] **Signing block & tracker audit (`v0.7.0`):** APK Signing Block contains only `0x7109871a` (v2) and `0x42726577` (padding). The Google Play Dependency Info block (`0x504b4453`) present in `v0.6.4` is gone in `v0.7.0`. DEX scan found 0 classes for `firebase`, `gms`, `play`, `facebook`, `sentry`, `crashlytics`, `appsflyer`, `datatransport`, or `mlkit` (`com.google.ai.edge.litertlm`: 147 classes).
- [x] **Native library inventory (`v0.7.0`):** `arm64-v8a` ships `libessencia_mobile.so`, `libessencia_whisper.so`, `libc++_shared.so`, `libjnidispatch.so`, `libandroidx.graphics.path.so`, plus LiteRT-LM (`liblitertlm_jni.so`, `libLiteRt.so`, `libLiteRtClGlAccelerator.so`, `liblitert_jni.so`). Note: `lib/x86_64/` currently carries LiteRT-LM, JNA, and graphics-path `.so` files inside the `arm64` APK, though Rust `libessencia_mobile.so` is `arm64-v8a` only. Arm64-only builds now exclude `lib/x86_64/**` at packaging time, and the release workflow asserts that no `lib/x86_64/` entry ships.
- [x] **Binary check note for LiteRT-LM:** Disclose `com.google.ai.edge.litertlm:litertlm-android:0.21.0` (Apache-2.0) in the submission issue because it ships prebuilt native libraries that IzzyOnDroid scanners flag for review.
- [x] **Graphic assets & metadata limits:** `title.txt` (8/50 chars), `short_description.txt` (73/80 chars), `full_description.txt` (2346/4000 chars), `changelogs/10700.txt` (389/500 chars), `images/icon.png` (512×512 PNG), and `images/phoneScreenshots/{1..5}.png` are all present and valid.
- [x] **On-demand downloads & permissions note:** Disclose in the submission issue that Essencia downloads optional on-device AI models from Hugging Face only after user action in **Settings > Local Models**. Declared permissions include `INTERNET`, `CAMERA`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `SCHEDULE_EXACT_ALARM`, `RECEIVE_BOOT_COMPLETED`, `ACCESS_NETWORK_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `VIBRATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `ACCESS_NOTIFICATION_POLICY`, and `REQUEST_INSTALL_PACKAGES` (in-app updater).

## F-Droid (Follow-Up)

Official F-Droid inclusion builds the APK from source on F-Droid's build servers.

### Requirements & Known Gaps

- **Source-build toolchain:** Replicating `.github/workflows/release.yml` requires JDK 21, Android SDK 36 (`build-tools;36.0.0`), NDK `28.2.13676358`, Rust stable with `aarch64-linux-android` target, and `cargo-ndk`.
- **Reproducible build & signing:**
  - `dependenciesInfo` is already disabled in `android/app/build.gradle.kts`.
  - `ESSENCIA_BUILD_TIME_MS` currently uses `System.currentTimeMillis()` in `android/app/build.gradle.kts`, which breaks bit-for-bit reproducibility unless derived from the source commit timestamp (or `SOURCE_DATE_EPOCH`).
  - Verify pinned Kotlin/coroutines forces, Cargo lockfile, and NDK flags produce reproducible output for F-Droid's reproducible-build verification with the upstream signing key.
- **LiteRT-LM dependency policy:** Evaluate whether `com.google.ai.edge.litertlm:litertlm-android:0.21.0` ships prebuilt binaries disallowed by official F-Droid inclusion policy. If it blocks inclusion, introduce a pure-FOSS Gradle product flavor that excludes the experimental `LiteRT-LM` engine while retaining `llama.cpp`, `whisper.cpp`, and all core vault/sync/MCP features.
- **Metadata reuse:** F-Droid reads the same `fastlane/metadata/android/en-US/` directory structure.
