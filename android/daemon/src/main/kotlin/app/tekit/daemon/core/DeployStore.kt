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
 * Reads go straight to the readable state file so tekboot can look at the record before tekrootd
 * exists. Writes always go through [StateFiles], which writes a temporary file and renames it, so
 * the installer never observes a torn record.
 */
internal class DeployStore(private val files: StateFiles) {
    private val mutex = Mutex()
    private val completedSignal = CompletableDeferred<Unit>()
    private val mutableStatus = MutableStateFlow<DeployStatus?>(null)

    /** Progress of the current deployment; null until a record is loaded or written. */
    val status: StateFlow<DeployStatus?> = mutableStatus.asStateFlow()

    /** Completes once the App confirmed the handover (also when the record was already complete). */
    val completed: Deferred<Unit> = completedSignal

    fun read(): DeployRecord? {
        val file = File(Endpoints.DEPLOY_STATE_PATH)
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.message}", failure)
        }
        return StateRecords.decodeDeploy(text)
    }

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

    /** Updates only the detail of the current phase; used to show where a slow step is stuck. */
    suspend fun note(detail: String): Unit = mutex.withLock {
        val current = read() ?: throw noRecord()
        persist(
            current.copy(
                status = current.status.copy(detail = detail, updatedAt = System.currentTimeMillis()),
            ),
        )
        Unit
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
    private suspend fun backupUnreadableRecord(failure: RpcException) {
        if (failure.code != ErrorCode.BAD_REQUEST) return
        val file = File(Endpoints.DEPLOY_STATE_PATH)
        if (!file.isFile) return
        val target = "${Endpoints.STATE_BACKUP_DIR}/corrupt-${System.currentTimeMillis()}"
        try {
            val bytes = file.readBytes()
            files.ensureDirectory(Endpoints.STATE_BACKUP_DIR, DIRECTORY_MODE)
            files.ensureDirectory(target, DIRECTORY_MODE)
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

    /**
     * Imports a 0.15 state directory: back the old files up, write deploy.json if it is missing and
     * delete the old files. A deploy.json the installer already pushed wins; the legacy files are
     * only archived and removed in that case.
     */
    suspend fun migrateLegacy() {
        val bootstrapFile = File(Endpoints.LEGACY_BOOTSTRAP_CONFIG_PATH)
        val stateFile = File(Endpoints.LEGACY_STATE_PATH)
        if (!bootstrapFile.isFile && !stateFile.isFile) return
        mutex.withLock {
            val bootstrapText = if (bootstrapFile.isFile) readTextOrNull(bootstrapFile) else null
            val stateText = if (stateFile.isFile) readTextOrNull(stateFile) else null
            if (bootstrapText == null && stateText == null) return@withLock
            val backupDirectory = "${Endpoints.STATE_BACKUP_DIR}/$LEGACY_BACKUP_DIRECTORY"
            files.ensureDirectory(Endpoints.STATE_BACKUP_DIR, DIRECTORY_MODE)
            files.ensureDirectory(backupDirectory, DIRECTORY_MODE)
            if (bootstrapText != null) {
                files.write("$backupDirectory/bootstrap.json", bootstrapText.toByteArray(Charsets.UTF_8))
            }
            if (stateText != null) {
                files.write("$backupDirectory/state.json", stateText.toByteArray(Charsets.UTF_8))
            }
            if (!File(Endpoints.DEPLOY_STATE_PATH).isFile) {
                persist(StateRecords.synthesizeLegacyDeploy(bootstrapText, stateText))
            }
            files.remove(Endpoints.LEGACY_BOOTSTRAP_CONFIG_PATH, recursive = false)
            files.remove(Endpoints.LEGACY_STATE_PATH, recursive = false)
        }
    }

    private suspend fun persist(record: DeployRecord) {
        files.ensureDirectory(Endpoints.STATE_DIR, DIRECTORY_MODE)
        files.write(Endpoints.DEPLOY_STATE_PATH, StateRecords.encodeDeploy(record).toByteArray(Charsets.UTF_8))
        mutableStatus.value = record.status
    }

    private fun readTextOrNull(file: File): String? = try {
        file.readText()
    } catch (failure: IOException) {
        throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.message}", failure)
    }

    private fun noRecord(): RpcException =
        RpcException(ErrorCode.NOT_FOUND, "there is no deployment record at ${Endpoints.DEPLOY_STATE_PATH}")

    private companion object {
        const val TAG = "teksystemd-deploy"
        const val DIRECTORY_MODE = 0x1FF
        const val LEGACY_BACKUP_DIRECTORY = "legacy-0.15"
    }
}
