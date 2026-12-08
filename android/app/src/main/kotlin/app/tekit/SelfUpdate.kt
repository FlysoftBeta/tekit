package app.tekit

import android.app.Application
import android.util.Base64
import androidx.annotation.StringRes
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
import app.tekit.protocol.transient
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Unpacking waits for the user to pick volume [number]; [directory] holds the previous volume. */
internal data class VolumeRequest(val number: Int, val directory: File)

/** One self update as the App drives it; [status] is the daemon's last answer where there is one. */
internal sealed interface SelfUpdateState {
    data object Idle : SelfUpdateState

    /** Unpacking the package; [volumeRequest] is set while it waits for the user to pick a volume. */
    data class Unpacking(val volumeRequest: VolumeRequest? = null) : SelfUpdateState

    data class Uploading(val status: UpdateStatus) : SelfUpdateState

    /** Committed: the daemon switches releases, so the App follows its status across the restart. */
    data class Applying(val status: UpdateStatus?) : SelfUpdateState

    data class Done(val status: UpdateStatus) : SelfUpdateState

    data class Failed(val error: RpcError) : SelfUpdateState
}

internal val SelfUpdateState.running: Boolean
    get() = this is SelfUpdateState.Unpacking ||
        this is SelfUpdateState.Uploading ||
        this is SelfUpdateState.Applying

/**
 * App-driven self update: unpack the selected `tar.zst`, verify `version.json`, stream the four
 * files to teksystemd in chunks, commit, then follow the daemon's update status. It runs in the
 * App's scope, so leaving the screen does not abandon an upload halfway.
 */
internal object SelfUpdate {
    private lateinit var application: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableState = MutableStateFlow<SelfUpdateState>(SelfUpdateState.Idle)
    val state: StateFlow<SelfUpdateState> = mutableState.asStateFlow()

    @Volatile
    private var pendingVolume: CompletableDeferred<File?>? = null

    fun start(application: Application) {
        this.application = application
    }

    fun install(file: File) {
        synchronized(this) {
            if (mutableState.value.running) return
            mutableState.value = SelfUpdateState.Unpacking()
        }
        scope.launch {
            mutableState.value = try {
                run(file)
            } catch (failure: RpcException) {
                SelfUpdateState.Failed(failure.toError())
            } catch (failure: IOException) {
                SelfUpdateState.Failed(RpcException(ErrorCode.IO_ERROR, failure.describe(), failure).toError())
            }
        }
    }

    /** Answers the open [SelfUpdateState.Unpacking.volumeRequest]; null cancels the update. */
    fun provideVolume(file: File?) {
        pendingVolume?.complete(file)
    }

    private suspend fun run(file: File): SelfUpdateState {
        val extracted = withContext(Dispatchers.IO) {
            var previous = file
            UpdatePackage.extract(application, file) { number ->
                awaitVolume(VolumeRequest(number, previous.parentFile ?: previous)).also { previous = it }
            }
        }
        try {
            val begin = SystemdConnection.call(
                Methods.SystemdUpdateBegin,
                UpdateBeginParams(extracted.versionCode, extracted.versionName),
            )
            mutableState.value = SelfUpdateState.Uploading(begin)
            upload(extracted)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { extracted.directory.deleteRecursively() }
        }
        val committed = try {
            SystemdConnection.call(Methods.SystemdUpdateCommit, Unit)
        } catch (failure: RpcException) {
            // A lost reply may follow a commit that went through; the status tells.
            if (!failure.code.mayHaveExecuted) throw failure
            null
        }
        mutableState.value = SelfUpdateState.Applying(committed)
        return follow()
    }

    /** Runs on the unpacking thread, which blocks until the user answers the request. */
    private fun awaitVolume(request: VolumeRequest): File {
        val answer = CompletableDeferred<File?>()
        pendingVolume = answer
        mutableState.value = SelfUpdateState.Unpacking(request)
        val file = try {
            runBlocking { answer.await() }
        } finally {
            pendingVolume = null
            mutableState.value = SelfUpdateState.Unpacking()
        }
        return file ?: throw RpcException(
            ErrorCode.BAD_REQUEST,
            application.getString(R.string.update_volume_cancelled, request.number),
        )
    }

    private suspend fun upload(extracted: ExtractedUpdate) {
        for ((name, file) in UpdatePackage.files(extracted.directory)) {
            val total = file.length()
            var offset = 0L
            withContext(Dispatchers.IO) { file.inputStream() }.use { input ->
                val buffer = ByteArray(UploadLimits.MAX_CHUNK_BYTES)
                while (offset < total) {
                    val read = withContext(Dispatchers.IO) { input.read(buffer) }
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

    /** Follows the update status until it ends; the daemon restarts during the switch. */
    private suspend fun follow(): SelfUpdateState {
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        while (System.currentTimeMillis() <= deadline) {
            delay(POLL_INTERVAL_MS)
            val status = try {
                SystemdConnection.call(Methods.SystemdUpdateStatus, Unit)
            } catch (failure: RpcException) {
                if (!failure.code.transient) throw failure
                continue
            }
            mutableState.value = SelfUpdateState.Applying(status)
            when (status.phase) {
                UpdatePhase.COMPLETE -> return SelfUpdateState.Done(status)
                UpdatePhase.FAILED, UpdatePhase.ROLLED_BACK -> return failed(status.detail.orEmpty())
                UpdatePhase.IDLE, UpdatePhase.PREPARING -> return failed("")
                UpdatePhase.SWITCHING, UpdatePhase.RESTARTING, UpdatePhase.INSTALLING_APP, UpdatePhase.ROLLING_BACK -> Unit
            }
        }
        throw RpcException(ErrorCode.TIMEOUT, application.getString(R.string.update_status_unavailable))
    }

    private fun failed(detail: String) = SelfUpdateState.Failed(
        RpcException(ErrorCode.INTERNAL, application.getString(R.string.update_failed_detail, detail)).toError(),
    )

    private const val POLL_INTERVAL_MS = 1_000L
    private const val POLL_TIMEOUT_MS = 15 * 60_000L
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
