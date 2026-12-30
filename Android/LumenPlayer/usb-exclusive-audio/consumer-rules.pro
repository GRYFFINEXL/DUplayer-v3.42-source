# Keep JNI native bridge methods and C++ callback targets
-keep class com.musicplayer.usbexclusive.backend.NativeBridges {
    native <methods>;
}
-keep class com.musicplayer.usbexclusive.backend.AAudioNativeCallback {
    *;
}
-keep class com.musicplayer.usbexclusive.backend.UsbDirectNativeCallback {
    *;
}
-keep class com.musicplayer.usbexclusive.model.** { *; }
