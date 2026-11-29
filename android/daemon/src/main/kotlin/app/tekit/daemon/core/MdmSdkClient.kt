package app.tekit.daemon.core

import android.content.ComponentName
import android.content.Intent
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Requests an OEM silent install through the exported `MdmSilentInstallReceiver`.
 *
 * teksystemd runs from `app_process` without an ActivityManager ProcessRecord, so it cannot bind
 * OEM services; the receiver is a broadcast target and works from the same Context. It authorizes
 * a request by the `package` extra; `com.iflytek.mdmstore` is in its fixed trusted list.
 *
 * The receiver runs as the mdmservice UID and cannot read `/data/local/tmp`, so every install is
 * staged at `/sdcard/Download/tekit.apk`. Before the install request the whitelist refresh is sent
 * and given a fixed pause, so the OEM service has already applied it. The boot and self-update
 * callers poll PackageManager and remove the copy; [install] does that for the App's normal
 * installs.
 */
internal class MdmSdkClient(private val system: SystemContext) {
    suspend fun silentInstall(apkPath: String) = withContext(Dispatchers.IO) {
        requestInstall(publish(File(apkPath)))
    }

    /** Used by the App's normal install path: stage, broadcast, wait for PackageManager, remove. */
    suspend fun install(apkPath: String, packageName: String, versionCode: Long) =
        withContext(Dispatchers.IO) {
            requestInstall(publish(File(apkPath)))
            awaitInstalled(packageName, versionCode)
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

    private suspend fun awaitInstalled(packageName: String, versionCode: Long) {
        val deadline = System.currentTimeMillis() + INSTALL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val installed = try {
                Framework.versionCode(packageName, Endpoints.USER_ID).toLong()
            } catch (failure: RpcException) {
                -1L
            }
            if (installed >= versionCode) {
                return
            }
            delay(INSTALL_POLL_MS)
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "silentInstall did not install $packageName $versionCode within " +
                "${INSTALL_TIMEOUT_MS / 1000}s",
        )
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
        const val INSTALL_TIMEOUT_MS = 120_000L
        const val INSTALL_POLL_MS = 1_000L
        const val REFRESH_SETTLE_MS = 2_000L
    }
}
