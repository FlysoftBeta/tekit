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
import app.tekit.protocol.describe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Owner of `state/deploy.json`, the single deployment record. The installer seeds it with the
 * deployment input; tekadbd and tekboot advance its status; the App confirms the handover through
 * `systemd.deployComplete`, which clears the input and completes [completed].
 *
 * Reads and writes go straight to the state directory, so tekboot and tekadbd use the record
 * before tekrootd exists. [StateFiles] writes a temporary file and renames it, so the installer
 * never observes a torn record. tekadbd and tekboot are separate processes, so every
 * read-modify-write holds [Endpoints.DEPLOY_LOCK_NAME] and names the phases it may advance from:
 * a writer never overwrites a phase another process already moved past.
 */
internal class DeployStore(private val files: StateFiles) {
    private val record = StateRecord(Endpoints.DEPLOY_STATE_PATH, DeployRecord.FORMAT, files)
    private val mutex = Mutex()
    private val completedSignal = CompletableDeferred<Unit>()

    /** Completes once the App confirmed the handover (also when the record was already complete). */
    val completed: Deferred<Unit> = completedSignal

    /** Reads the record, upgrading an older or restoring after a rollback from a newer format. */
    fun read(): DeployRecord? = record.read()

    suspend fun deployConfig(): DeployInput {
        val record = read() ?: throw noRecord()
        return record.deploy ?: throw RpcException(
            ErrorCode.NOT_FOUND,
            "the deployment input has already been handed over to the App",
        )
    }

    /**
     * Moves the status to [phase], preserving the deployment input, if the record is in one of
     * [from]. Returns the updated record, or null when there is no record or another process moved
     * it elsewhere.
     */
    suspend fun advance(from: Set<DeployPhase>, phase: DeployPhase, detail: String? = null): DeployRecord? = locked {
        val current = read()
        if (current == null || current.status.phase !in from) {
            null
        } else {
            current.copy(status = DeployStatus(phase, detail, System.currentTimeMillis())).also(record::write)
        }
    }

    /**
     * Records a failure if the record is in one of [from]; with null, whatever it holds. A missing
     * or unreadable record still gets a failed record written. Returns whether it was written.
     */
    suspend fun fail(detail: String, from: Set<DeployPhase>?): Boolean = locked {
        val current = try {
            read()
        } catch (failure: RpcException) {
            backupUnreadableRecord(failure)
            null
        }
        if (from != null && current != null && current.status.phase !in from) {
            Log.w(TAG, "not recording \"$detail\": the deployment moved on to ${current.status.phase}")
            false
        } else {
            val status = DeployStatus(DeployPhase.FAILED, detail, System.currentTimeMillis())
            record.write(current?.copy(status = status) ?: DeployRecord(deploy = null, status = status))
            true
        }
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
    suspend fun complete() {
        locked {
            val current = read() ?: throw noRecord()
            when {
                current.deploy == null && current.status.phase == DeployPhase.COMPLETE -> Unit
                current.status.phase == DeployPhase.APP_INSTALLED || current.status.phase == DeployPhase.COMPLETE ->
                    record.write(
                        current.copy(
                            deploy = null,
                            status = DeployStatus(DeployPhase.COMPLETE, null, System.currentTimeMillis()),
                        ),
                    )
                else -> throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "the deployment is in ${current.status.phase} and cannot complete yet",
                )
            }
        }
        completedSignal.complete(Unit)
    }

    /** Runs [block] holding the record in this process and across tekadbd and tekboot. */
    private suspend fun <T> locked(block: () -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            val lock = ProcessLock.acquire(Endpoints.DEPLOY_LOCK_NAME, LOCK_TIMEOUT_MS) ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "${Endpoints.DEPLOY_STATE_PATH} stayed locked by another process for ${LOCK_TIMEOUT_MS / 1000}s",
            )
            try {
                block()
            } finally {
                try {
                    lock.close()
                } catch (failure: IOException) {
                    Log.w(TAG, "could not release the deployment record lock: ${failure.describe()}")
                }
            }
        }
    }

    private fun noRecord(): RpcException =
        RpcException(ErrorCode.NOT_FOUND, "there is no deployment record at ${Endpoints.DEPLOY_STATE_PATH}")

    private companion object {
        const val TAG = "teksystemd-deploy"
        const val LOCK_TIMEOUT_MS = 10_000L
    }
}
