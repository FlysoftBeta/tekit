package app.tekit.daemon.install

import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.installedVersionName
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * `mdm.install`: installs the APK set the App streams and reports the version PackageManager ends up
 * with.
 *
 * The catalogue row is not touched: `mdm.rowWrite` owns it, and the install only requires that a row
 * for the requested package and version already exists. The whitelist entry and the mdmservice
 * refresh run before the session so the OEM install path accepts the package.
 *
 * The handler never closes the descriptors (the server owns them) and keeps no state of its own: the
 * daemon creates, writes and commits its own install session.
 */
internal class InstallHandlers(private val runtime: DaemonRuntime) {
    fun register(server: DaemonServer) {
        server.registerFile(Methods.MdmInstall) { params, files -> install(params, files) }
    }

    private fun install(params: MdmInstallParams, files: List<ParcelFileDescriptor>): MdmInstalled {
        val workflow = InstallWorkflow(runtime)
        val request = InstallRequest.validate(params, files.size)
        InstallRow.require(runtime.mdmCatalog.queryByPackage(request.packageName), request)
        val installed = workflow.install(
            files,
            InstallMetadata(request.packageName, request.versionCode, request.size),
            request.timeoutMs,
            restoreVisibility = true,
        )
        return MdmInstalled(
            packageName = request.packageName,
            versionCode = installed.longVersionCode.toInt(),
            versionName = installed.installedVersionName(),
        )
    }
}

/**
 * The validated part of an `mdm.install` call. Everything is checked before the catalogue is read, so
 * a malformed request never reaches the provider. The descriptors are not part of this value:
 * [InstallHandlers] hands them to the installer in the order the App sent them (base first, then
 * splits) and never closes them.
 */
internal data class InstallRequest(
    val packageName: String,
    val versionCode: Int,
    val size: Long,
    val timeoutMs: Long,
    val fileCount: Int,
) {
    companion object {
        const val MAX_FILES = 64

        fun validate(params: MdmInstallParams, fileCount: Int): InstallRequest {
            if (params.packageName == Endpoints.APP_PACKAGE) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "app.tekit is installed by update.install, not by mdm.install",
                )
            }
            if (params.packageName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
            }
            if (params.versionCode <= 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "version code ${params.versionCode} is not positive",
                )
            }
            if (params.size < 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "install size ${params.size} is negative",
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
            return InstallRequest(
                packageName = params.packageName,
                versionCode = params.versionCode,
                size = params.size,
                timeoutMs = params.timeoutMs,
                fileCount = fileCount,
            )
        }
    }
}

/**
 * The catalogue precondition of `mdm.install`: a row for the package and version must exist, because
 * mdmservice removes a package it cannot match to a row.
 */
internal object InstallRow {
    fun require(row: MdmRow?, request: InstallRequest) {
        if (row == null) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue has no row for ${request.packageName}; " +
                    "write it with mdm.rowWrite first",
            )
        }
        if (row.versionCode != request.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue row for ${request.packageName} has version code " +
                    "${row.versionCode}, installing ${request.versionCode}; " +
                    "write the matching row with mdm.rowWrite first",
            )
        }
    }
}
