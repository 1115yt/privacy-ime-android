# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# disable obfuscation
-dontobfuscate

# Keep JNI interface
-keep class org.fcitx.fcitx5.android.core.* { *; }
-keep class org.fcitx.fcitx5.android.data.pinyin.customphrase.PinyinCustomPhrase {
    public <init>(...);
}

# Keep dependency magic
-keep class ** extends org.mechdancer.dependency.Component {
    int hashCode();
    boolean equals(java.lang.Object);
}

# remove kotlin null checks
-processkotlinnullchecks remove

# Uncomment this to preserve the line number information for
# debugging stack traces.
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# OkHttp & Okio (WebSocket sync & private HTTPS ASR)
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**

# BouncyCastle (pure-JVM Argon2id KDF)
-keep class org.bouncycastle.crypto.generators.Argon2BytesGenerator { *; }
-keep class org.bouncycastle.crypto.params.Argon2Parameters { *; }
-keep class org.bouncycastle.crypto.params.Argon2Parameters$Builder { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**

# Sherpa-ONNX offline ASR
-keep class com.k2fsa.sherpa.onnx.** { *; }

# SMS NotificationListenerService & FileProvider
-keep class org.fcitx.fcitx5.android.sms.SmsNotificationListenerService { *; }
-keep class org.fcitx.fcitx5.android.root.RootClipboardHelper {
    public static void main(java.lang.String[]);
}
-keep class androidx.core.content.FileProvider { *; }

# kotlinx.serialization sync payloads
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class org.fcitx.fcitx5.android.sync.** {
    *** Companion;
}
-keep @kotlinx.serialization.Serializable class org.fcitx.fcitx5.android.sync.** { *; }
-keepclassmembers @kotlinx.serialization.Serializable class * {
    static *** Companion;
    *** serializer(...);
}
