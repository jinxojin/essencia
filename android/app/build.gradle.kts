import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Optional release signing (ADR-0077): when android/keystore.properties
// exists (git-ignored; CI materialises it from secrets) the release
// build is signed with it. Without it the release build stays
// unsigned — building never requires secrets.
val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
if (keystorePropertiesFile.exists()) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}
val releaseSigningAvailable =
    listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        .all { keystoreProperties.getProperty(it) != null }

// Tag-driven versioning (ADR-0077): the release workflow passes
// -PversionCode/-PversionName derived from the git tag; local
// builds default to 1 / 0.1.0 (0.x preview line, 2026-12-15).
val releaseVersionCode = (findProperty("versionCode") as? String)?.toIntOrNull() ?: 1
val releaseVersionName = (findProperty("versionName") as? String) ?: "0.1.0"

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    // Host-rendered screenshot tests (ADR-0009): goldens under
    // src/test/screenshots/, record with :app:recordPaparazziDebug.
    id("app.cash.paparazzi") version "2.0.0-alpha05"
}

// ABI list is overridable (CI builds arm64-v8a only to fit runner disk;
// local default also covers x86_64 for emulators):
//   ./gradlew :app:assembleDebug -PessenciaAbis=arm64-v8a
val essenciaAbis: List<String> = (findProperty("essenciaAbis") as? String)
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?: listOf("arm64-v8a", "x86_64")

// Official sherpa-onnx 2.0.4 Android AAR (ADR-0112 Slice 2): cached in
// .gradle/sherpa-onnx/ (gitignored, survives clean) and verified against the
// pinned upstream size and SHA-256 before wiring into dependencies.
val sherpaOnnxAarVersion = "2.0.4"
val sherpaOnnxAarSizeBytes = 58_117_176L
val sherpaOnnxAarSha256 = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"
val sherpaOnnxAarUrl =
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaOnnxAarVersion/sherpa-onnx-$sherpaOnnxAarVersion.aar"
val sherpaOnnxAarFile: File = File(
    rootProject.projectDir,
    ".gradle/sherpa-onnx/sherpa-onnx-$sherpaOnnxAarVersion.aar",
)

fun sha256HexOf(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
}

fun ensureSherpaOnnxAar(): File {
    val valid = sherpaOnnxAarFile.isFile &&
        sherpaOnnxAarFile.length() == sherpaOnnxAarSizeBytes &&
        sha256HexOf(sherpaOnnxAarFile).equals(sherpaOnnxAarSha256, ignoreCase = true)
    if (!valid) {
        sherpaOnnxAarFile.parentFile?.mkdirs()
        val part = File(sherpaOnnxAarFile.parentFile, sherpaOnnxAarFile.name + ".part")
        URI(sherpaOnnxAarUrl).toURL().openStream().use { input ->
            part.outputStream().use { output -> input.copyTo(output) }
        }
        val actualSize = part.length()
        val actualSha = sha256HexOf(part)
        if (actualSize != sherpaOnnxAarSizeBytes ||
            !actualSha.equals(sherpaOnnxAarSha256, ignoreCase = true)
        ) {
            part.delete()
            error(
                "sherpa-onnx AAR verification failed (size=$actualSize, sha256=$actualSha)",
            )
        }
        if (sherpaOnnxAarFile.exists()) sherpaOnnxAarFile.delete()
        if (!part.renameTo(sherpaOnnxAarFile)) {
            part.copyTo(sherpaOnnxAarFile, overwrite = true)
            part.delete()
        }
    }
    return sherpaOnnxAarFile
}

