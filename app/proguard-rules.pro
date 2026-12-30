# Optimized shipped build (see debug build type in build.gradle.kts).
# Manifest components (IME service, MainActivity) are kept by the default
# Android rules; ML Kit / coroutines ship their own consumer rules.
# No reflection is used in app code, so no broad keep rules are needed.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-dontwarn org.jetbrains.annotations.**
# ML Kit Translate / Play Services optional classes: translation is
# on-device and the app has no INTERNET permission; missing optional
# classes must not fail the optimized build.
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.firebase.**
# Optional annotation/utility classes referenced by ML Kit / AndroidX
# libraries but not present at runtime; missing-class warnings for
# these must not fail the optimized build.
-dontwarn com.google.common.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.**
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
# ONNX Runtime Android JNI classes must remain intact under R8 minification.
-keep class ai.onnxruntime.** { *; }
-keepclassmembers class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
