# Wrapper toolchain for whisper-rs-sys on Android (ADR-0008 spike/slice 4).
#
# whisper-rs-sys's build script never defines ANDROID_ABI, and the NDK
# toolchain file defaults to that variable (falling back to
# armeabi-v7a), so a bare CMAKE_TOOLCHAIN_FILE pointing at the NDK file
# cross-compiles for the wrong ABI. This wrapper presets the ABI and
# platform (matching essencia-mobile minSdk 31) and then includes the
# real NDK toolchain. The ABI follows cargo's TARGET env
# (aarch64-linux-android -> arm64-v8a, x86_64-linux-android -> x86_64)
# so one wrapper serves every cargo-ndk target. Usage:
#   CMAKE_TOOLCHAIN_FILE=$PWD/crates/essencia-inference/whisper-android.toolchain.cmake \
#   ANDROID_NDK=$HOME/Android/Sdk/ndk/28.2.13676358 \
#   cargo ndk -t arm64-v8a -P 31 build -p essencia-whisper-ffi
# llama-cpp-sys-2 needs no wrapper: its build script defines
# ANDROID_ABI/ANDROID_PLATFORM itself.
set(ANDROID_ABI "arm64-v8a")
if(DEFINED ENV{TARGET})
  if("$ENV{TARGET}" MATCHES "^x86_64")
    set(ANDROID_ABI "x86_64")
  elseif("$ENV{TARGET}" MATCHES "^i686")
    set(ANDROID_ABI "x86")
  elseif("$ENV{TARGET}" MATCHES "^armv7")
    set(ANDROID_ABI "armeabi-v7a")
  endif()
endif()
set(ANDROID_PLATFORM "android-31")
# GGML_CPU_ARM_ARCH is set globally by Gradle for the llama build,
# but whisper's older ggml applies it even on x86_64 (invalid -mcpu
# there). Shadow it with a normal (non-cache) empty variable for
# non-ARM ABIs: a normal variable wins over the -D cache entry that
# whisper-rs-sys forwards from the environment (a CACHE FORCE here
# loses to the command-line -D). Llama's build script only reads the
# env in its arm64 branch, so it needs no such guard.
if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
  set(GGML_CPU_ARM_ARCH "")
endif()
if(DEFINED ENV{ANDROID_NDK})
  include("$ENV{ANDROID_NDK}/build/cmake/android.toolchain.cmake")
else()
  message(FATAL_ERROR "ANDROID_NDK environment variable is not set")
endif()