android {
    namespace = "dev.essencia.mobile"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.essencia.mobile"
        minSdk = 31
        targetSdk = 36
        versionCode = releaseVersionCode
        versionName = releaseVersionName
        // In-app self-update (ADR-0092): the "latest build" channel
        // offers a release when it was published after this build.
        buildConfigField("long", "ESSENCIA_BUILD_TIME_MS", "${System.currentTimeMillis()}L")

        ndk {
            abiFilters += essenciaAbis
        }
    }

    signingConfigs {
        create("release") {
            if (releaseSigningAvailable) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Side-by-side dev package (`dev.essencia.mobile.debug`) so
            // maintainers can deploy debug builds over ADB without
            // uninstalling or conflicting with a signed release install.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseSigningAvailable) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Compose stability config (2026-12-23 smoothness handout): the
    // UniFFI-generated immutable data classes (uniffi.essencia_core.*)
    // and immutable JDK value types (java.time.*, java.io.File) that
    // cross Compose boundaries are inferrable stable, so Library cards
    // and rows skip instead of recomposing per frame. The config file
    // itself accepts patterns only — no comment syntax.
    composeCompiler {
        stabilityConfigurationFiles.add(
            layout.projectDirectory.file("compose_compiler_config.conf"),
        )
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Arm64-only builds (CI release/debug) must not carry
            // x86_64 .so files that AAR dependencies (LiteRT-LM,
            // JNA, graphics-path) bundle for emulators; abiFilters
            // alone let them through into the arm64 APK
            // (docs/DISTRIBUTION.md native library inventory).
            if (essenciaAbis == listOf("arm64-v8a")) {
                excludes += "lib/x86_64/**"
            }
        }
    }
    // Omit Google Play's encrypted dependency metadata signing block so
    // IzzyOnDroid, F-Droid, and reproducible-build scanners accept the APK.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

// Keep the Kotlin family + coroutines on the project's pinned
// versions: LiteRT-LM POMs declare their own (0.21.0 pulls
// kotlin-reflect 2.4.0 / coroutines 1.11.0). Forcing one
// stdlib/reflect/coroutines version keeps the classpath
// unambiguous. Verified 2026-12-19 (ADR-0104): assembleDebug +
// testDebugUnitTest green with these forces under Kotlin 2.4.21.
configurations.all {
    resolutionStrategy.force(
        "org.jetbrains.kotlin:kotlin-stdlib:2.5.0",
        "org.jetbrains.kotlin:kotlin-reflect:2.5.0",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0",
        "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0",
        "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0",
    )
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.09.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // UniFFI Kotlin bindings need JNA on Android (com.sun.jna.Pointer etc.).
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    // QR pairing (ADR-0007): generation + camera scanning, Apache-2.0.
    implementation("com.google.zxing:core:3.6.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // Experimental inference engine (2026-12-19, ADR-0104): Google
    // LiteRT-LM Kotlin SDK, Apache-2.0 — powers the
    // LITERT_EXPERIMENTAL engine (Gemma 4 E2B bundle) behind
    // home/LiteRtEngineDriver.kt. The stable llama.cpp path never
    // touches this SDK. 0.21.0: the Gemma 4 E2B bundle is container
    // format 1.9, which needs the >= 0.19.1 loader (0.16.1 failed
    // every backend at engine creation); 0.21.0 matches the project's
    // Kotlin 2.4.21 metadata. Fallback 0.20.1 if 0.21.0 trips a
    // manifest merge error (both ship the format-1.9 loader).
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // On-device speaker diarization & voice embeddings (ADR-0112 Slice 2, Apache-2.0).
    // Verified by size + SHA-256 into gitignored .gradle/sherpa-onnx/.
    implementation(files(ensureSherpaOnnxAar()))
    debugImplementation("androidx.compose.ui:ui-tooling")
    // Test-only (Rollout #1 parity suite): no runtime footprint.
    testImplementation("junit:junit:4.13.2")
    // Test-only JSON parser (supply-chain hardening slice 2): the main
    // source set compiles against the platform org.json; JVM unit tests
    // need the standalone artifact on the test classpath. Never ships.
    testImplementation("org.json:json:20261213")
}

// ---------------------------------------------------------------------------
// Rust wiring (PRINCIPLES §3: one core, thin shells).
// cargo-ndk builds the bridge cdylib libessencia_mobile.so per ABI into
// src/main/jniLibs/ (git-ignored; essencia-mobile-ffi over essencia-core +
// essencia-transport, ADR-0006); uniffi-bindgen regenerates Kotlin bindings
// for both components into src/main/java/uniffi/ (git-ignored, never
// hand-edited). Both run before the variant's pre-build task and re-run
// every build (cargo/gradle do their own caching).
// ---------------------------------------------------------------------------

val repoRoot: File = rootDir.parentFile
val jniLibsDir: File = layout.projectDirectory.dir("src/main/jniLibs").asFile
val generatedJavaDir: File = layout.projectDirectory.dir("src/main/java").asFile

fun cargoEnvironment(): Map<String, String> = mutableMapOf(
    "PATH" to "${System.getProperty("user.home")}/.cargo/bin:" + (System.getenv("PATH") ?: ""),
    "ANDROID_HOME" to (System.getenv("ANDROID_HOME")
        ?: "${System.getProperty("user.home")}/Android/Sdk"),
    "ANDROID_NDK_HOME" to (System.getenv("ANDROID_NDK_HOME")
        ?: "${System.getProperty("user.home")}/Android/Sdk/ndk/28.2.13676358"),
    "ANDROID_NDK" to (System.getenv("ANDROID_NDK_HOME")
        ?: "${System.getProperty("user.home")}/Android/Sdk/ndk/28.2.13676358"),
    // ADR-0008 slice 3: build ggml-cpu with ARMv8.2 dot-product + FP16
    // kernels. The shell gates engine use on the runtime CPU-feature
    // check (NativeCpuGate), so older CPUs keep the fallback instead
    // of executing unsupported instructions. Ignored on x86_64.
    "GGML_CPU_ARM_ARCH" to "armv8.2-a+dotprod+fp16",
).also { env ->
    // Vulkan spike (2026-12-15): forward the header/shader-compiler
    // locations when the caller provides them (llama-cpp-sys-2's
    // Android Vulkan branch reads exactly these names). Absent on
    // normal builds, where the vulkan feature stays off anyway.
    listOf(
        "VULKAN_INCLUDE_DIR", "VULKAN_GLSLC",
        "SPIRV_HEADERS_DIR", "SPIRV_HEADERS_INCLUDE_DIR",
        "OPENCL_INCLUDE_DIR", "OPENCL_LIBRARY", "PYTHON3_EXECUTABLE",
    ).forEach { name -> System.getenv(name)?.let { env[name] = it } }
}

// cargo-ndk copies every cdylib in the dep graph into jniLibs (core, iroh,
// iroh-relay alongside the bridge). Verified via llvm-readelf: the bridge
// .so needs only system libs, so the copies are packaging waste — delete.
fun removeDepCdylibs() {
    listOf("arm64-v8a", "x86_64").forEach { abi ->
        val dir = File(jniLibsDir, abi)
        listOf("libessencia_core.so", "libiroh.so", "libiroh_relay.so")
            .forEach { File(dir, it).delete() }
    }
}

// GPU-backend spike opt-ins (2026-12-15): -PessenciaVulkan=true or
// -PessenciaOpencl=true adds the matching bridge feature (OpenCL
// wins if both are set — never built together). Default builds
// stay CPU-only.
val essenciaVulkan: Boolean = (findProperty("essenciaVulkan") as? String) == "true"
val essenciaOpencl: Boolean = (findProperty("essenciaOpencl") as? String) == "true"
val bridgeFeatures: String = when {
    essenciaOpencl -> "native,opencl"
    essenciaVulkan -> "native,vulkan"
    else -> "native"
}

val cargoNdkDebug by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build essencia-mobile-ffi (debug) for Android ABIs via cargo-ndk."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    // -P 31: llama.cpp needs API >= 23 headers (posix_madvise); at
    // cargo-ndk's default platform 21 the cc crate injects
    // --target=...android21 and the build fails (ADR-0008 spike).
    // --features native links the llama.cpp text engine (slice 3).
    commandLine(
        listOf("cargo", "ndk") + essenciaAbis.flatMap { listOf("-t", it) } +
            listOf(
                "-P", "31",
                "-o", jniLibsDir.absolutePath,
                "build", "-p", "essencia-mobile-ffi", "--features", bridgeFeatures,
            ),
    )
    doLast { removeDepCdylibs() }
    outputs.upToDateWhen { false }
}

val cargoNdkRelease by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build essencia-mobile-ffi (release) for Android ABIs via cargo-ndk."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine(
        listOf("cargo", "ndk") + essenciaAbis.flatMap { listOf("-t", it) } +
            listOf(
                "-P", "31",
                "-o", jniLibsDir.absolutePath,
                "build", "--release", "-p", "essencia-mobile-ffi", "--features", bridgeFeatures,
            ),
    )
    doLast { removeDepCdylibs() }
    outputs.upToDateWhen { false }
}

