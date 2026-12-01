# v1.1.55 — R8 keep rules for the shrunk shipped build.
# JNI: native method names must survive (AAudio engine, vendored
# FFmpeg DSD decoder, FFmpegKit).
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.mio.player.data.audio.AaudioEngine { *; }
-keep class com.mio.player.data.audio.AaudioProbe { *; }
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class com.arthenica.** { *; }
# Room entities/DAOs and Retrofit interfaces are kept by their
# consumer rules; keep the app's own data classes used reflectively
# by Room/Gson-style mapping safe.
-keep class com.mio.player.data.db.** { *; }
-keepattributes Signature, InnerClasses, EnclosingMethod
