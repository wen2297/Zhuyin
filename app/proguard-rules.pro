# Optimized shipped build (see debug build type in build.gradle.kts).
# Manifest components (IME service, MainActivity) are kept by the default
# Android rules; ML Kit / coroutines ship their own consumer rules.
# No reflection is used in app code, so no broad keep rules are needed.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-dontwarn org.jetbrains.annotations.**
