package app.tekit.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import app.tekit.DaemonRegistry
import app.tekit.ProductRuntime
import app.tekit.bridge.IDaemonService
import app.tekit.install.InstalledApkDigests
import app.tekit.install.installRpcTimeout
import app.tekit.install.installedApkInfo
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.StagedUpdate
import app.tekit.protocol.UpdateCommitParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.UpdateToken
import app.tekit.protocol.describe
import app.tekit.state.UpdateState
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

/**
 * The state a persisted update settles into.
 *
 * The installed version and, for a same-version replacement, the APK digest settle a lost reply.
 * An `INSTALLING`
 * record stays open for [SETTLE_GRACE_MS] because a live daemon may still be installing it (the
 * daemon's own install timeout is [SelfUpdate.DEFAULT_TIMEOUT_MS]); only after that deadline is it
 * recorded as failed. A success that lands later still turns a premature `FAILED` back into
 * `COMPLETE`, so the record never claims a permanently failed update that actually installed.
 */
internal object UpdateRecovery {
    /** The daemon's install timeout plus a reply grace period. */
    const val SETTLE_GRACE_MS: Long = SelfUpdate.DEFAULT_TIMEOUT_MS + 60_000L

    /** Time until the next check for a dated, unfinished install. */
    fun settleDelay(current: UpdateState, now: Long): Long? {
        if (current.phase != UpdatePhase.INSTALLING || current.startedAt <= 0L) return null
        return (SETTLE_GRACE_MS - (now - current.startedAt)).takeIf { it > 0L }
    }

    fun settle(
        current: UpdateState,
        installedVersionCode: Int,
        now: Long,
        installedMd5: () -> String? = { null },
    ): UpdateState? =
        when (current.phase) {
            UpdatePhase.INSTALLING -> when {
                matchesTarget(current, installedVersionCode, installedMd5) ->
                    current.copy(phase = UpdatePhase.COMPLETE, detail = null)
                current.startedAt > 0 && now - current.startedAt >= SETTLE_GRACE_MS ->
                    current.copy(
                        phase = UpdatePhase.FAILED,
                        detail =
                            "更新超时：已安装版本 $installedVersionCode，" +
                                "未确认安装目标 APK（版本 ${current.targetVersionCode}）",
                    )
                else -> null
            }
            UpdatePhase.INSTALLED -> current.copy(phase = UpdatePhase.COMPLETE)
            // The daemon may have finished the install after the deadline; never keep a stale failure.
            UpdatePhase.FAILED -> current.takeIf { matchesTarget(it, installedVersionCode, installedMd5) }
                ?.copy(phase = UpdatePhase.COMPLETE, detail = null)
            UpdatePhase.IDLE, UpdatePhase.COMPLETE -> null
        }

    private fun matchesTarget(current: UpdateState, installedVersion: Int, installedMd5: () -> String?): Boolean =
        current.targetVersionCode > 0 && (
            installedVersion > current.targetVersionCode ||
                installedVersion == current.targetVersionCode &&
                (current.targetMd5.isBlank() || current.targetMd5.equals(installedMd5(), ignoreCase = true))
            )
}

/** Streams the release APK and journals its verified identity before the daemon commits it. */
object SelfUpdate {
    const val DEFAULT_TIMEOUT_MS = 600_000L

    private const val TAG = "SelfUpdate"
    private const val STAGE_TIMEOUT_MS = 30 * 60_000L

    /** The installed version code, or 0 if PackageManager cannot read it. */
    fun installedVersionCode(context: Context): Int =
        installedPackageInfo(context, Endpoints.APP_PACKAGE)?.let(::versionCodeOf) ?: 0

    internal fun installedApkMd5(context: Context): String? {
        val info = installedPackageInfo(context, Endpoints.APP_PACKAGE) ?: return null
        val sourceDir = info.applicationInfo?.sourceDir ?: return null
        return try {
            InstalledApkDigests.read(context, info, File(sourceDir)).md5
        } catch (_: IOException) {
            null
        }
    }

