# Optimize aggressively for <5 MB target on 512 MB RAM / 4 GB eMMC Android TV
-allowaccessmodification
-repackageclasses 'com.tvresetbridge.tv.o'

# Keep Android entrypoints
-keep public class * extends android.app.Activity
-keep public class * extends android.app.admin.DeviceAdminReceiver

# Safe reflection on Android hidden SystemProperties (gracefully handled on failure)
-dontwarn android.os.SystemProperties
-dontwarn javax.naming.**
