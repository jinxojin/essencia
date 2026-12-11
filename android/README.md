# Essencia Mobile — Android shell

Kotlin + Compose shell over the shared Rust core (`essencia-core` via
UniFFI). Status: **scaffold builds** — debug + release APKs assemble with
`libessencia_mobile.so` (the `essencia-mobile-ffi` bridge over core +
transport, ADR-0006 slice 1) for arm64-v8a + x86_64, lint and JVM unit
tests pass.
The activity persists identity (device secret + vault key + endpoint
secret AES-GCM-wrapped under an Android Keystore key, see
`identity/DeviceIdentityStore.kt`) and opens the on-disk workspace DB
(`filesDir/essencia.db`). "Pair device" opens the QR pairing screen
(show our `ESSA1:` code / scan theirs via ZXing, fingerprint confirm,
peer list + unpair — ADR-0007); "Sync now" starts the foreground
`sync/SyncService` (notification + Cancel + multicast lock) against
the first paired device. Share-sheet text capture (`ACTION_SEND`) and
a Quick Settings tile (`capture/EssenciaTileService`, add it from the
QS tile editor) open straight into compose.
**Real-device verification (2026-12-11, physical Android phone via the
GitHub Actions debug APK):** app launches, note capture persists across
restart (Keystore identity + on-disk DB), QR scanner opens. Sync
sessions and tile/share are compile/lint/unit-verified and await their
first on-device exercise (sync needs a paired desktop). No KVM on this
machine, so no emulator verification.

## Verified toolchain (this machine, 2026-12-10)

| Component | Version | Source |
|---|---|---|
| JDK | Temurin 21.0.13.1+2 | user-local tarball install (`~/opt/jdk-21` here; system JDK 21 on other machines) |
| Gradle | 8.13 (wrapper) | `gradle-wrapper.properties` |
| Android Gradle Plugin | 8.13.2 | root `build.gradle.kts` |
| Kotlin | 2.2.20 (+ Compose compiler plugin) | root `build.gradle.kts` |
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

Install sketch (user-local): Temurin JDK 21 tarball → `~/opt/jdk-21`;
Android cmdline-tools → `$ANDROID_HOME/cmdline-tools/latest`, then
`sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"
"ndk;28.2.13676358" "cmake;3.22.1"`; `rustup` stable + Android targets;
`cargo install cargo-ndk --locked`.

## Build

```sh
cd android
./gradlew :app:assembleDebug     # debug .so + APK
./gradlew :app:assembleRelease   # release .so + unsigned APK
./gradlew :app:lintDebug :app:testDebugUnitTest
```

The build runs two custom tasks before each variant (wired in
`app/build.gradle.kts`, see the comments there):

1. `cargo ndk -t arm64-v8a -t x86_64 -o app/src/main/jniLibs build -p essencia-mobile-ffi`
   (extra dep-graph `.so` copies are deleted afterwards — the bridge
   library is self-contained)
2. `uniffi-bindgen generate --library target/debug/libessencia_mobile.so
   --language kotlin --out-dir app/src/main/java`
   (generates both `essencia_core` and `essencia_mobile` bindings)

Both output trees are git-ignored and regenerated — never hand-edit
`app/src/main/java/uniffi/**` or anything under `jniLibs/`.

## Notes / known scaffold specifics

- **JNA** is required by the UniFFI Kotlin bindings
  (`net.java.dev.jna:jna:5.14.0@aar` in `app/build.gradle.kts`).
- **Lint:** `app/lint.xml` suppresses `NewApi` *only* for the generated
  `uniffi/**` tree — the bindings probe `java.lang.ref.Cleaner` via
  `Class.forName` with a JNA fallback, so the API-33 calls are guarded.
  Do not broaden the suppression.
- **Kotlin 2.2 + UniFFI:** the Rust error field is named `text` (not
  `message`) because generated `val message` collides with
  `Throwable.message` — see `crates/essencia-core/src/ffi.rs`.
- **Privacy:** `allowBackup=false`, `fullBackupContent` +
  `dataExtractionRules` exclude everything (see `res/xml/`), no
  analytics/telemetry SDKs. Release signing is not configured yet
  (unsigned APK); keystore/signing setup is a release-hardening task.
- **Colors in `MainActivity.kt`** hand-mirror desktop `TOKENS.toml`
  `[colors.dark]` for the scaffold; generated/verified token sync is a
  pre-M1 decision (see `../docs/PRINCIPLES.md` §8, `../TASKS.md`).
