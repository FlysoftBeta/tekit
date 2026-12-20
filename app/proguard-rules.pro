# R8 runs on the release. These rules keep every class that is started by name, exposed through
# AIDL or reached by reflection, and keep the tekit class and member names readable in stack
# traces while the rest of the app is shrunk and optimized.

# app_process entrypoints and their helpers. The App starts tekit-daemon and the bootstrap helper by
# class name, so these names and main methods must survive R8.
-keep class app.tekit.daemon.** { *; }
-keep class app.tekit.adb.** { *; }
-keep class app.tekit.protocol.** { *; }
-keep class app.tekit.activation.** { *; }
-keep class app.tekit.bridge.** { *; }
-keep interface app.tekit.sharing.IPrimaryBridge { *; }
-keep class app.tekit.sharing.IPrimaryBridge$* { *; }
-keep interface app.tekit.sharing.ICompanionVpnEndpoint { *; }
-keep class app.tekit.sharing.ICompanionVpnEndpoint$* { *; }

# Every tekit class and member keeps its name, so crash traces show the source names. Shrinking
# and optimization still run; the rules above keep the cross-process entrypoints whole. The source
# file and line numbers in a trace are restored by retracing with the release mapping file.
-keepnames class app.tekit.** { *; }
-keepattributes SourceFile,LineNumberTable

# Components the framework instantiates by name from the manifest.
-keep class app.tekit.TekitApplication { *; }
-keep class app.tekit.MainActivity { *; }
-keep class app.tekit.SettingsActivity { *; }
-keep class app.tekit.DockActivity { *; }
-keep class app.tekit.InstallActivity { *; }
-keep class app.tekit.BootReceiver { *; }
-keep class app.tekit.EngineerModeActivationService { *; }
-keep class app.tekit.BridgeProvider { *; }
-keep class app.tekit.logs.LogContentProvider { *; }
-keep class app.tekit.vpn.TekitVpnService { *; }

# kotlinx.serialization resolves generated serializers through the companion and class names.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class app.tekit.** {
    *** Companion;
}
-keepclasseswithmembers class app.tekit.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.tekit.**$$serializer { *; }

# The mihomo native library resolves the owner callback and native entrypoints by name and
# signature (mihomo/src/main/go/owner.go). Keep the whole class so a callback signature change does
# not silently drop it from the release APK.
-keep class app.tekit.mihomo.MihomoCore { *; }

# Bootstrap and Daemon compile against the :hidden-api stubs. The real classes exist only in
# the device framework. Keep this list equal to the files in hidden-api.
-dontwarn android.app.ContentProviderHolder
-dontwarn android.app.IActivityManager
-dontwarn android.app.IActivityManager$*
-dontwarn android.app.IActivityTaskManager
-dontwarn android.app.IActivityTaskManager$*
-dontwarn android.app.IApplicationThread
-dontwarn android.app.ProfilerInfo
-dontwarn android.app.admin.IDevicePolicyManager
-dontwarn android.app.admin.IDevicePolicyManager$Stub
-dontwarn android.app.usage.IUsageStatsManager
-dontwarn android.app.usage.IUsageStatsManager$*
-dontwarn android.app.UiAutomation
-dontwarn android.content.IContentProvider
-dontwarn android.content.IIntentReceiver
-dontwarn android.content.IIntentReceiver$*
-dontwarn android.content.IIntentSender
-dontwarn android.content.IIntentSender$*
-dontwarn android.content.pm.IPackageDeleteObserver2
-dontwarn android.content.pm.IPackageDeleteObserver2$*
-dontwarn android.content.pm.IPackageInstaller
-dontwarn android.content.pm.IPackageInstaller$*
-dontwarn android.content.pm.IPackageInstallerSession
-dontwarn android.content.pm.IPackageManager
-dontwarn android.content.pm.IPackageManager$*
-dontwarn android.content.pm.ParceledListSlice
-dontwarn android.os.ServiceManager
-dontwarn android.os.SystemProperties
-dontwarn android.view.IWindowManager
-dontwarn android.view.IWindowManager$*
