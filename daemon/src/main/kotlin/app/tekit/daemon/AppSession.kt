package app.tekit.daemon

import android.app.IActivityTaskManager
import android.app.usage.IUsageStatsManager
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager
import android.view.IWindowManager
import app.tekit.protocol.AppRole

/**
 * The App process this daemon is currently attached to.
 *
 * [packageManager], [packageInstaller], [windowManager], [activityTaskManager] and
 * [usageStatsManager] are the system services the daemon may use: its vendor domain cannot look
 * them up, so the App passes the binders through the bridge reply. [appUid] is likewise the reply
 * value, not a package-name lookup. [sourceDir] is the installed APK and [processSourceDir] the one the
 * App process was started from, or null when its build does not report it. [notHydrated] is Main's
 * persisted hydration declaration from its attach reply; Companion always reports false.
 */
internal data class AppSession(
    val role: AppRole,
    val userId: Int,
    val appUid: Int,
    val packageName: String,
    val sourceDir: String,
    val processSourceDir: String?,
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
    val notHydrated: Boolean,
)
