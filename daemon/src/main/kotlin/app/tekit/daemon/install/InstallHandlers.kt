package app.tekit.daemon.install

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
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
        val services = attachedServices()
        val request = InstallRequest.validate(params, files.size)
        InstallRow.require(runtime.mdmCatalog.queryByPackage(request.packageName), request)
        val metadata = InstallMetadata(request.packageName, request.versionCode)
        MdmInstallOperation(
            framework = frameworkInstall(settings = runtime.mainScope.settings),
            refresh = { runtime.mdmCatalog.sendRefreshBroadcast(runtime.system) },
        ).install(
            metadata = metadata,
            expected = request.files,
            fileCount = files.size,
            timeoutMs = request.timeoutMs,
        ) {
            services.installer.installFromFds(files, request.files, metadata, request.timeoutMs)
        }
        val installed = services.packages.getPackageInfo(request.packageName, 0)
        return MdmInstalled(
            packageName = request.packageName,
            versionCode = installed.longVersionCode.toInt(),
            versionName = installed.installedVersionName(),
        )
    }

    /** Both services exist only after an App session; without one the bridge cannot be up. */
    private fun attachedServices(): Services {
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
        val installer = runtime.mainScope.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the main installer is not available")
        val packages = runtime.mainScope.packages
            ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the main package service is not available",
            )
        return Services(installer, packages)
    }

    private fun PackageInfo.installedVersionName(): String =
        versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

    private class Services(val installer: Installer, val packages: Packages)
}

/**
 * The validated part of an `mdm.install` call. Everything is checked before the catalogue is read, so
 * a malformed request never reaches the provider. The descriptors are not part of this value:
 * [InstallHandlers] hands them to the installer in the order the App sent them (base first, then
 * splits) and never closes them; [files] describes them in the same order.
 */
internal data class InstallRequest(
    val packageName: String,
    val versionCode: Int,
    val files: List<ExpectedFile>,
    val timeoutMs: Long,
) {
    companion object {
        const val MAX_FILES = 64
        private val MD5 = Regex("[0-9a-f]{32}")

        fun validate(params: MdmInstallParams, fileCount: Int): InstallRequest {
            if (params.packageName == Endpoints.APP_PACKAGE) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "app.tekit is installed by update.install or companion.setup, " +
                        "not by mdm.install",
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
            if (fileCount !in 1..MAX_FILES) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "mdm.install takes 1 to $MAX_FILES APK files, got $fileCount",
                )
            }
            if (params.files.size != fileCount) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "mdm.install got $fileCount APK files but ${params.files.size} file descriptions",
                )
            }
            params.files.forEach { file ->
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
            if (params.timeoutMs <= 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "install timeout ${params.timeoutMs} is not positive",
                )
            }
            return InstallRequest(
                packageName = params.packageName,
                versionCode = params.versionCode,
                files = params.files.map { ExpectedFile(it.size, it.md5) },
                timeoutMs = params.timeoutMs,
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
