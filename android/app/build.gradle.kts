import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.essencia.mobile"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.essencia.mobile"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // UniFFI Kotlin bindings need JNA on Android (com.sun.jna.Pointer etc.).
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
    // Test-only (Rollout #1 parity suite): no runtime footprint.
    testImplementation("junit:junit:4.13.2")
}

// ---------------------------------------------------------------------------
// Rust core wiring (PRINCIPLES §3: one core, thin shells).
// cargo-ndk builds libessencia_core.so per ABI into src/main/jniLibs/ (git-
// ignored); uniffi-bindgen regenerates Kotlin bindings into src/main/java/
// uniffi/ (git-ignored, never hand-edited). Both run before the variant's
// pre-build task and re-run every build (cargo/gradle do their own caching).
// ---------------------------------------------------------------------------

val repoRoot: File = rootDir.parentFile
val jniLibsDir: File = layout.projectDirectory.dir("src/main/jniLibs").asFile
val generatedJavaDir: File = layout.projectDirectory.dir("src/main/java").asFile

fun cargoEnvironment(): Map<String, String> = mapOf(
    "PATH" to "${System.getProperty("user.home")}/.cargo/bin:" + (System.getenv("PATH") ?: ""),
    "ANDROID_HOME" to (System.getenv("ANDROID_HOME")
        ?: "${System.getProperty("user.home")}/Android/Sdk"),
    "ANDROID_NDK_HOME" to (System.getenv("ANDROID_NDK_HOME")
        ?: "${System.getProperty("user.home")}/Android/Sdk/ndk/28.2.13676358"),
)

val cargoNdkDebug by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build essencia-core (debug) for Android ABIs via cargo-ndk."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "-t", "x86_64",
        "-o", jniLibsDir.absolutePath,
        "build", "-p", "essencia-core",
    )
    outputs.upToDateWhen { false }
}

val cargoNdkRelease by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build essencia-core (release) for Android ABIs via cargo-ndk."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine(
        "cargo", "ndk", "-t", "arm64-v8a", "-t", "x86_64",
        "-o", jniLibsDir.absolutePath,
        "build", "--release", "-p", "essencia-core",
    )
    outputs.upToDateWhen { false }
}

val cargoBuildHost by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Build the host essencia-core cdylib that uniffi-bindgen reads."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine("cargo", "build", "-p", "essencia-core")
    outputs.upToDateWhen { false }
}

val generateUniFfiBindings by tasks.registering(Exec::class) {
    group = "essencia"
    description = "Regenerate Kotlin UniFFI bindings from the built cdylib."
    workingDir(repoRoot)
    environment(cargoEnvironment())
    commandLine(
        "cargo", "run", "-p", "essencia-core", "--bin", "uniffi-bindgen", "--",
        "generate",
        "--library", File(repoRoot, "target/debug/libessencia_core.so").absolutePath,
        "--language", "kotlin",
        "--out-dir", generatedJavaDir.absolutePath,
    )
    dependsOn(cargoBuildHost)
    outputs.upToDateWhen { false }
}

// AGP registers variant tasks lazily, so hook by name as they materialize.
tasks.configureEach {
    if (name == "preDebugBuild") {
        dependsOn(cargoNdkDebug, generateUniFfiBindings)
    }
    if (name == "preReleaseBuild") {
        dependsOn(cargoNdkRelease, generateUniFfiBindings)
    }
}
