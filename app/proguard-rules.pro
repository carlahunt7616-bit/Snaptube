# SnapTube R8 / ProGuard Configuration

# Keep Room entities and generated database implementation
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# Keep youtubedl-android & FFmpeg classes + Jackson JSON mappers for VideoInfo/VideoFormat
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn com.yausername.**
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.**

# OkHttp optional platform annotations
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Strip verbose debug logs in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
