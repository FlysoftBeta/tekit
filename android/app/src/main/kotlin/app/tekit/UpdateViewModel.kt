package app.tekit

import android.app.Application
import android.util.Base64
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateBeginParams
import app.tekit.protocol.UpdateFileChunk
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.UploadLimits
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

internal data class UpdateUiState(
    val running: Boolean = false,
    val status: UpdateStatus? = null,
    val error: RpcError? = null,
    val volumeRequest: VolumeRequest? = null,
)

/** Unpacking waits for the user to pick volume [number]; [directory] holds the previous volume. */
internal data class VolumeRequest(val number: Int, val directory: File)

/**
 * App-driven self update: unpack the selected `tar.zst`, verify `version.json`, stream the four
 * files to teksystemd in chunks, commit, then poll the daemon's update status.
 */
internal class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = mutableState.asStateFlow()

    @Volatile
    private var pendingVolume: CompletableDeferred<File?>? = null

    fun install(file: File) {
        if (mutableState.value.running) return
        mutableState.value = UpdateUiState(running = true)
        viewModelScope.launch {
            try {
                val extracted = withContext(Dispatchers.IO) {
                    var previous = file
                    UpdatePackage.extract(app, file) { number ->
                        awaitVolume(VolumeRequest(number, previous.parentFile ?: previous)).also { previous = it }
                    }
                }
                try {
                    val begin = SystemdConnection.call(
                        Methods.SystemdUpdateBegin,
                        UpdateBeginParams(extracted.versionCode, extracted.versionName),
                    )
                    mutableState.update { it.copy(status = begin) }
                    upload(extracted)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { extracted.directory.deleteRecursively() }
                }
                val commit = SystemdConnection.call(Methods.SystemdUpdateCommit, Unit)
                mutableState.update { it.copy(status = commit) }
                pollStatus()
            } catch (failure: RpcException) {
                mutableState.update { it.copy(running = false, error = failure.toError()) }
            } catch (failure: IOException) {
                mutableState.update {
                    it.copy(
                        running = false,
                        error = RpcException(
                            ErrorCode.IO_ERROR,
                            failure.describe(),
                            failure,
                        ).toError(),
                    )
                }
            }
        }
    }

    /** Answers the open [UpdateUiState.volumeRequest]; null cancels the update. */
    fun provideVolume(file: File?) {
        pendingVolume?.complete(file)
    }

    override fun onCleared() {
        pendingVolume?.complete(null)
    }

    /** Runs on the unpacking thread, which blocks until the user answers the request. */
    private fun awaitVolume(request: VolumeRequest): File {
        val answer = CompletableDeferred<File?>()
        pendingVolume = answer
        mutableState.update { it.copy(volumeRequest = request) }
        val file = try {
            runBlocking { answer.await() }
        } finally {
            pendingVolume = null
            mutableState.update { it.copy(volumeRequest = null) }
        }
        return file ?: throw RpcException(
            ErrorCode.BAD_REQUEST,
            app.getString(R.string.update_volume_cancelled, request.number),
        )
    }

    private suspend fun upload(extracted: ExtractedUpdate) {
        for ((name, file) in UpdatePackage.files(extracted.directory)) {
            val total = file.length()
            var offset = 0L
            file.inputStream().use { input ->
                val buffer = ByteArray(UploadLimits.MAX_CHUNK_BYTES)
                while (offset < total) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    val bytes = if (read == buffer.size) buffer else buffer.copyOf(read)
                    val chunk = UpdateFileChunk(
                        name = name,
                        offset = offset,
                        totalSize = total,
                        base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                    )
                    SystemdConnection.call(Methods.SystemdUpdateWrite, chunk)
                    offset += read
                }
            }
            if (offset != total) {
                throw RpcException(ErrorCode.IO_ERROR, "读取更新文件 $name 失败")
            }
        }
    }

    private suspend fun pollStatus() {
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        while (true) {
            val status = try {
                SystemdConnection.call(Methods.SystemdUpdateStatus, Unit)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.DISCONNECTED &&
                    failure.code != ErrorCode.UNAVAILABLE &&
                    failure.code != ErrorCode.TIMEOUT
                ) {
                    throw failure
                }
                // The daemon restarts itself during the switch; reconnect and keep polling.
                if (System.currentTimeMillis() > deadline) {
                    throw RpcException(ErrorCode.TIMEOUT, app.getString(R.string.update_status_unavailable))
                }
                delay(POLL_INTERVAL_MS)
                continue
            }
            mutableState.update { it.copy(status = status) }
            when (status.phase) {
                UpdatePhase.COMPLETE -> {
                    mutableState.update { it.copy(running = false) }
                    return
                }
                UpdatePhase.FAILED, UpdatePhase.ROLLED_BACK -> {
                    mutableState.update {
                        it.copy(
                            running = false,
                            error = RpcException(
                                ErrorCode.INTERNAL,
                                app.getString(R.string.update_failed_detail, status.detail.orEmpty()),
                            ).toError(),
                        )
                    }
                    return
                }
                UpdatePhase.IDLE -> {
                    mutableState.update {
                        it.copy(
                            running = false,
                            error = RpcException(ErrorCode.INTERNAL, app.getString(R.string.update_failed_detail, "")).toError(),
                        )
                    }
                    return
                }
                else -> Unit
            }
            if (System.currentTimeMillis() > deadline) {
                throw RpcException(ErrorCode.TIMEOUT, app.getString(R.string.update_status_unavailable))
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_000L
        const val POLL_TIMEOUT_MS = 15 * 60_000L
    }
}

@StringRes
internal fun UpdatePhase.labelRes(): Int = when (this) {
    UpdatePhase.IDLE -> R.string.update_phase_idle
    UpdatePhase.PREPARING -> R.string.update_phase_preparing
    UpdatePhase.SWITCHING -> R.string.update_phase_switching
    UpdatePhase.RESTARTING -> R.string.update_phase_restarting
    UpdatePhase.INSTALLING_APP -> R.string.update_phase_installing_app
    UpdatePhase.COMPLETE -> R.string.update_phase_complete
    UpdatePhase.FAILED -> R.string.update_phase_failed
    UpdatePhase.ROLLING_BACK -> R.string.update_phase_rolling_back
    UpdatePhase.ROLLED_BACK -> R.string.update_phase_rolled_back
}
