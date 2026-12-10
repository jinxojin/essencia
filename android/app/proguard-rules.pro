# Essencia Mobile ProGuard rules.
# UniFFI loads libessencia_core.so via JNA-style System.loadLibrary in the
# generated bindings; keep the generated package and JNA entry points.
-keep class uniffi.** { *; }
-dontwarn uniffi.**
-keep class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**
