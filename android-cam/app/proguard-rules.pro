# Keep Xposed module entry class and self-check methods intact
-keep class com.fengkaobanli.scrcpycam.hook.** { *; }
-keep class de.robv.android.xposed.** { *; }
-dontwarn de.robv.android.xposed.**
