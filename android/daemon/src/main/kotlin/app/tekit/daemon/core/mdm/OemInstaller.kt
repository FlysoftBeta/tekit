package app.tekit.daemon.core.mdm

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.Endpoints
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Installs an APK, with any split APKs, through a PackageInstaller session committed as the
 * OEM-trusted installer. Every install path — the boot deployment, a self-update and the App's normal install — goes through the
 * one [install] here; they differ only in the APK source paths and the timeout.
 *
 * teksystemd runs as the system UID, which owns INSTALL_PACKAGES. The OEM framework lets the session
 * commit without a user prompt when the target package is in the `install_whitelist`
 * `Settings.Global` and the installer is [Endpoints.PACKAGE_INSTALLER_PACKAGE], so [install] adds the
 * package to that list first and streams the APKs straight from [apkPaths] — no public copy. The MDM
 * whitelist refresh is sent and given a fixed pause before the install so the OEM has applied tekit's
 * mdmstore row (asserted by the caller) and will not silent-uninstall the new package when
 * PACKAGE_ADDED fires.
 */
internal class OemInstaller(private val system: SystemContext) {
    /** [apkPaths] lists the base APK first. */
    suspend fun install(apkPaths: List<String>, packageName: String, targetVersion: Int, timeout: Duration) =
        withContext(Dispatchers.IO) {
            system.ensureInstallWhitelisted(packageName)
            system.sendRefreshDataBroadcast()
            delay(REFRESH_SETTLE_MS)
            Framework.sessionInstall(
                apkPaths,
                packageName,
                targetVersion,
                Endpoints.PACKAGE_INSTALLER_PACKAGE,
                Endpoints.USER_ID,
                timeout.inWholeMilliseconds,
            )
            Log.i(TAG, "installed $packageName $targetVersion from $apkPaths")
        }

    private companion object {
        const val TAG = "teksystemd-mdm"
        const val REFRESH_SETTLE_MS = 2_000L
    }
}
