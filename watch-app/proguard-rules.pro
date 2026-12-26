# Keep LSPosed / Xposed entry points and self-status check
-keep class dev.watchcontact.watch.hook.** { *; }
-keep class dev.watchcontact.watch.service.ContactStateProvider { *; }
-keep class com.hdz.wearcontrol.** { *; }
-keep class dev.watchcontact.protocol.** { *; }

# Keep Xposed API references (compileOnly)
-dontwarn de.robv.android.xposed.**
-keep class de.robv.android.xposed.** { *; }
-dontwarn android.bluetooth.**
-dontwarn android.telephony.**
