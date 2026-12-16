# KiwaSync ProGuard / R8 rules

# Preserve Go Mobile / librclone JNI bridge classes when librclone.aar is linked
-keep class org.rclone.gomobile.** { *; }
-keep class go.** { *; }
-dontwarn org.rclone.gomobile.**
-dontwarn go.**
