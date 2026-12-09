# teksystemd and tekadbd are started by class name from app_process command lines, and their
# classes override hidden framework interfaces that R8 only sees as missing classes.
-keep class app.tekit.daemon.** { *; }

# The daemon compiles against the :hidden-api stubs, which exist only in the device framework.
# Keep this list equal to the classes in android/hidden-api.
-dontwarn android.app.ContentProviderHolder
-dontwarn android.app.IActivityManager
-dontwarn android.app.IActivityManager$*
-dontwarn android.app.IActivityTaskManager
-dontwarn android.app.IActivityTaskManager$*
-dontwarn android.content.IContentProvider
-dontwarn android.content.IIntentReceiver
-dontwarn android.content.IIntentReceiver$*
-dontwarn android.content.IIntentSender
-dontwarn android.content.IIntentSender$*
-dontwarn android.content.pm.IPackageDeleteObserver2
-dontwarn android.content.pm.IPackageDeleteObserver2$*
-dontwarn android.content.pm.IPackageInstaller
-dontwarn android.content.pm.IPackageInstallerSession
-dontwarn android.content.pm.IPackageManager
-dontwarn android.content.pm.IPackageManager$*
-dontwarn android.content.pm.ParceledListSlice
-dontwarn android.os.IUserManager
-dontwarn android.os.IUserManager$*
-dontwarn android.os.ServiceManager
-dontwarn android.os.SystemProperties
-dontwarn android.view.IWindowManager
-dontwarn android.view.IWindowManager$*

# Keep class names so error descriptions and daemon logs stay readable on the device.
-dontobfuscate

# libmihomo calls back into the kernel object by name (owner.go).
-keepclassmembers class app.tekit.mihomo.MihomoCore {
    private static java.lang.String resolvePackage(int, java.lang.String, int, java.lang.String, int);
}
