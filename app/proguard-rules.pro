# R8 / ProGuard rules for Zhuyin9GridIME Release builds.

# Preserve readable stack traces for diagnostics
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# 1. Android system entry points: IME Service, Activities, Custom Views, BackupAgent
-keep public class * extends android.inputmethodservice.InputMethodService { *; }
-keep public class * extends android.app.Activity { *; }
-keep public class * extends android.app.backup.BackupAgent { *; }
-keep public class * extends android.app.backup.BackupAgentHelper { *; }
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public void set*(...);
    public *** get*();
}
-keep class com.zhuyin9grid.ime.Zhuyin9GridImeService { *; }
-keep class com.zhuyin9grid.ime.MainActivity { *; }
-keep class com.zhuyin9grid.ime.KeyboardCanvasView { *; }
-keep class com.zhuyin9grid.ime.KeyboardCanvasView$* { *; }

# 2. User lexicon JSON persistence, manual export/import, and Android Auto Backup models
-keep class com.zhuyin9grid.ime.UserDictionaryStore { *; }
-keep class com.zhuyin9grid.ime.UserDictionaryStore$* { *; }
-keep class com.zhuyin9grid.ime.LearnedWordItem { *; }
-keep class com.zhuyin9grid.ime.BigramRecord { *; }
-keep class com.zhuyin9grid.ime.TrigramRecord { *; }
-keep class com.zhuyin9grid.ime.CustomPhraseItem { *; }
-keep class com.zhuyin9grid.ime.LexiconImportSummary { *; }

# Keep preference enums & settings models (serialized to SharedPreferences & Auto Backup)
-keep class com.zhuyin9grid.ime.ImePreferences { *; }
-keep class com.zhuyin9grid.ime.ZhuyinLayoutPreset { *; }
-keep class com.zhuyin9grid.ime.InputKeyboardMode { *; }
-keep class com.zhuyin9grid.ime.KeyboardThemePreset { *; }
-keep class com.zhuyin9grid.ime.SpacebarSwipeMode { *; }
-keep class com.zhuyin9grid.ime.TouchOffsetCalibrator { *; }
-keepclassmembers enum com.zhuyin9grid.ime.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 3. SQLite dictionary models & Kotlin Coroutines / Metadata safety
-keep class com.zhuyin9grid.ime.SqliteDictStore { *; }
-keep class com.zhuyin9grid.ime.DictHit { *; }
-keep class com.zhuyin9grid.ime.DictEntry { *; }
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# 4. Suppress benign compile-time warnings for optional third-party/annotation classes
-dontwarn org.jetbrains.annotations.**
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.firebase.**
-dontwarn com.google.common.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.**
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