// Whisper facade (ADR-0008 slice 4): separate cdylib, dlopened by
// the bridge (two ggml copies cannot link into one binary). Its
// build script has no Android handling, so drive it with the
// wrapper toolchain (presets ANDROID_ABI/PLATFORM) and hidden
// visibility so its ggml_* symbols stay scoped to its own .so.
// These env vars are scoped to these tasks only — the llama build
// forwards CMAKE_* too and must not see the wrapper.
fun whisperEnvironment(): Map<String, String> = cargoEnvironment() + mapOf(
    "CMAKE_TOOLCHAIN_FILE" to File(
        repoRoot,
        "crates/essencia-inference/whisper-android.toolchain.cmake",
    ).absolutePath,
    "CMAKE_CXX_VISIBILITY_PRESET" to "hidden",
    "CMAKE_C_VISIBILITY_PRESET" to "hidden",
)

val cargoNdkWhisperDebug by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build essencia-whisper-ffi (debug) for Android ABIs via cargo-ndk."
    workingDir(repoRoot)
    environment(whisperEnvironment())
    commandLine(
        listOf("cargo", "ndk") + essenciaAbis.flatMap { listOf("-t", it) } +
            listOf(
                "-P", "31",
                "-o", jniLibsDir.absolutePath,
                "--link-libcxx-shared",
                "build", "-p", "essencia-whisper-ffi",
            ),
    )
    doLast { removeDepCdylibs() }
    outputs.upToDateWhen { false }
}

