package app.tekit.daemon.install

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.InstallFile
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.ProfileInstallParams
import app.tekit.protocol.RpcException

/**
 * `mdm.install`: installs the APK set the App streams into the main user and reports the version
 * PackageManager ends up with.
 *
 * This is the main-user OEM path. The catalogue row is not touched: `mdm.rowWrite` owns it, and the
 * install only requires that a row for the requested package and version already exists. The
 * framework install primitive writes the install-whitelist entry and creates, writes and commits
 * the session, so the OEM install path accepts the package; this composition then sends the MDM
 * catalogue refresh explicitly.
 *
 * The handler never closes the descriptors (the server owns them) and keeps no state of its own.
 */
internal class InstallHandlers(private val runtime: DaemonRuntime) {
    fun register(server: DaemonServer) {
        server.registerFile(Methods.MdmInstall) { params, files -> install(params, files) }
    }

    private fun install(params: MdmInstallParams, files: List<ParcelFileDescriptor>): MdmInstalled {
        val binding = runtime.requirePrimaryBinding()
        val request = InstallRequest.validate(params, files.size)
        InstallRow.require(runtime.mdmCatalog.queryByPackage(request.packageName), request)
        val metadata = InstallMetadata(request.packageName, request.versionCode)
        runtime.requireCurrentPrimary(binding)
        MdmInstallOperation(
            framework = frameworkInstall(settings = runtime.mainScope.settings),
            refresh = { runtime.mdmCatalog.sendRefreshBroadcast(runtime.system) },
        ).install(
            metadata = metadata,
            expected = request.files,
            fileCount = files.size,
            timeoutMs = request.timeoutMs,
        ) {
            runtime.requireCurrentPrimary(binding)
            binding.mainInstaller.installFromFds(files, request.files, metadata, request.timeoutMs)
        }
        val installed = binding.mainPackages.getPackageInfo(request.packageName, 0)
        return MdmInstalled(
            packageName = request.packageName,
            versionCode = installed.longVersionCode,
            versionName = installed.installedVersionName(),
        )
    }
}

internal fun PackageInfo.installedVersionName(): String =
    versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

/**
 * The validated part of an `mdm.install` call. Everything is checked before the catalogue is read, so
 * a malformed request never reaches the provider. The descriptors are not part of this value:
 * [InstallHandlers] hands them to the installer in the order the App sent them (base first, then
 * splits) and never closes them; [files] describes them in the same order.
 */
internal data class InstallRequest(
    val packageName: String,
    val versionCode: Long,
    val files: List<ExpectedFile>,
    val timeoutMs: Long,
) {
    companion object {
        const val MAX_FILES = 64
        private val MD5 = Regex("[0-9a-f]{32}")

        fun validate(params: MdmInstallParams, fileCount: Int): InstallRequest =
            validate(params.packageName, params.versionCode.toLong(), params.files, params.timeoutMs, fileCount)

        fun validate(params: ProfileInstallParams, fileCount: Int): InstallRequest =
            validate(params.packageName, params.versionCode, params.files, params.timeoutMs, fileCount)

        private fun validate(
            packageName: String,
            versionCode: Long,
            files: List<InstallFile>,
            timeoutMs: Long,
            fileCount: Int,
        ): InstallRequest {
            if (packageName == Endpoints.APP_PACKAGE) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "app.tekit is installed by update.install or companion.setup, " +
                        "not by a package install method",
                )
            }
            if (packageName.isBlank()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
            }
            if (versionCode <= 0L) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "version code $versionCode is not positive",
                )
            }
            if (fileCount !in 1..MAX_FILES) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "an install takes 1 to $MAX_FILES APK files, got $fileCount",
                )
            }
            if (files.size != fileCount) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "the install got $fileCount APK files but ${files.size} file descriptions",
                )
            }
            files.forEach { file ->
                if (file.size < 0) {
                    throw RpcException(ErrorCode.BAD_REQUEST, "APK size ${file.size} is negative")
                }
                if (!MD5.matches(file.md5)) {
                    throw RpcException(
                        ErrorCode.BAD_REQUEST,
                        "md5 ${file.md5} is not 32 lowercase hex characters",
                    )
                }
            }
            if (timeoutMs <= 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "install timeout $timeoutMs is not positive",
                )
            }
            return InstallRequest(
                packageName = packageName,
                versionCode = versionCode,
                files = files.map { ExpectedFile(it.size, it.md5) },
                timeoutMs = timeoutMs,
            )
        }
    }
}

/**
 * The `mdm.install` upper composition: the framework install primitive, followed by the explicit MDM
 * catalogue refresh. The refresh is a separate MDM-service operation, not part of the install
 * primitive; the caller supplies the session that writes and commits the APK descriptors.
 */
internal class MdmInstallOperation(
    private val framework: FrameworkInstall,
    private val refresh: () -> Unit,
) {
    fun <T> install(
        metadata: InstallMetadata,
        expected: List<ExpectedFile>,
        fileCount: Int,
        timeoutMs: Long,
        session: () -> T,
    ): T {
        val result = framework.install(metadata, expected, fileCount, timeoutMs, session)
        refresh()
        return result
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
        if (row.versionCode.toLong() != request.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue row for ${request.packageName} has version code " +
                    "${row.versionCode}, installing ${request.versionCode}; " +
                    "write the matching row with mdm.rowWrite first",
            )
        }
    }
}
