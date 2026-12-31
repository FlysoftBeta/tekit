package app.tekit.daemon.update

import android.content.Context
import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.mdm.InstallWhitelist
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus

/**
 * `update.install`: replaces `app.tekit` with the APK the App streams through one descriptor and then
 * restarts tekit-daemon from the installed path.
 *
 * The App writes the target self row before this call; this handler only requires that the row
 * matches the requested version, installs, and follows the version PackageManager actually reports.
 *
 * A persistent App process is refused before anything is written: it would survive the install and
 * the system would restart it from the replaced APK. tekit is kept out of the persistent list, so a
 * device restart makes it an ordinary process.
 *
 * The daemon keeps no update state: the App owns `update.phase` and decides what to do with a lost
 * reply. The restart is scheduled to run after the reply frame has been sent, so it never blocks it.
 * The handler never closes the descriptor; [DaemonServer] owns it.
 */
internal class UpdateHandlers(private val runtime: DaemonRuntime) {
    fun register(server: DaemonServer) {
        server.registerFile(Methods.UpdateInstall) { params, files -> install(params, files) }
    }

    private fun install(params: UpdateInstallParams, files: List<ParcelFileDescriptor>): UpdateStatus {
        val services = attachedServices()
        val request = UpdateRequest.validate(params, files.size)
        if (runtime.providers.isPersistent(Endpoints.APP_PACKAGE)) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "tekit 仍是系统常驻进程，请重启设备后再更新",
            )
        }
        val current = services.catalog.queryByPackage(Endpoints.APP_PACKAGE)
            ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue has no row for ${Endpoints.APP_PACKAGE}; write it first",
            )
        if (current.versionCode != request.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the catalogue row for ${Endpoints.APP_PACKAGE} has version code " +
                    "${current.versionCode}, installing ${request.versionCode}; write the " +
                    "matching row first",
            )
        }
        InstallWhitelist.add(services.settings, Endpoints.APP_PACKAGE)
        services.catalog.sendRefreshBroadcast(services.system)
        services.installer.installFromFds(
            files,
            InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode, request.size),
            request.timeoutMs,
        )
        val installed = services.packages.getPackageInfo(Endpoints.APP_PACKAGE)
        val actual = current.copy(
            versionCode = installed.longVersionCode.toInt(),
            versionName = installed.installedVersionName(),
        )
        if (actual != current) {
            services.catalog.upsert(actual)
        }
        // Hydration and teardown restore this cached row; it must describe the installed build.
        runtime.selfRow = actual
        val sourceDir = installed.applicationInfo?.sourceDir
        if (sourceDir.isNullOrBlank()) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "installed ${Endpoints.APP_PACKAGE} but PackageManager reports no source directory",
            )
        }
        runtime.scheduleRestartFrom(sourceDir)
        Log.i(
            TAG,
            "installed ${Endpoints.APP_PACKAGE} ${request.versionName} (${request.versionCode}); " +
                "restarting from $sourceDir",
        )
        return UpdateStatus(phase = UpdatePhase.INSTALLED, targetVersionCode = request.versionCode)
    }

    /** All services are captured once, so replacing the App mid-install cannot null them. */
    private fun attachedServices(): Services {
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val installer = runtime.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
        val packages = runtime.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        return Services(
            installer = installer,
            packages = packages,
            catalog = runtime.mdmCatalog,
            settings = runtime.settings,
            system = runtime.system,
        )
    }

    private fun PackageInfo.installedVersionName(): String =
        versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

    private class Services(
        val installer: Installer,
        val packages: Packages,
        val catalog: MdmCatalog,
        val settings: SettingsStore,
        val system: Context,
    )

    private companion object {
        const val TAG = "tekit-daemon-update"
    }
}

/**
 * The validated part of an `update.install` call. Everything is checked before the catalogue is
 * touched, so a malformed request never writes a row; the descriptor count is checked here because
 * the method takes exactly one APK.
 */
internal data class UpdateRequest(
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val timeoutMs: Long,
) {
    companion object {
        fun validate(params: UpdateInstallParams, fileCount: Int): UpdateRequest {
            if (params.packageName != Endpoints.APP_PACKAGE) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "update.install only replaces ${Endpoints.APP_PACKAGE}, " +
                        "got ${params.packageName}",
                )
            }
            if (params.versionCode < 1) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "version code ${params.versionCode} is not positive",
                )
            }
            if (!params.signature.isHex()) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "signature ${params.signature} is not a hex string",
                )
            }
            if (!params.md5.isHex()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "md5 ${params.md5} is not a hex string")
            }
            if (params.size < 0) {
                throw RpcException(ErrorCode.BAD_REQUEST, "install size ${params.size} is negative")
            }
            if (params.timeoutMs <= 0) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "install timeout ${params.timeoutMs} is not positive",
                )
            }
            if (fileCount != 1) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "update.install takes exactly one APK file, got $fileCount",
                )
            }
            return UpdateRequest(
                versionCode = params.versionCode,
                versionName = params.versionName,
                signature = params.signature,
                md5 = params.md5,
                size = params.size,
                timeoutMs = params.timeoutMs,
            )
        }

        private fun String.isHex(): Boolean =
            isNotEmpty() && all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}
