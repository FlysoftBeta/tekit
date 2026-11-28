package app.tekit.daemon.core

import android.util.Log
import app.tekit.protocol.DeployInput
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.DeployStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owner of `state/deploy.json`, the single deployment record. The installer seeds it with the
 * deployment input; tekadbd and tekboot advance its status; the App confirms the handover through
 * `systemd.deployComplete`, which clears the input and completes [completed].
 *
 * Reads and writes go straight to the state directory, so tekboot and tekadbd use the record
 * before tekrootd exists. [StateFiles] writes a temporary file and renames it, so the installer
 * never observes a torn record.
 */
internal class DeployStore(private val files: StateFiles) {
    private val record = StateRecord(Endpoints.DEPLOY_STATE_PATH, DeployRecord.FORMAT, files)
    private val mutex = Mutex()
    private val completedSignal = CompletableDeferred<Unit>()
    private val mutableStatus = MutableStateFlow<DeployStatus?>(null)

    /** Progress of the current deployment; null until a record is loaded or written. */
    val status: StateFlow<DeployStatus?> = mutableStatus.asStateFlow()

    /** Completes once the App confirmed the handover (also when the record was already complete). */
    val completed: Deferred<Unit> = completedSignal

    /** Reads the record, upgrading an older or restoring after a rollback from a newer format. */
    fun read(): DeployRecord? = record.read()

    /** Loads the record into [status] and returns it. */
    fun load(): DeployRecord? {
        val record = read()
        mutableStatus.value = record?.status
        return record
    }

    suspend fun deployConfig(): DeployInput {
        val record = read() ?: throw noRecord()
        return record.deploy ?: throw RpcException(
            ErrorCode.NOT_FOUND,
            "the deployment input has already been handed over to the App",
        )
    }

    /** Advances the status, preserving the deployment input. */
    suspend fun writeStatus(phase: DeployPhase, detail: String? = null): DeployRecord = mutex.withLock {
        val current = read() ?: throw noRecord()
        val updated = current.copy(status = DeployStatus(phase, detail, System.currentTimeMillis()))
        persist(updated)
        updated
    }

    /** Records a failure. A missing or unreadable record still gets a failed record written. */
    suspend fun fail(detail: String) = mutex.withLock {
        val current = try {
            read()
        } catch (failure: RpcException) {
            backupUnreadableRecord(failure)
            null
        }
        val status = DeployStatus(DeployPhase.FAILED, detail, System.currentTimeMillis())
        persist(current?.copy(status = status) ?: DeployRecord(deploy = null, status = status))
        Unit
    }

    /** An unreadable record is preserved below `state/backup/` before the failure record replaces it. */
    private fun backupUnreadableRecord(failure: RpcException) {
        if (failure.code != ErrorCode.BAD_REQUEST) return
        val file = File(Endpoints.DEPLOY_STATE_PATH)
        if (!file.isFile) return
        val target = "${Endpoints.STATE_BACKUP_DIR}/corrupt-${System.currentTimeMillis()}"
        try {
            val bytes = file.readBytes()
            files.ensureDirectory(Endpoints.STATE_BACKUP_DIR)
            files.ensureDirectory(target)
            files.write("$target/deploy.json", bytes)
        } catch (failure: IOException) {
            Log.e(TAG, "could not back up the unreadable deployment record", failure)
        } catch (failure: RpcException) {
            Log.e(TAG, "could not back up the unreadable deployment record", failure)
        }
    }

    /**
     * The App adopted the deployment input: record the complete phase and clear the input in one
     * write, then wake every waiter. Repeating the call is harmless.
     */
    suspend fun complete(): Unit = mutex.withLock {
        val current = read() ?: throw noRecord()
        when {
            current.deploy == null && current.status.phase == DeployPhase.COMPLETE -> Unit
            current.status.phase == DeployPhase.APP_INSTALLED || current.status.phase == DeployPhase.COMPLETE -> {
                persist(
                    current.copy(
                        deploy = null,
                        status = DeployStatus(DeployPhase.COMPLETE, null, System.currentTimeMillis()),
                    ),
                )
            }
            else -> throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the deployment is in ${current.status.phase} and cannot complete yet",
            )
        }
        completedSignal.complete(Unit)
    }

    private fun persist(updated: DeployRecord) {
        record.write(updated)
        mutableStatus.value = updated.status
    }


    private fun noRecord(): RpcException =
        RpcException(ErrorCode.NOT_FOUND, "there is no deployment record at ${Endpoints.DEPLOY_STATE_PATH}")

    private companion object {
        const val TAG = "teksystemd-deploy"
    }
}
