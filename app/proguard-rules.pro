# KiwaSync ProGuard / R8 rules

# Preserve Go Mobile / librclone JNI bridge classes when librclone.aar is linked
-keep class org.rclone.gomobile.** { *; }
-keep class go.** { *; }
-dontwarn org.rclone.gomobile.**
-dontwarn go.**

# OkHttp detects these optional TLS providers reflectively. They are not bundled
# because Android supplies its platform TLS implementation; absence is intentional.
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
