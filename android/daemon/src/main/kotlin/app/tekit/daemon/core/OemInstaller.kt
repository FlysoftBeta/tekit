package app.tekit.daemon.core

import android.content.ComponentName
import android.content.Intent
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.InstalledPackage
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Installs an APK through the OEM's exported `MdmSilentInstallReceiver`. Every install path — the
 * boot deployment, a self-update and the App's normal install — goes through the one [install] here;
 * they differ only in the APK's source path and the timeout.
 *
 * teksystemd runs from `app_process` without an ActivityManager ProcessRecord, so it cannot bind OEM
 * services; the receiver is a broadcast target and works from the same Context. It authorizes a
 * request by the `package` extra; `com.iflytek.mdmstore` is in its fixed trusted list.
 *
 * The receiver runs as the mdmservice UID and cannot read `/data/local/tmp`, so every install is
 * staged at `/sdcard/Download/tekit.apk`. Before the install request the whitelist refresh is sent
 * and given a fixed pause, so the OEM service has already applied it. The install is confirmed by
 * PackageManager reaching the target version; a same-version overwrite is confirmed by the install
 * time moving, so an overwrite install waits for a real reinstall rather than passing at once.
 */
internal class OemInstaller(private val system: SystemContext) {
    /**
     * Stages, refreshes, broadcasts, waits for the install, and removes the public copy. Waits until
     * PackageManager reports at least [targetVersion] and — when the package was already installed —
     * a changed install time, so a same-version overwrite is confirmed.
     */
    suspend fun install(apkPath: String, packageName: String, targetVersion: Int, timeout: Duration) =
        withContext(Dispatchers.IO) {
            val before = installedPackage(packageName)
            requestInstall(publish(File(apkPath)))
            awaitInstalled(packageName, targetVersion, before, timeout)
            removePublishedApk()
        }

    /**
     * Refreshes the OEM whitelist before asking for the install. The refresh is delivered
     * asynchronously, so the fixed pause keeps the install from overtaking it.
     */
    private suspend fun requestInstall(published: File) {
        system.sendRefreshDataBroadcast()
        delay(REFRESH_SETTLE_MS)
        request(published)
    }

    private fun request(published: File) {
        val intent = Intent(Endpoints.MDM_SILENT_INSTALL_ACTION)
            .setComponent(
                ComponentName(
                    Endpoints.MDM_SERVICE_PACKAGE,
                    Endpoints.MDM_SILENT_INSTALL_RECEIVER_CLASS,
                ),
            )
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            .putExtra("package", Endpoints.MDM_INSTALL_SOURCE_PACKAGE)
            .putExtra("path", published.absolutePath)
            .putExtra("installPkg", Endpoints.APP_PACKAGE)
        system.sendBroadcast(intent)
        Log.i(TAG, "requested silent install of ${published.absolutePath}")
    }

    private fun publish(source: File): File {
        val target = File(Endpoints.PUBLIC_APK_PATH)
        val directory = target.parentFile
            ?: throw RpcException(ErrorCode.IO_ERROR, "no directory for ${Endpoints.PUBLIC_APK_PATH}")
        try {
            if (source.canonicalFile == target.canonicalFile) {
                return target
            }
            if (!directory.isDirectory && !directory.mkdirs()) {
                throw IOException("could not create ${directory.absolutePath}")
            }
            source.copyTo(target, overwrite = true)
            try {
                if (!target.setReadable(true, false)) {
                    Log.w(TAG, "could not make ${target.absolutePath} world-readable")
                }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not make ${target.absolutePath} world-readable: ${failure.message}")
            }
            return target
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not copy $source to $target: ${failure.message}",
                failure,
            )
        }
    }

    private suspend fun awaitInstalled(
        packageName: String,
        targetVersion: Int,
        before: InstalledPackage?,
        timeout: Duration,
    ) {
        val deadline = System.currentTimeMillis() + timeout.inWholeMilliseconds
        while (System.currentTimeMillis() < deadline) {
            val installed = installedPackage(packageName)
            // A fresh install has no `before`; an overwrite is only done once the install time moves.
            val reinstalled = before == null || installed?.lastUpdateTime != before.lastUpdateTime
            if (installed != null && installed.versionCode >= targetVersion && reinstalled) {
                return
            }
            delay(INSTALL_POLL_MS)
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "silentInstall did not install $packageName $targetVersion within " +
                "${timeout.inWholeSeconds}s",
        )
    }

    private fun installedPackage(packageName: String): InstalledPackage? = try {
        Framework.installedPackage(packageName, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        null
    }

    /** Removes the public copy after PackageManager reports the installed version. */
    fun removePublishedApk() {
        val apk = File(Endpoints.PUBLIC_APK_PATH)
        if (apk.exists() && !apk.delete()) {
            Log.w(TAG, "could not remove ${apk.absolutePath}")
        }
    }

    private companion object {
        const val TAG = "teksystemd-mdm"
        const val INSTALL_POLL_MS = 1_000L
        const val REFRESH_SETTLE_MS = 2_000L
    }
}
