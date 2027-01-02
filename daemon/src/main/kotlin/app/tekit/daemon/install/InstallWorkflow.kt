package app.tekit.daemon.install

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.mdm.InstallWhitelist
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException

internal class InstallWorkflow(private val runtime: DaemonRuntime) {
    init {
        runtime.requireMainSession()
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
        runtime.mdmCatalog.refresh()
        val persistentUpdate = PersistentAppUpdate(runtime.settings, runtime.providers, packages)
        installer.installFromFds(files, metadata, timeoutMs, restoreVisibility) {
            persistentUpdate.prepare(metadata.packageName)
        }
        refreshLauncher(metadata.packageName)
        return packages.getPackageInfo(metadata.packageName)
    }

    /** Commits an already validated self-update session through the normal replacement path. */
    fun commitUpdate(
        staged: Installer.StagedInstall,
        metadata: InstallMetadata,
        timeoutMs: Long,
        writeRow: () -> Unit,
        restoreRow: () -> Unit,
    ): PackageInfo {
        installer.commit(staged, metadata, timeoutMs, restoreVisibility = false, prepareCommit = {
            writeRow()
            InstallWhitelist.add(runtime.settings, metadata.packageName)
            runtime.mdmCatalog.refresh()
            PersistentAppUpdate(runtime.settings, runtime.providers, packages).prepare(metadata.packageName)
        }, settleFailure = restoreRow)
        refreshLauncher(metadata.packageName)
        return packages.getPackageInfo(metadata.packageName)
    }

    private fun refreshLauncher(installedPackage: String) {
        try {
            val uid = packages.getPackageUid(Endpoints.IFly_LAUNCHER_PACKAGE)
            runtime.providers.killUid(uid, "tekit: installed $installedPackage")
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                Log.w(TAG, "could not refresh the iFlytek launcher after installing $installedPackage", failure)
            }
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-install"
    }
}

/** Checks that the catalogue contains the package and version before installation. */
internal object InstallRow {
    fun require(
        row: MdmRow?,
        packageName: String,
        versionCode: Int,
        writeMethod: String? = null,
    ): MdmRow {
        val writer = writeMethod?.let { " with $it" }.orEmpty()
        if (row == null) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue has no row for $packageName; write it$writer first",
            )
        }
        if (row.versionCode != versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue row for $packageName has version code ${row.versionCode}, " +
                    "installing $versionCode; write the matching row$writer first",
            )
        }
        return row
    }
}