val cargoNdkWhisperRelease by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build essencia-whisper-ffi (release) for Android ABIs via cargo-ndk."
    workingDir(repoRoot)
    environment(whisperEnvironment())
    commandLine(
        listOf("cargo", "ndk") + essenciaAbis.flatMap { listOf("-t", it) } +
            listOf(
                "-P", "31",
                "-o", jniLibsDir.absolutePath,
                "--link-libcxx-shared",
                "build", "--release", "-p", "essencia-whisper-ffi",
            ),
    )
    doLast { removeDepCdylibs() }
    outputs.upToDateWhen { false }
}

val cargoBuildHost by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build the host bridge cdylib that uniffi-bindgen reads."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine("cargo", "build", "-p", "essencia-mobile-ffi")
    outputs.upToDateWhen { false }
}

val generateUniFfiBindings by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Regenerate Kotlin UniFFI bindings from the built bridge cdylib."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine(
        "cargo", "run", "-p", "essencia-mobile-ffi", "--bin", "uniffi-bindgen", "--",
        "generate",
        "--library", File(repoRoot, "target/debug/libessencia_mobile.so").absolutePath,
        "--language", "kotlin",
        "--out-dir", generatedJavaDir.absolutePath,
    )
    dependsOn(cargoBuildHost)
    outputs.upToDateWhen { false }
}

// AGP registers variant tasks lazily, so hook by name as they materialize.
tasks.configureEach {
    if (name == "preDebugBuild") {
        dependsOn(cargoNdkDebug, cargoNdkWhisperDebug, generateUniFfiBindings)
    }
    if (name == "preReleaseBuild") {
        dependsOn(cargoNdkRelease, cargoNdkWhisperRelease, generateUniFfiBindings)
    }
}
