// Root build script. Toolchain versions are pinned here (see android/README.md
// for the verified local toolchain). Fallback to the versions below if the
// catalog file is absent during early scaffolding.
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "2.5.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
