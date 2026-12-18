package app.tekit.daemon.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.install.FrameworkInstall
import app.tekit.daemon.install.frameworkInstall
import app.tekit.daemon.install.installFromFds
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
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/**
 * `update.install`: updates the existing `app.tekit` placements from the APK the managed Primary
 * streams through one descriptor, then restarts tekit-daemon from the managed installed path. It
 * updates placements; it never creates the main Companion.
 *
 * The managed App is always installed or updated. The main Companion is updated only when it is
 * installed when the call starts:
 *
 * - main Companion installed: the target main-user self row is written, the main Companion is
 *   installed first from the request stream through the framework install primitive (which ensures
 *   the install whitelist) with the main-user installer service supplied by the Primary session,
 *   its installed build is read back and the row is rewritten to the reported version, the MDM
 *   catalogue refresh is sent, then the managed App is installed from the main Companion's
 *   installed source directory through the same primitive;
 * - main Companion absent: the managed App is installed directly from the request stream through
 *   the framework install primitive (which ensures the install whitelist) and the MDM catalogue
 *   refresh is sent; no main-user self row is written and no main Companion is created or
 *   recovered.
 *
 * Both branches install the managed App with the request md5, size and target version and restart
 * the daemon from its managed installed path. The request must not downgrade either installed
 * placement: the target version is at least the installed managed App version and, when present,
 * the installed main Companion version, so a retry after a partial update cannot downgrade the
 * placement that already reached a higher version.
 *
 * When the main install fails in the main-installed branch, the attached main Companion's self row
 * is restored while that main Companion session is still attached; otherwise the target row stays
 * and the failure is recorded. The managed App has no MDM row. When the managed install fails, the
 * installed main version is recorded in the main-installed branch; in the main-absent branch only
 * the managed readback and session state are recorded. A managed readback that shows the target
 * build schedules the restart from its installed path in both branches.
 *
 * A persistent App process is refused before anything is written: it would survive the install and
 * the system would restart it from the replaced APK. tekit is kept out of the persistent list, so a
 * device restart makes it an ordinary process.
 *
 * The handler keeps no update state: the App owns `update.phase` and settles a lost reply from the
 * managed installed version. The restart is scheduled to run after the reply frame has been sent,
 * so it never blocks it. The handler never closes the request descriptor; [DaemonServer] owns it.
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
        val managedInstalled = installedApp(services.packages)
        val mainInstalled = installedMainOrNull(services.mainPackages)
        val targetRow = mainInstalled?.let {
            UpdateRow.target(
                request,
                SelfRegistration.borrowDisplayIdentity(services.catalog),
            )
        }
        val steps = HandlerSteps(services, request, files.single())
        return UpdateFlow(
            request = request,
            targetRow = targetRow,
            managedInstalledAtStart = managedInstalled,
            mainInstalledAtStart = mainInstalled,
            mainSessionAttachedAtStart = services.mainApp != null,
            steps = steps,
        ).run()
    }

    /** All services are captured once, so replacing either App mid-install cannot null them. */
    private fun attachedServices(): Services {
        val session = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val installer = runtime.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
        val packages = runtime.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        val mainInstaller = runtime.mainScope.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the main installer is not available")
        val mainPackages = runtime.mainScope.packages
            ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the main package service is not available",
            )
        return Services(
            session = session,
            installer = installer,
            packages = packages,
            mainInstaller = mainInstaller,
            mainPackages = mainPackages,
            catalog = runtime.mdmCatalog,
            mainSettings = runtime.mainScope.settings,
            system = runtime.system,
            mainApp = runtime.companionSession,
        )
    }

    private inner class HandlerSteps(
        private val services: Services,
        private val request: UpdateRequest,
        private val requestStream: ParcelFileDescriptor,
    ) : UpdateInstallSteps {
        private val framework: FrameworkInstall = frameworkInstall(services.mainSettings)

        override fun upsertMainRow(row: MdmRow) {
            services.catalog.upsert(row)
        }

        override fun refreshMainMdm() {
            services.catalog.sendRefreshBroadcast(services.system)
        }

        override fun installMainFromStream() {
            framework.installFromFds(
                installer = services.mainInstaller,
                fds = listOf(requestStream),
                expected = listOf(ExpectedFile(request.size, request.md5)),
                metadata = InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode),
                timeoutMs = request.timeoutMs,
            )
        }

        override fun readMainInstalled(): InstalledUpdateApp = installedApp(services.mainPackages)

        override fun restoreMainRow(): Boolean {
            val mainApp = services.mainApp ?: return false
            if (runtime.companionSession !== mainApp) {
                return false
            }
            return try {
                SelfRegistration.assert(mainApp, services.catalog)
                Log.i(
                    TAG,
                    "restored the main Companion self row of ${mainApp.versionName} " +
                        "(${mainApp.versionCode}) after the failed update",
                )
                true
            } catch (failure: Exception) {
                val message =
                    "update.install failed and the main Companion self row was not restored: " +
                        failure.describe()
                runtime.recordError(message)
                Log.w(TAG, message)
                false
            }
        }

        override fun installManagedFromMain(mainSourceDir: String) {
            val fd = openBaseApk(mainSourceDir)
            try {
                framework.installFromFds(
                    installer = services.installer,
                    fds = listOf(fd),
                    expected = listOf(ExpectedFile(request.size, request.md5)),
                    metadata = InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode),
                    timeoutMs = request.timeoutMs,
                )
            } finally {
                closeQuietly(fd)
            }
        }

        override fun installManagedFromStream() {
            framework.installFromFds(
                installer = services.installer,
                fds = listOf(requestStream),
                expected = listOf(ExpectedFile(request.size, request.md5)),
                metadata = InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode),
                timeoutMs = request.timeoutMs,
            )
        }

        override fun readManagedInstalled(): InstalledUpdateApp = installedApp(services.packages)

        override fun managedSessionStillAttached(): Boolean = runtime.session === services.session

        override fun scheduleRestartFrom(sourceDir: String) {
            runtime.scheduleRestartFrom(sourceDir)
            Log.i(
                TAG,
                "installed ${Endpoints.APP_PACKAGE} ${request.versionName} (${request.versionCode}) " +
                    "in the updated placements; restarting from $sourceDir",
            )
        }

        override fun recordError(message: String) {
            runtime.recordError(message)
            Log.w(TAG, message)
        }
    }

    /** The installed main Companion, or null when the main-user package is not installed. */
    private fun installedMainOrNull(packages: Packages): InstalledUpdateApp? = try {
        installedApp(packages)
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) {
            null
        } else {
            throw failure
        }
    }

    private fun installedApp(packages: Packages): InstalledUpdateApp {
        val info = packages.getPackageInfo(Endpoints.APP_PACKAGE, SIGNING_FLAGS)
        val sourceDir = info.applicationInfo?.sourceDir
        if (sourceDir.isNullOrBlank()) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "installed ${Endpoints.APP_PACKAGE} but PackageManager reports no source directory",
            )
        }
        return InstalledUpdateApp(
            versionCode = info.longVersionCode.toInt(),
            versionName = info.installedVersionName(),
            signature = signerMd5(info)
                ?: throw RpcException(
                    ErrorCode.INTERNAL,
                    "installed ${Endpoints.APP_PACKAGE} has no signing certificate",
                ),
            sourceDir = sourceDir,
        )
    }

    private fun openBaseApk(sourceDir: String): ParcelFileDescriptor {
        if (sourceDir.isBlank()) {
            throw RpcException(ErrorCode.INTERNAL, "the main Companion APK path is blank")
        }
        return try {
            ParcelFileDescriptor.open(File(sourceDir), ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not open the main Companion APK at $sourceDir: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "not allowed to read the main Companion APK at $sourceDir: ${failure.describe()}",
                failure,
            )
        }
    }

    private fun closeQuietly(fd: ParcelFileDescriptor) {
        try {
            fd.close()
        } catch (_: IOException) {
            // The descriptor was read only; there is no other local resource to release.
        }
    }

    /** The signer fingerprint the main or managed package read reports; null when unreadable. */
    @Suppress("DEPRECATION")
    private fun signerMd5(info: PackageInfo): String? {
        val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: info.signatures?.firstOrNull()
            ?: return null
        return try {
            MessageDigest.getInstance("MD5")
                .digest(signer.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } catch (_: NoSuchAlgorithmException) {
            null
        }
    }

    private fun PackageInfo.installedVersionName(): String =
        versionName?.takeIf { it.isNotBlank() } ?: longVersionCode.toString()

    private class Services(
        val session: AppSession,
        val installer: Installer,
        val packages: Packages,
        val mainInstaller: Installer,
        val mainPackages: Packages,
        val catalog: MdmCatalog,
        val mainSettings: SettingsStore,
        val system: android.content.Context,
        val mainApp: AppSession?,
    )

    private companion object {
        const val TAG = "tekit-daemon-update"

        /** The query flags that fill both pre-Android-9 and current signing fields. */
        @Suppress("DEPRECATION")
        const val SIGNING_FLAGS =
            PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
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
