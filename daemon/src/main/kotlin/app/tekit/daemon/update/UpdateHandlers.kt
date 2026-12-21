package app.tekit.daemon.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.DaemonVersion
import app.tekit.daemon.install.frameworkInstall
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdateInstallReceipt
import java.security.MessageDigest

/** Replaces the installed Primary from a single APK descriptor owned by [DaemonServer]. */
internal class UpdateHandlers(private val runtime: DaemonRuntime) {
    fun register(server: DaemonServer) {
        server.registerFile(Methods.UpdateInstall) { params, files -> install(params, files) }
    }

    private fun install(
        params: UpdateInstallParams,
        files: List<ParcelFileDescriptor>,
    ): UpdateInstallReceipt {
        val binding = runtime.requirePrimaryBinding()
        val request = UpdateRequest.validate(params, files.size)
        if (runtime.providers.isPersistent(Endpoints.APP_PACKAGE, binding.session.userId)) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "tekit 仍是系统常驻进程，请重启设备后再更新",
            )
        }

        val steps = object : UpdateInstallSteps {
            private var installStarted = false

            override fun installManagedFromStream() {
                runtime.requireCurrentPrimary(binding)
                val expected = listOf(ExpectedFile(request.size, request.md5))
                val metadata = InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode)
                frameworkInstall(runtime.mainScope.settings).install(
                    metadata = metadata,
                    expected = expected,
                    fileCount = files.size,
                    timeoutMs = request.timeoutMs,
                ) {
                    runtime.requireCurrentPrimary(binding)
                    installStarted = true
                    binding.installer.installFromFds(files, expected, metadata, request.timeoutMs)
                }
            }

            override fun readManagedInstalled(): InstalledUpdateApp {
                // A dispatched install can detach Primary. Its confirmation uses the captured service.
                if (!installStarted) runtime.requireCurrentPrimary(binding)
                return installedApp(binding.packages)
            }

            override fun managedSessionStillAttached(): Boolean = runtime.primaryBinding === binding

            override fun scheduleRestartFrom(sourceDir: String) {
                runtime.scheduleRestartFrom(sourceDir)
                Log.i(TAG, "confirmed the updated Primary APK and scheduled restart from $sourceDir")
            }

            override fun recordError(message: String) {
                runtime.recordError(message)
                Log.w(TAG, message)
            }
        }
        return UpdateFlow(request, steps).run()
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
            versionCode = info.longVersionCode,
            versionName = info.versionName,
            signature = signerMd5(info)
                ?: throw RpcException(
                    ErrorCode.INTERNAL,
                    "installed ${Endpoints.APP_PACKAGE} has no single current signing certificate",
                ),
            sourceDir = sourceDir,
        )
    }

    @Suppress("DEPRECATION")
    private fun signerMd5(info: PackageInfo): String? {
        val signer = (info.signingInfo?.apkContentsSigners ?: info.signatures)?.singleOrNull()
            ?: return null
        return MessageDigest.getInstance("MD5").digest(signer.toByteArray()).lowercaseHex()
    }

    private companion object {
        const val TAG = "tekit-daemon-update"

        @Suppress("DEPRECATION")
        const val SIGNING_FLAGS =
            PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
    }
}

/** The validated parameters of a single-APK Primary update. */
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
            if (params.versionCode != DaemonVersion.code || params.versionName != DaemonVersion.name) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "update.install requires Android version ${DaemonVersion.name} (${DaemonVersion.code})",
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
