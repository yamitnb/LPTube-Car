# Keep JNI Bridge methods intact for Rust liblptube_core.so
-keep class com.lptube.car.rust.RustBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Media3 / ExoPlayer rules
-dontwarn androidx.media3.**
-keep class androidx.media3.** { *; }
