# ADR-0077: CI gate parity and signed release builds

Status: accepted (2026-12-12)

## Context

The AGENTS.md validation gate (lint, Paparazzi goldens,
`--no-default-features` pure-core checks, mobile-FFI clippy) ran
only on the maintainer's machine: `.github/workflows/android.yml`
built the APK and ran JVM unit tests, and releases were manual
debug-APK uploads (`versionCode` statically 1, no signing config,
no minification). Regressions reached the device before CI saw
them, and nothing shipped was install-verifiable as a release.

## Decision

1. **CI parity.** Android CI runs the full local gate
   (`assembleDebug lintDebug testDebugUnitTest verifyPaparazziDebug`).
   Rust CI adds the pure-core isolation checks desktop depends on
   (`cargo check/clippy/test -p essencia-core --no-default-features`)
   and the mobile-FFI clippy gate. Every added command must pass
   locally before it lands in a workflow.
2. **Signed releases.** A `release` build type with minification
   and resource shrinking, signed only when keystore material is
   present (local `android/keystore.properties`, git-ignored, or
   CI secrets materialised by the release workflow). Without
   signing material the release build stays unsigned and CI
   artifacts continue to use the debug build — no secrets are ever
   required to build.
3. **Versioning.** `versionCode`/`versionName` may be overridden
   by `-PversionCode`/`-PversionName` Gradle properties (release
   workflow derives them from the git tag); defaults remain
   `1`/`0.1.0` for local builds.
4. **Tag-driven release workflow** (`.github/workflows/release.yml`):
   pushing `v*.*.*` builds the signed arm64 release APK, checksums
   it, and publishes a GitHub prerelease with the digest in the
   notes. Until signing secrets are configured the workflow still
   publishes the (unsigned) release APK so the pipeline itself is
   exercised end to end.
5. **r9 onward** are cut through this pipeline (signed when
   secrets exist), superseding the manual debug-APK release
   process used through r8.

## Consequences

- Local and CI gates now agree; a red Paparazzi/lint/core-isolation
  check blocks merge-equivalent pushes on `master`.
- The maintainer must create a signing keystore once and add
  `ESSENCIA_KEYSTORE_BASE64` / `ESSENCIA_KEY_ALIAS` /
  `ESSENCIA_KEY_PASSWORD` (+ store password via alias secret
  convention) as repository secrets for fully signed releases;
  the keystore itself never enters the repo.
- Minified release APKs are materially smaller than the ~72 MB
  debug builds; on-device verification of a release build (R8
  rules in native code) joins the device checklist (ADR-0078).
