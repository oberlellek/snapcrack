# CameraX, Compose and Media3 ship their own consumer rules.
# Keep line numbers so crash reports from release builds stay readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Matrix SDK (only in the "matrix" flavour): the generated bindings are called through JNA by
# name and reflection, so nothing in them may be renamed or removed. The SDK ships no rules.
-keep class org.matrix.rustcomponents.sdk.** { *; }
-keep class uniffi.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-dontwarn java.awt.**
# Called from the SDK's native code by name (HTTPS certificate checks, Android setup).
-keep, includedescriptorclasses class org.rustls.platformverifier.** { *; }
-keep class org.matrix.rustsdk.Android { *; }
