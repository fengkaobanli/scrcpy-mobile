# Keep Xposed module entry class and self-check methods intact
-keep class com.fengkaobanli.scrcpycam.hook.** { *; }
-keep class de.robv.android.xposed.** { *; }
-dontwarn de.robv.android.xposed.**

# Keep merged Android Companion components, socket protocol, and OEM reflection helpers
-keep class com.scrcpy.remote.companion.** { *; }
-keep class com.fengkaobanli.scrcpycam.companion.** { *; }
-dontwarn com.oplus.multiapp.**
-dontwarn oplus.content.pm.**
-dontwarn com.color.multiapp.**
