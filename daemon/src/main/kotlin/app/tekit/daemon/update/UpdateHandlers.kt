package app.tekit.daemon.update

import android.content.Context
import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.SelfRegistration
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe

/**
 * `update.install`: replaces `app.tekit` with the APK the App streams through one descriptor and then
 * restarts tekit-daemon from the installed path.
 *
 * The method is main-scoped (Phase 3B): a daemon targeting a managed profile refuses it, because
 * replacing both the main and the Managed App instances is not implemented. The target is the
 * Primary session's main user, and the OEM row rules are the same as for any main-installed
 * package: mdmservice removes a package whose `APP_INFO` row no longer matches the installed
 * version, so the row of the *target* APK is written before the install session starts. If the
 * install fails while the old App is still attached, the old row is re-asserted from the current
 * session metadata; if the App is already gone (the install may have committed), the target row is
 * left in place and the failure is reported.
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
        runtime.requireMainTarget(
            Methods.UpdateInstall.name,
            "updating both the main and the Managed App instances is not implemented",
        )
        val services = attachedServices()
        val request = UpdateRequest.validate(params, files.size)
        if (runtime.providers.isPersistent(Endpoints.APP_PACKAGE)) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "tekit 仍是系统常驻进程，请重启设备后再更新",
            )
        }
        val target = if (services.useMdm) {
            UpdateRow.target(
                request,
                services.catalog.borrowDisplayIdentity(Endpoints.APP_PACKAGE),
            ).also { row ->
                services.catalog.upsert(row)
                services.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
                services.catalog.sendRefreshBroadcast(services.system)
            }
        } else {
            services.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
            null
        }
        try {
            services.installer.installFromFds(
                files,
                listOf(ExpectedFile(request.size, request.md5)),
                InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode),
                request.timeoutMs,
            )
        } catch (failure: RpcException) {
            if (services.useMdm) {
                rollback(services, failure)
            }
            throw failure
        }
        val installed = services.packages.getPackageInfo(Endpoints.APP_PACKAGE)
        if (target != null) {
            services.catalog.upsert(
                UpdateRow.rewrite(
                    target,
                    installed.longVersionCode.toInt(),
                    installed.installedVersionName(),
                ),
            )
        }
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

    /**
     * Re-asserts the old self row after a failed install, but only while the old App is still the
     * attached session: a replaced App has its own metadata and the install may have committed.
     * A failure here leaves the target row, so it is reported without hiding the install failure.
     */
    private fun rollback(services: Services, failure: RpcException) {
        val old = runtime.session
        if (old != null && old === services.session) {
            try {
                SelfRegistration.assert(old, services.catalog)
                Log.i(
                    TAG,
                    "restored the self row of ${old.versionName} (${old.versionCode}) " +
                        "after the failed update",
                )
            } catch (restore: Exception) {
                runtime.recordError(
                    "update.install failed and the self row was not restored: ${restore.describe()}",
                )
            }
            return
        }
        runtime.recordError(
            "update.install failed after the target self row was written and the App session " +
                "has changed or ended; the target row stays: ${failure.describe()}",
        )
    }

    /** All services are captured once, so replacing the App mid-install cannot null them. */
    private fun attachedServices(): Services {
        val session = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val installer = runtime.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
        val packages = runtime.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        return Services(
            session = session,
            installer = installer,
            packages = packages,
            catalog = runtime.mdmCatalog,
            settings = runtime.settings,
            system = runtime.system,
            useMdm = session.userId == Endpoints.USER_ID,
        )
    }

    private fun PackageInfo.installedVersionName(): String =
        versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

    private class Services(
        val session: AppSession,
        val installer: Installer,
        val packages: Packages,
        val catalog: MdmCatalog,
        val settings: SettingsStore,
        val system: Context,
        val useMdm: Boolean,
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
            if (!MD5.matches(params.md5)) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "md5 ${params.md5} is not 32 lowercase hex characters",
                )
            }
            if (params.size <= 0) {
                throw RpcException(ErrorCode.BAD_REQUEST, "install size ${params.size} is not positive")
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

        private val MD5 = Regex("[0-9a-f]{32}")

        private fun String.isHex(): Boolean =
            isNotEmpty() && all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
}

/**
 * tekit's own catalogue row around an update: [target] is the row of the APK about to be installed,
 * [rewrite] follows the version PackageManager actually reports. The signature, md5, size and
 * borrowed display identity stay those of the target APK.
 */
internal object UpdateRow {
    fun target(request: UpdateRequest, borrowed: Pair<String, Int>?): MdmRow =
        SelfRegistration.row(
            SelfRegistration.SelfMetadata(
                versionCode = request.versionCode,
                versionName = request.versionName,
                signature = request.signature,
                md5 = request.md5,
                size = request.size,
            ),
            borrowed,
        )

    fun rewrite(
        target: MdmRow,
        installedVersionCode: Int,
        installedVersionName: String,
    ): MdmRow = target.copy(
        versionCode = installedVersionCode,
        versionName = installedVersionName,
    )
}
