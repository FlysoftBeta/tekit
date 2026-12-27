package app.tekit.update

import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.UpdateStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface SelfUpdateOperation {
    data object Idle : SelfUpdateOperation
    data object Running : SelfUpdateOperation
    /** The next volume to select. Volume 2 has suffix `.01`. */
    class WaitingForVolume(val number: Int, val directory: File?) : SelfUpdateOperation
    class Finished(val result: Result<UpdateStatus>) : SelfUpdateOperation

    val isRunning: Boolean get() = this is Running || this is WaitingForVolume
}

/** Owns the decoder and its pending volume request independently of the console. */
internal class SelfUpdateOperations(
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow<SelfUpdateOperation>(SelfUpdateOperation.Idle)
    val state = mutableState.asStateFlow()
    private var volumeAnswer: CompletableDeferred<File?>? = null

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
                Result.success(withContext(Dispatchers.IO) {
                    runtime.updateSelf(file) { number ->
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
        }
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
