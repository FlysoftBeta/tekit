package app.tekit.daemon.update

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.install.InstallRow
import app.tekit.daemon.install.InstallWorkflow
import app.tekit.daemon.mdm.SelfRow
import app.tekit.daemon.system.InstallMetadata
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.installedVersionName
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.StagedUpdate
import app.tekit.protocol.UpdateCommitParams
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.UpdateToken
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * The daemon owns one short-lived Android install session. Main records the validated APK's
 * identity before authorizing commit, and owns recovery if replacing the APK kills Main.
 */
internal class UpdateHandlers(private val runtime: DaemonRuntime) {
    private val staging = Mutex()
    private val pending = AtomicReference<Pending?>()

    fun register(server: DaemonServer) {
        server.registerFile(Methods.UpdateInstall) { params, files -> install(params, files) }
        server.registerFile(Methods.UpdateStage) { params, files -> stage(params, files) }
        server.register {
            on(Methods.UpdateCommit) { commit(it) }
            on(Methods.UpdateCancel) { cancel(it) }
        }
    }

    private fun stage(params: UpdateToken, files: List<ParcelFileDescriptor>): StagedUpdate {
        if (params.token.isBlank()) throw RpcException(ErrorCode.BAD_REQUEST, "an update token is required")
        if (files.size != 1) throw RpcException(ErrorCode.BAD_REQUEST, "expected one update stream")
        if (!staging.tryLock()) throw RpcException(ErrorCode.UNAVAILABLE, "an update stream is already open")
        try {
            if (pending.get() != null) throw RpcException(ErrorCode.UNAVAILABLE, "an update is already staged")
            val owner = runtime.requireMainSession()
            val installer = runtime.installer ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is unavailable")
            val staged = installer.stageUpdate(files.single(), UpdateToken.MAX_APK_BYTES)
            try {
                val apk = StagedApk.inspect(runtime.system.packageManager, staged)
                apk.checkInstalled(packages())
                if (runtime.session !== owner) throw RpcException(ErrorCode.UNAVAILABLE, "the App session changed")
                val entry = Pending(params.token, owner, installer, staged, apk)
                pending.set(entry)
                runtime.scope.launch { delay(STAGED_TTL_MS) }.invokeOnCompletion { discard(entry) }
                Log.i(TAG, "verified staged ${apk.row.packageName} ${apk.row.versionName} (${apk.row.versionCode})")
                return StagedUpdate(apk.row.versionCode, apk.row.md5)
            } catch (failure: Throwable) {
                installer.abandon(staged, failure)
                throw failure
            }
        } finally {
            staging.unlock()
        }
    }

    private fun cancel(params: UpdateToken) {
        val entry = pending.get() ?: return
        if (entry.token == params.token && entry.owner === runtime.session) discard(entry)
    }

    private fun discard(entry: Pending) {
        if (pending.compareAndSet(entry, null)) entry.installer.abandon(entry.staged)
    }

    private fun commit(params: UpdateCommitParams): UpdateStatus {
        if (params.timeoutMs !in 1..MAX_COMMIT_TIMEOUT_MS) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid update commit timeout")
        }
        val entry = pending.get()
        if (entry == null || entry.token != params.token || entry.owner !== runtime.requireMainSession() ||
            !pending.compareAndSet(entry, null)
        ) {
            throw RpcException(ErrorCode.NOT_FOUND, "the staged update is unavailable")
        }
        var committing = false
        try {
            val workflow = InstallWorkflow(runtime)
            val packages = packages()
            entry.apk.checkInstalled(packages)
            val catalog = runtime.mdmCatalog
            val previous = catalog.queryByPackage(Endpoints.APP_PACKAGE)
                ?: throw RpcException(ErrorCode.NOT_FOUND, "the Tekit catalogue row is unavailable")
            val target = entry.apk.row.withPresentationFrom(previous)
            committing = true
            val installed = workflow.commitUpdate(
                entry.staged,
                InstallMetadata(target.packageName, target.versionCode, target.size),
                params.timeoutMs,
                writeRow = { catalog.upsert(target) },
                restoreRow = { reconcileFailedRow(packages, target) },
            )
            return finishInstall(installed, target)
        } finally {
            if (!committing) entry.installer.abandon(entry.staged)
        }
    }

    private fun reconcileFailedRow(packages: Packages, target: MdmRow) {
        try {
            val catalog = runtime.mdmCatalog
            val current = catalog.queryByPackage(Endpoints.APP_PACKAGE) ?: return
            if (current.versionCode != target.versionCode || current.md5 != target.md5) return
            val actual = SelfRow.fromInstalled(packages)?.withPresentationFrom(current)
                ?: throw IllegalStateException("could not read the installed APK")
            if (actual != current) catalog.upsert(actual)
            runtime.selfRow = actual
        } catch (failure: Exception) {
            Log.w(TAG, "could not reconcile the Tekit catalogue row", failure)
        }
    }

    private fun MdmRow.withPresentationFrom(row: MdmRow): MdmRow =
        copy(name = row.name, iconUrl = row.iconUrl, type = row.type)

    private fun packages(): Packages =
        runtime.packages ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is unavailable")

    private fun install(params: UpdateInstallParams, files: List<ParcelFileDescriptor>): UpdateStatus {
        val workflow = InstallWorkflow(runtime)
        val request = UpdateRequest.validate(params, files.size)
        val catalog = runtime.mdmCatalog
        val current = InstallRow.require(
            catalog.queryByPackage(Endpoints.APP_PACKAGE),
            Endpoints.APP_PACKAGE,
            request.versionCode,
        )
        val installed = workflow.install(
            files,
            InstallMetadata(Endpoints.APP_PACKAGE, request.versionCode, request.size),
            request.timeoutMs,
            restoreVisibility = false,
        )
        return finishInstall(installed, current)
    }

    private fun finishInstall(installed: PackageInfo, current: MdmRow): UpdateStatus {
        val actual = current.copy(
            versionCode = installed.longVersionCode.toInt(),
            versionName = installed.installedVersionName(),
        )
        if (actual != current) {
            runtime.mdmCatalog.upsert(actual)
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
            "installed ${Endpoints.APP_PACKAGE} ${actual.versionName} (${actual.versionCode}); " +
                "restarting from $sourceDir",
        )
        return UpdateStatus(phase = UpdatePhase.INSTALLED, targetVersionCode = current.versionCode)
    }

    private data class Pending(
        val token: String,
        val owner: AppSession,
        val installer: Installer,
        val staged: Installer.StagedInstall,
        val apk: StagedApk,
    )

    private companion object {
        const val TAG = "tekit-daemon-update"
        const val STAGED_TTL_MS = 60_000L
        const val MAX_COMMIT_TIMEOUT_MS = 600_000L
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
