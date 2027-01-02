package app.tekit.update

import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.install.PackageOperations
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface SelfUpdateOperation {
    data object Idle : SelfUpdateOperation
    data object Running : SelfUpdateOperation
    /** The next volume to select. Volume 2 has suffix `.01`. */
    class WaitingForVolume(val number: Int, val directory: File?) : SelfUpdateOperation
    class Finished(val result: Result<UpdateStatus>) : SelfUpdateOperation

    val isRunning: Boolean get() = this is Running || this is WaitingForVolume
}

/** Owns the self-update request, volume selection and settlement across console lifetimes. */
internal class SelfUpdateOperations(
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow<SelfUpdateOperation>(SelfUpdateOperation.Idle)
    val state = mutableState.asStateFlow()
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()
    private var volumeAnswer: CompletableDeferred<File?>? = null
    private val recoveryWake = Channel<Unit>(Channel.CONFLATED)
    private val cacheCleanup = scope.launch(Dispatchers.IO) {
        UpdatePackage.clearAbandonedApks(UpdatePackage.cacheDirectory(runtime.appContext))
    }

    init {
        scope.launch(Dispatchers.IO) {
            for (ignored in recoveryWake) {
                var remaining = settle()
                while (remaining != null) {
                    withTimeoutOrNull(remaining) { recoveryWake.receive() }
                    remaining = settle()
                }
            }
        }
    }

    /** Rechecks settlement after startup, attachment or a change in suspension state. */
    fun recover() {
        recoveryWake.trySend(Unit)
    }

    fun start(file: File) {
        if (runtime.consoleOperationBusy) return
        if (!runtime.daemonConnected) {
            runtime.showOperationMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        mutableState.value = SelfUpdateOperation.Running
        scope.launch {
            var directory = file.parentFile
            val result = try {
                cacheCleanup.join()
                Result.success(withContext(Dispatchers.IO) {
                    install(file) { number ->
                        awaitVolume(number, directory).also { directory = it.parentFile }
                    }
                })
            } catch (failure: CancellationException) {
                mutableState.value = SelfUpdateOperation.Idle
                throw failure
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            mutableState.value = SelfUpdateOperation.Finished(result)
            if (runtime.state.update.phase == UpdatePhase.INSTALLING) recover()
        }
    }

    private suspend fun install(file: File, nextVolume: suspend (Int) -> File): UpdateStatus {
        runtime.requireDaemon()
        mutableMessage.value = "正在安装更新…"
        return try {
            SelfUpdate.installPackage(runtime.appContext, runtime, file, nextVolume).also {
                mutableMessage.value = statusMessage(it)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            val prefix = if (failure.code.mayHaveExecuted) "更新结果未知" else "更新失败"
            mutableMessage.value = "$prefix：${failure.describe()}"
            throw failure
        } catch (failure: Exception) {
            mutableMessage.value = "更新失败：${failure.describe()}"
            throw failure
        }
    }

    /** Reads and settles the same record while holding the lock used by install and suspension. */
    private suspend fun settle(): Long? = PackageOperations.withLock {
        if (!runtime.configLoaded || runtime.state.notHydrated) return@withLock null
        val current = runtime.state.update
        if (current.phase == UpdatePhase.IDLE || current.phase == UpdatePhase.COMPLETE) return@withLock null
        val now = System.currentTimeMillis()
        val settled = try {
            UpdateRecovery.settle(current, SelfUpdate.installedVersionCode(runtime.appContext), now) {
                SelfUpdate.installedApkMd5(runtime.appContext)
            }
        } catch (failure: RuntimeException) {
            runtime.reportError("读取更新状态失败：${failure.describe()}")
            return@withLock null
        }
        if (settled == null) return@withLock UpdateRecovery.settleDelay(current, now)
        try {
            runtime.persistState { it.copy(update = settled) }
        } catch (failure: RuntimeException) {
            runtime.reportError("保存更新状态失败：${failure.describe()}")
            return@withLock null
        }
        mutableMessage.value = when (settled.phase) {
            UpdatePhase.COMPLETE -> "更新已完成（版本 ${settled.targetVersionCode}）"
            UpdatePhase.FAILED -> "更新失败：${settled.detail ?: "更新未生效"}"
            else -> mutableMessage.value
        }
        null
    }

    private fun statusMessage(status: UpdateStatus): String {
        val phase = when (status.phase) {
            UpdatePhase.IDLE -> "更新空闲"
            UpdatePhase.INSTALLING -> "正在安装更新（目标版本 ${status.targetVersionCode}）"
            UpdatePhase.INSTALLED -> "已安装更新（目标版本 ${status.targetVersionCode}），等待 daemon 重启"
            UpdatePhase.COMPLETE -> "更新已完成（版本 ${status.targetVersionCode}）"
            UpdatePhase.FAILED -> "更新失败（目标版本 ${status.targetVersionCode}）"
        }
        val detail = status.detail?.takeIf { it.isNotBlank() }
        return if (detail == null) phase else "$phase：$detail"
    }

    fun answer(request: SelfUpdateOperation.WaitingForVolume, file: File?) {
        if (state.value === request) volumeAnswer?.complete(file)
    }

    fun acknowledge(finished: SelfUpdateOperation.Finished) {
        if (state.value === finished) mutableState.value = SelfUpdateOperation.Idle
    }

    private suspend fun awaitVolume(number: Int, directory: File?): File =
        withContext(Dispatchers.Main.immediate) {
            val answer = CompletableDeferred<File?>()
            volumeAnswer = answer
            mutableState.value = SelfUpdateOperation.WaitingForVolume(number, directory)
            try {
                answer.await() ?: throw IOException(runtime.appContext.getString(R.string.msg_update_volume_cancelled, number))
            } finally {
                volumeAnswer = null
                mutableState.value = SelfUpdateOperation.Running
            }
        }
}