    suspend fun installPackage(
        context: Context,
        runtime: ProductRuntime,
        packageFile: File,
        nextVolume: suspend (number: Int) -> File,
    ): UpdateStatus {
        val daemon = DaemonRegistry.daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        val token = UpdateToken(UUID.randomUUID().toString())
        var cancelStage = true
        try {
            val staged = stage(runtime, daemon, token, packageFile, nextVolume)
            return runtime.withPackageMutation {
                runtime.persistState { state ->
                    state.copy(
                        update = UpdateState(
                            phase = UpdatePhase.INSTALLING,
                            targetVersionCode = staged.versionCode,
                            targetMd5 = staged.md5,
                            startedAt = System.currentTimeMillis(),
                        ),
                    )
                }
                cancelStage = false
                val status = try {
                    runtime.daemonClient.call(
                        Methods.UpdateCommit,
                        UpdateCommitParams(token.token, DEFAULT_TIMEOUT_MS),
                        installRpcTimeout(DEFAULT_TIMEOUT_MS),
                        expectedDaemon = daemon,
                    )
                } catch (failure: RpcException) {
                    if (!failure.code.mayHaveExecuted) {
                        cancelStage = true
                        markFailed(runtime, failure.describe())
                    }
                    throw failure
                }
                persistInstalled(runtime)
                InstalledApkDigests.refresh(context, Endpoints.APP_PACKAGE)
                status
            }
        } finally {
            if (cancelStage) withContext(NonCancellable) {
                runCatching {
                    runtime.daemonClient.call(Methods.UpdateCancel, token, 2_000L, expectedDaemon = daemon)
                }
            }
        }
    }

    private suspend fun stage(
        runtime: ProductRuntime,
        daemon: IDaemonService,
        token: UpdateToken,
        packageFile: File,
        nextVolume: suspend (Int) -> File,
    ): StagedUpdate = supervisorScope {
        val (read, write) = ParcelFileDescriptor.createReliablePipe()
        val producer = async(Dispatchers.IO) {
            val job = coroutineContext[Job] ?: error("Update streaming requires a coroutine job")
            val output = ParcelFileDescriptor.AutoCloseOutputStream(write)
            try {
                UpdatePackage.streamApk(packageFile, output, { number ->
                    runBlocking(job) { nextVolume(number) }
                })
                output.close()
                null
            } catch (failure: Exception) {
                runCatching { write.closeWithError(failure.describe().take(200)) }
                failure
            } finally {
                runCatching { output.close() }
            }
        }
        try {
            val staged = runtime.daemonClient.callWithFile(
                Methods.UpdateStage, token, read, STAGE_TIMEOUT_MS, expectedDaemon = daemon,
            )
            producer.await()?.let { throw it }
            staged
        } catch (failure: RpcException) {
            if (producer.isCompleted) {
                val local = producer.await()
                if (local != null && (local.cause as? ErrnoException)?.errno != OsConstants.EPIPE) throw local
            }
            if (failure.code == ErrorCode.UNKNOWN_METHOD) {
                throw RpcException(ErrorCode.UNAVAILABLE, "当前 daemon 不支持流式更新，请重启 daemon 后重试", failure)
            }
            if (failure.code.mayHaveExecuted) throw IOException(failure.describe(), failure)
            throw failure
        } finally {
            producer.cancel()
            runCatching { read.close() }
            runCatching { write.closeWithError("update stream cancelled") }
        }
    }

    private fun persistInstalled(runtime: ProductRuntime) {
        try {
            runtime.persistState { state ->
                state.copy(
                    update = state.update.copy(phase = UpdatePhase.INSTALLED, detail = null),
                )
            }
        } catch (failure: RuntimeException) {
            // The daemon already reported success; the open INSTALLING record settles by version.
            Log.w(TAG, "could not persist the installed update state: ${failure.describe()}")
        }
    }

    private fun markFailed(runtime: ProductRuntime, detail: String) {
        try {
            runtime.persistState { state ->
                state.copy(
                    update = state.update.copy(phase = UpdatePhase.FAILED, detail = detail),
                )
            }
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not persist the failed update state: ${failure.describe()}", failure)
        }
    }

    private fun versionCodeOf(info: PackageInfo): Int =
        info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun installedPackageInfo(context: Context, packageName: String): PackageInfo? = try {
        installedApkInfo(context, packageName)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
