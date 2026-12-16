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
 * them up, so the App passes the binders through the bridge reply. [appUid] is likewise the reply
 * value, not a package-name lookup. [userId] is the daemon target that opened this provider and is
 * validated against the reply; [role] is the App's declared bridge role. [sourceDir] is the installed
 * APK and [processSourceDir] the one the App process was started from, or null when its build does
 * not report it.
 */
internal enum class SessionRole {
    PRIMARY,
    COMPANION,
}

internal data class AppSession(
    val appUid: Int,
    val userId: Int,
    val role: SessionRole,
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
)
