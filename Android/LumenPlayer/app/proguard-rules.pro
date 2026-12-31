# ============================================================
# DuPlayer v3.4 R8 规则
# 铁律：只删未引用代码，绝不重命名 —— libVLC 的 JNI 通过类名/方法名回调，
#       一旦混淆就会在 native 侧拿到错误的符号并直接崩溃。
# ============================================================

# 不混淆（只做 shrink / optimize）
-dontobfuscate

# 反射 / 序列化 / Parcelable 依赖的元信息
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# 所有 native 方法名（libvlc / libvlcjni 双向回调）
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

# VLC 全保留（3.6.0 大量反射 + JNI 字段访问）
-keep class org.videolan.** { *; }
-dontwarn org.videolan.**

# 枚举 valueOf / values（AspectMode / LibraryLayout / SortMode 走 valueOf）
-keepclassmembers enum * { *; }

# Parcelable CREATOR
-keepclassmembers class * implements android.os.Parcelable { public static final ** CREATOR; }

# Kotlin 元数据（Compose 编译器插件 / 反射注解需要）
-keep class kotlin.Metadata { *; }

# 注意：不要保留 `-keep class kotlin.** { *; }`，那会让 Kotlin 标准库完全无法裁剪。


# ---- v3.8 MediaInfo (net.mediaarea.mediainfo.lib) ----
# JNI 按「包名+类名+方法名」查找 native 实现，一旦被 R8 改名就会 UnsatisfiedLinkError。
# 库很小，整包保留最安全。
-keep class net.mediaarea.mediainfo.lib.** { *; }
-dontwarn net.mediaarea.mediainfo.lib.**

# ---- v3.29 youtubedl-android / Jackson ----
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.youtubedl_common.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn java.beans.**
-dontwarn org.w3c.dom.**

# ---- v3.38 USB exclusive output module (JNI callbacks / foreground service) ----
-keep class com.musicplayer.usbexclusive.** { *; }
-dontwarn com.musicplayer.usbexclusive.**

# ---- youtubedl-android 运行时解压依赖 ----
# Commons Compress 的 ExtraFieldUtils 在静态初始化里用 Class.newInstance() 创建各 ExtraField；
# R8 看不到这种调用，会删掉无参构造器，导致 Python 运行时解压失败。
-keep class com.yausername.** { *; }
-keep class org.apache.commons.compress.archivers.zip.** { *; }
-keep class org.apache.commons.compress.utils.** { *; }

# ---- v3.43 WebView JavascriptInterface 桥方法保护 ----
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
