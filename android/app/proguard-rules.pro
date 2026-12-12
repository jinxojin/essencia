# Essencia Mobile ProGuard rules.
# UniFFI loads libessencia_core.so via JNA-style System.loadLibrary in the
# generated bindings; keep the generated package and JNA entry points.
-keep class uniffi.** { *; }
-dontwarn uniffi.**
-keep class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**
# Coroutine/generic signatures must survive for exception and state
# machinery; ZXing's embedded scanner is reached by name from its
# own activity/fragment classes.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
-keep class com.journeyapps.** { *; }
-dontwarn com.journeyapps.**
