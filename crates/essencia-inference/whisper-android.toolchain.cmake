# Wrapper toolchain for whisper-rs-sys on Android (ADR-0008 spike).
#
# whisper-rs-sys's build script never defines ANDROID_ABI, and the NDK
# toolchain file defaults to that variable (falling back to
# armeabi-v7a), so a bare CMAKE_TOOLCHAIN_FILE pointing at the NDK file
# cross-compiles for the wrong ABI. This wrapper presets the ABI and
# platform (matching essencia-mobile minSdk 31) and then includes the
# real NDK toolchain. Usage:
#   CMAKE_TOOLCHAIN_FILE=$PWD/crates/essencia-inference/whisper-android.toolchain.cmake \
#   ANDROID_NDK=$HOME/Android/Sdk/ndk/28.2.13676358 \
#   cargo ndk -t arm64-v8a -P 31 build -p essencia-inference --features native-whisper
# llama-cpp-sys-2 needs no wrapper: its build script defines
# ANDROID_ABI/ANDROID_PLATFORM itself.
set(ANDROID_ABI "arm64-v8a")
set(ANDROID_PLATFORM "android-31")
if(DEFINED ENV{ANDROID_NDK})
  include("$ENV{ANDROID_NDK}/build/cmake/android.toolchain.cmake")
else()
  message(FATAL_ERROR "ANDROID_NDK environment variable is not set")
endif()
