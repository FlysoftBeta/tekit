package app.tekit.daemon.install

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.mdm.InstallWhitelist
import app.tekit.daemon.system.InstallMetadata
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

internal class InstallWorkflow(private val runtime: DaemonRuntime) {
    init {
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
    }

    private val installer = runtime.installer
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
    private val packages = runtime.packages
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")

    /** Installs after the caller has validated its request and checked the catalogue row. */
    fun install(
        files: List<ParcelFileDescriptor>,
        metadata: InstallMetadata,
        timeoutMs: Long,
        restoreVisibility: Boolean,
    ): PackageInfo {
        InstallWhitelist.add(runtime.settings, metadata.packageName)
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        installer.installFromFds(files, metadata, timeoutMs, restoreVisibility)
        return packages.getPackageInfo(metadata.packageName)
    }
}

internal fun PackageInfo.installedVersionName(): String =
    versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()
