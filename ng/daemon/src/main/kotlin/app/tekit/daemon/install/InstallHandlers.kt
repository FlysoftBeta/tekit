package app.tekit.daemon.install

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * `mdm.install`: the catalogue row and the install whitelist are written before the package, and the
 * row is corrected to the version PackageManager actually reports once the installer confirms.
 *
 * The order is the OEM contract: mdmservice removes a package it cannot match to a row, so the row
 * must exist first. A row without the package is the safe intermediate and the next reconcile drops
 * it, so a failure after the row write leaves both the row and the whitelist in place. The handler
 * never closes the descriptors (the server owns them) and keeps no state of its own: the daemon
 * creates, writes and commits its own install session.
 */
internal class InstallHandlers(private val runtime: DaemonRuntime) {
    fun register(server: DaemonServer) {
        server.registerFile(Methods.MdmInstall) { params, files -> install(params, files) }
    }

    private fun install(params: MdmInstallParams, files: List<ParcelFileDescriptor>) {
        val services = attachedServices()
        val request = InstallRequest.validate(params, files.size)
        val row = request.row
        runtime.mdmCatalog.upsert(row)
        runtime.settings.addInstallWhitelist(row.packageName)
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        services.installer.installFromFds(
            files,
            InstallMetadata(row.packageName, row.versionCode, row.size),
            request.timeoutMs,
        )
        val installed = services.packages.getPackageInfo(row.packageName, 0)
        val installedVersionCode = installed.longVersionCode.toInt()
        if (installedVersionCode != row.versionCode) {
            runtime.mdmCatalog.upsert(
                InstalledRow.rewrite(row, installedVersionCode, installed.installedVersionName()),
            )
        }
    }

    /** Both services exist only after an App session; without one the bridge cannot be up. */
    private fun attachedServices(): Services {
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
        val installer = runtime.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
        val packages = runtime.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        return Services(installer, packages)
    }

    private fun PackageInfo.installedVersionName(): String =
        versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

    private class Services(val installer: Installer, val packages: Packages)
}

/**
 * The validated part of an `mdm.install` call. Everything is checked before the catalogue is
 * touched, so a malformed request never leaves a row behind. The descriptors are not part of this
 * value: [InstallHandlers] hands them to the installer in the order the App sent them (base first,
 * then splits) and never closes them.
 */
internal data class InstallRequest(
    val row: MdmRow,
    val timeoutMs: Long,
    val fileCount: Int,
) {
    companion object {
        const val MAX_FILES = 8

        fun validate(params: MdmInstallParams, fileCount: Int): InstallRequest {
            val row = params.row
            if (row.packageName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
            }
            if (row.versionCode <= 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "version code ${row.versionCode} is not positive",
                )
            }
            if (!row.rating.isFinite()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "rating ${row.rating} is not finite")
            }
            if (!row.md5.isHex()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "md5 ${row.md5} is not a hex string")
            }
            if (!row.signature.isHex()) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "signature ${row.signature} is not a hex string",
                )
            }
            if (fileCount !in 1..MAX_FILES) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "mdm.install takes 1 to $MAX_FILES APK files, got $fileCount",
                )
            }
            if (params.timeoutMs <= 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "install timeout ${params.timeoutMs} is not positive",
                )
            }
            if (row.size < 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "install size ${row.size} is negative",
                )
            }
            return InstallRequest(row = row, timeoutMs = params.timeoutMs, fileCount = fileCount)
        }

        private fun String.isHex(): Boolean =
            isNotEmpty() && all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}

/**
 * The row that outlives a successful install. PackageManager's version is authoritative: when the
 * install left an already-newer package in place, keeping the requested version would make
 * mdmservice see a row/package mismatch and remove the package. Signature, md5 and size stay those
 * of the APK that was requested; only the version follows what is actually installed.
 */
internal object InstalledRow {
    fun rewrite(row: MdmRow, installedVersionCode: Int, installedVersionName: String): MdmRow =
        if (row.versionCode == installedVersionCode) {
            row
        } else {
            row.copy(versionCode = installedVersionCode, versionName = installedVersionName)
        }
}
