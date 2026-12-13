package app.tekit.daemon

import android.app.IActivityTaskManager
import android.app.usage.IUsageStatsManager
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager
import android.view.IWindowManager

/**
 * The App process this daemon is currently attached to.
 *
 * [packageManager], [packageInstaller], [windowManager], [activityTaskManager] and
 * [usageStatsManager] are the system services the daemon may use: its vendor domain cannot look
 * them up, so the App passes the binders through the bridge reply. [nativeLibraryDir] is the
 * extracted APK library directory; an `app_process` class loader does not search it for
 * `loadLibrary`. [appUid] is likewise the reply value, not a package-name lookup.
 */
internal data class AppSession(
    val appUid: Int,
    val packageName: String,
    val sourceDir: String,
    val nativeLibraryDir: String,
    val primaryAbi: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val packageManager: IPackageManager,
    val packageInstaller: IPackageInstaller,
    val windowManager: IWindowManager,
    val activityTaskManager: IActivityTaskManager?,
    val usageStatsManager: IUsageStatsManager,
)
