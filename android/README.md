# Essencia Mobile — Android shell

Kotlin + Compose shell over the shared Rust core (`essencia-core` via
UniFFI). Status: **shipping shell, exercised daily on a physical
phone** — debug and (minified, optionally signed, ADR-0077) release
APKs assemble with `libessencia_mobile.so` (the `essencia-mobile-ffi`
bridge over core + transport, ADR-0006) for arm64-v8a + x86_64; lint,
JVM unit tests, and Paparazzi goldens gate every change locally and
in CI (ADR-0077).
The activity persists identity (device secret + vault key + endpoint
secret AES-GCM-wrapped under an Android Keystore key, see
`identity/DeviceIdentityStore.kt`) and opens the on-disk workspace DB
(`filesDir/essencia.db`). The shell is the desktop-IA app (For You /
Library / Search / Settings, ADR-0013).
It runs on-device AI processing, Tape Mode, offline Voice ID
(`sherpa-onnx`), Ask Vault, and inline Tape Ask.
It also supports opt-in custom OpenAI-compatible endpoints,
passphrase-sealed `.essencia-key` vault-key backups, and a Local
API/MCP server.
Completed captures show a monochrome **Reprocess** split button with
one-time overrides in the inspector.
"Pair device" opens the QR pairing screen (show our `ESSA2:` code,
scan theirs via ZXing, confirm fingerprint, list or unpair devices).
"Sync now" starts foreground `sync/SyncService` and dials all paired
devices over LAN or Tailscale. Share-sheet text/image capture, a Quick
Settings tile, the Essential Key / volume / power gestures all feed
the capture pipelines: gesture screenshot combos and the assistant
power button open the **native system overlay composer**
(`capture/OverlayComposeHost.kt`, `TYPE_ACCESSIBILITY_OVERLAY`; the
assistant session hosts it via `TYPE_VOICE_INTERACTION`) with
zero-copy in-memory bitmap handoff and JPEG write deferred to Send
(ADR-0103) — `CaptureComposerActivity` remains the fallback for
tiles/widgets/share intents and when WindowManager rejects the
overlay (ADR-0039).
**Real-device verification:** performed repeatedly on the
maintainer's Nothing phone since 2026-12-11 (launch/persistence,
capture accessibles, composer motion, on-device processing, pairing
UI, and LAN phone↔desktop sync since 2026-12-13). Track rows that a
machine cannot automate in `docs/DEVICE_VERIFICATION.md`;
this machine has no KVM, so no emulator verification exists. For
release signing secrets and tag-driven builds, see
[`../CONTRIBUTING.md`](../CONTRIBUTING.md).

## Verified toolchain (this machine, 2027-01-02)

| Component | Version | Source |
|---|---|---|
| JDK | Temurin 21.0.13.1+2 | user-local tarball install (`~/opt/jdk-21` here; system JDK 21 on other machines) |
| Gradle | 9.9.4 (wrapper) | `gradle-wrapper.properties` |
| Android Gradle Plugin | 9.5.3 | root `build.gradle.kts` |
| Kotlin | 2.5.0 (+ Compose compiler plugin) | root `build.gradle.kts` |
| Compose BOM | 2025.09.00 | `app/build.gradle.kts` |
| compileSdk / targetSdk / minSdk | 36 / 36 / 31 | `app/build.gradle.kts` |
| NDK | 28.2.13676358 (r28c) | sdkmanager `ndk;28.2.13676358` |
| Build-tools | 36.0.0 | sdkmanager |
| Rust | stable 1.100.1 via rustup | targets: `aarch64/x86_64/armv7/i686-linux-android` |
| cargo-ndk | 4.1.2 | `cargo install cargo-ndk` |
| UniFFI | 0.33 (core `Cargo.toml`) | bindings generated at build time |

Required environment (no `sudo` used anywhere):

```sh
export JAVA_HOME="$HOME/opt/jdk-21"          # any JDK 21
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
export PATH="$HOME/.cargo/bin:$PATH"         # rustup cargo + cargo-ndk
```

Install sketch (user-local): unpack the Temurin JDK 21 tarball into `~/opt/jdk-21`.
Put Android cmdline-tools in `$ANDROID_HOME/cmdline-tools/latest`, then run
`sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"
"ndk;28.2.13676358" "cmake;3.22.1"`. Install `rustup` stable with the Android targets,
and run `cargo install cargo-ndk --locked`.

