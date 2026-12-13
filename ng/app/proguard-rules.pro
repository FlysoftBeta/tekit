# R8 is off for the ng release (isMinifyEnabled = false) until the signed APK is verified on a
# device. These rules are the contract for the pass that enables it: they keep every class that is
# started by name, exposed through AIDL or reached by reflection.

# app_process entrypoints and their helpers. The App starts tekit-daemon and the bootstrap helper by
# class name, so these names and main methods must survive a future R8 pass.
-keep class app.tekit.daemon.** { *; }
-keep class app.tekit.adb.** { *; }
-keep class app.tekit.protocol.** { *; }
-keep class app.tekit.activation.** { *; }
-keep class app.tekit.bridge.** { *; }

# Components the framework instantiates by name from the manifest.
-keep class app.tekit.TekitApplication { *; }
-keep class app.tekit.MainActivity { *; }
-keep class app.tekit.EngineerModeActivationService { *; }
-keep class app.tekit.BridgeProvider { *; }
# The manifest declares no broadcast receivers.

# kotlinx.serialization resolves generated serializers through the companion and class names.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class app.tekit.** {
    *** Companion;
}
-keepclasseswithmembers class app.tekit.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.tekit.**$$serializer { *; }

# The daemon compiles against the :hidden-api compile-only stubs; the real classes exist only in
# the device framework. Keep this list equal to the files in ng/hidden-api.
-dontwarn android.app.ContentProviderHolder
-dontwarn android.app.IActivityManager
-dontwarn android.app.IActivityManager$*
-dontwarn android.app.IActivityTaskManager
-dontwarn android.app.IActivityTaskManager$*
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
