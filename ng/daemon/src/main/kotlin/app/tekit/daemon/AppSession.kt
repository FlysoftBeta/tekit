package app.tekit.daemon

import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager

/**
 * The App process this daemon is currently attached to.
 *
 * [packageManager] and [packageInstaller] are the only package services the daemon may use: its
 * domain cannot look up the `package` service, so the App passes both binders through the bridge
 * reply. [appUid] is likewise the reply value, not a package-name lookup.
 */
internal data class AppSession(
    val appUid: Int,
    val packageName: String,
    val sourceDir: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val packageManager: IPackageManager,
    val packageInstaller: IPackageInstaller,
)