## Build

```sh
cd android
./gradlew :app:assembleDebug     # debug .so + APK (dev.essencia.mobile.debug)
./gradlew :app:assembleRelease   # release .so + unsigned APK (dev.essencia.mobile)
./gradlew :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug
```

## Developing on a physical device (side-by-side dev build)

Debug builds configure `applicationIdSuffix = ".debug"` (`dev.essencia.mobile.debug`,
labeled **Essencia Dev** in `app/src/debug/res/values/strings.xml`), so contributors
and maintainers test dev builds alongside an installed release APK (`dev.essencia.mobile`)
without release signing keys and without losing their daily-driver vault:

```sh
# 1. Connect over USB or Wireless debugging (Android Developer options):
adb mdns services               # note <ip>:<port> when using Wi-Fi debugging
adb connect <ip>:<port>

# 2. Build and install Essencia Dev cleanly (never touches prod dev.essencia.mobile):
cd android
./gradlew :app:installDebug
# or: adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Notes for physical-device testing:
- **Isolated storage:** `Essencia Dev` uses its own `filesDir` database,
  Android Keystore key alias, `SharedPreferences`, downloaded models, and
  notification/alarm channels.
- **System-global triggers:** Android allows only one Digital Assistant app and
  prioritizes enabled Accessibility services when filtering hardware keys. If
  testing Essential Key / Power-button triggers on `Essencia Dev`, temporarily
  switch the active Accessibility service (**Essencia Dev Essential Key**) or
  default Assistant in Android Settings.
- **Static shortcuts parity:** mirror static launcher shortcuts in
  `app/src/debug/res/xml/shortcuts.xml` with `targetPackage="dev.essencia.mobile.debug"`
  (`ArchitectureRulesTest` enforces this).
- **Restricted Settings on fresh dev installs (Android 13+):** a sideloaded APK
  unlocks Restricted Settings once before you enable Accessibility. Over ADB, run:
  `adb shell appops set dev.essencia.mobile.debug ACCESS_RESTRICTED_SETTINGS allow`
  (use `dev.essencia.mobile` for the release build).

The build runs custom Rust tasks before each variant (bridge +
whisper facade; wired in
`app/build.gradle.kts`, see the comments there):

1. `cargo ndk -t arm64-v8a -t x86_64 -o app/src/main/jniLibs build -p essencia-mobile-ffi`
   (the build deletes the extra dep-graph `.so` copies afterwards — the bridge
   library stays self-contained)
2. `uniffi-bindgen generate --library target/debug/libessencia_mobile.so
   --language kotlin --out-dir app/src/main/java`
   (this generates both `essencia_core` and `essencia_mobile` bindings)

Git ignores both output trees, and the build regenerates them — never hand-edit
`app/src/main/java/uniffi/**` or anything under `jniLibs/`.

## Notes / known scaffold specifics

- The UniFFI Kotlin bindings need **JNA**
  (`net.java.dev.jna:jna:5.19.1@aar` in `app/build.gradle.kts`).
- **Lint:** `app/lint.xml` suppresses `NewApi` *only* for the generated
  `uniffi/**` tree — the bindings probe `java.lang.ref.Cleaner` with
  `Class.forName` and a JNA fallback, so the guards cover the API-33 calls.
  Do not broaden the suppression.
- **Kotlin 2.5 + UniFFI:** the Rust error field carries the name `text` (not
  `message`), because generated `val message` collides with
  `Throwable.message` — see `crates/essencia-core/src/ffi/`.
- **Privacy:** `allowBackup=false`, `fullBackupContent` +
  `dataExtractionRules` exclude everything (see `res/xml/`), no
  analytics/telemetry SDKs. Release signing depends on secrets
  (ADR-0077): with all four `ESSENCIA_*` CI secrets (or a local
  `keystore.properties`) the build signs the release APK, otherwise the
  APK stays unsigned and uninstallable — configure secrets before tagging.
- **Colors** come from `theme/Tokens.kt`, parity-tested against
  desktop `TOKENS.toml` (see `../docs/PRINCIPLES.md` §8); never
  hand-mirror hex in screens.