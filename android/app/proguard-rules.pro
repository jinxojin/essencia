# Essencia Mobile ProGuard rules.
# UniFFI loads libessencia_core.so via JNA-style System.loadLibrary in the
# generated bindings; keep the generated package and JNA entry points.
# This also covers every generated `with_foreign` callback class
# (ExternalLlmDriver, LocalApiMutationObserver, LocalApiClientObserver,
# AskTokenCallback + their Rust-side callback wrappers), which all live
# under `uniffi.**`.
-keep class uniffi.** { *; }
-dontwarn uniffi.**
-keep class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**
# Native bridges (ADR-0104 LiteRT-LM, ADR-0105/0106 local API, ADR-0108
# client observer): the experimental engine driver implements the UniFFI
# `ExternalLlmDriver` foreign callback — keep it by name so a future
# refactor can never rename what the native side references through the
# generated bindings. The `LocalApiMutationObserver` and
# `LocalApiClientObserver` implementations are interface-dispatched
# (R8 lambda-optimizes the anonymous objects), so the `uniffi.**` rule
# above is their full coverage; `LocalApiService` is a manifest-declared
# component kept explicitly for the same refactor-safety reason.
-keep class dev.essencia.mobile.home.LiteRtEngineDriver { *; }
-keep class dev.essencia.mobile.localapi.LocalApiService { *; }
# litertlm-android 0.21.0 ships no consumer proguard.txt inside its AAR.
# Without this rule R8 strips JNI-constructed/inspected members (confirmed
# in release usage.txt: BenchmarkInfo.<init> + fields, SamplerConfig and
# ThinkingConfig getters/fields, SpeculativeDecodingConfig), breaking
# nativeConversationGetBenchmarkInfo() so v0.6.0 fell back to ~3x-lower
# MTP chunk counting in the Engine check.
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
# sherpa-onnx 2.0.4 AAR (ADR-0112 Slice 2): keep JNI-invoked classes/fields.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
# Coroutine/generic signatures must survive for exception and state
# machinery; ZXing's embedded scanner is reached by name from its
# own activity/fragment classes.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
-keep class com.journeyapps.** { *; }
-dontwarn com.journeyapps.**
