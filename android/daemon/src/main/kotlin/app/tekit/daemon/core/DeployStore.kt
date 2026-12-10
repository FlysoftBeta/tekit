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
 * Owner of `state/deploy.json`, the single deployment record. The installer pushes the record as a
 * seed (`deploy-seed.json`) that tekadbd adopts; tekadbd and tekboot advance its status; the App
 * confirms the handover through `systemd.deployComplete`, which clears the input, or rejects the
 * input it cannot adopt through `systemd.deployFail`; either settles [handover]. The input's App
 * configuration is the App's to decode; it passes through here unread.
 *
 * Reads and writes go straight to the state directory, so tekboot and tekadbd use the record
 * before tekrootd exists. [StateFiles] writes a temporary file and renames it, so the installer
 * never observes a torn record. tekadbd and tekboot are separate processes, so every
 * read-modify-write holds [Endpoints.DEPLOY_LOCK_NAME]; [DeployTransitions] decides each write
 * from the record read under that lock, comparing the deploy id of the run the writer acts for.
 */
internal class DeployStore(private val files: StateFiles) {
    private val record = StateRecord(Endpoints.SDCARD_DEPLOY_STATE_PATH, DeployRecord.FORMAT, files)
    private val seed = StateRecord(Endpoints.SDCARD_DEPLOY_SEED_PATH, DeployRecord.FORMAT, files)
    private val mutex = Mutex()
    private val handoverSignal = CompletableDeferred<Unit>()

    /** Completes once the App confirmed (also when already complete) or rejected the handover. */
    val handover: Deferred<Unit> = handoverSignal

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
     * Makes the installer's seed the deployment record and removes the seed. Returns the adopted
     * record, or null when there is no seed. A record of the same run is left as it is.
     */
    suspend fun adoptSeed(): DeployRecord? = locked {
        val pushed = seed.read() ?: return@locked null
        val current = try {
            read()
        } catch (failure: RpcException) {
            backupUnreadableRecord(failure)
            null
        }
        DeployTransitions.adopt(current, pushed)?.let(record::write)
        files.remove(Endpoints.SDCARD_DEPLOY_SEED_PATH)
        pushed
    }

    /**
     * Moves run [deployId] to [phase], preserving the deployment input, if the record is that run's
     * and in one of [from]. Returns the updated record, or null when there is no such record: it
     * moved elsewhere or a newer run replaced it.
     */
    suspend fun advance(deployId: String, from: Set<DeployPhase>, phase: DeployPhase, detail: String? = null): DeployRecord? =
        locked {
            DeployTransitions.advance(read(), deployId, from, phase, detail, System.currentTimeMillis())
                ?.also(record::write)
        }

    /**
     * Records a failure of run [deployId] if the record is that run's and in one of [from]; with
     * null, whatever phase it is in. A missing or unreadable record still gets a failed record
     * written when the run is known. Returns whether it was written.
     */
    suspend fun fail(detail: String, deployId: String?, from: Set<DeployPhase>?): Boolean = locked {
        val current = try {
            read()
        } catch (failure: RpcException) {
            backupUnreadableRecord(failure)
            null
        }
        val id = deployId ?: current?.deployId
        val failed = id?.let { DeployTransitions.fail(current, it, from, detail, System.currentTimeMillis()) }
        if (failed == null) {
            Log.w(TAG, "not recording \"$detail\": the deployment ${current?.deployId} is not run $id in $from")
            false
        } else {
            record.write(failed)
            true
        }
    }

    /** An unreadable record is preserved below `state/backup/` before the failure record replaces it. */
    private fun backupUnreadableRecord(failure: RpcException) {
        if (failure.code != ErrorCode.BAD_REQUEST) return
        val file = File(Endpoints.SDCARD_DEPLOY_STATE_PATH)
        if (!file.isFile) return
        val target = "${Endpoints.SDCARD_STATE_BACKUP_DIR}/corrupt-${System.currentTimeMillis()}"
        try {
            val bytes = file.readBytes()
            files.ensureDirectory(Endpoints.SDCARD_STATE_BACKUP_DIR)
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
            when (val completion = DeployTransitions.complete(current, System.currentTimeMillis())) {
                DeployTransitions.Completion.AlreadyComplete -> Unit
                is DeployTransitions.Completion.Write -> record.write(completion.record)
                is DeployTransitions.Completion.Rejected -> throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "the deployment is in ${completion.phase} and cannot complete yet",
                )
            }
        }
        handoverSignal.complete(Unit)
    }

    /**
     * The App cannot adopt the deployment input: the installed run fails with [detail], which the
     * installer reports. Only a run waiting for its handover can be rejected.
     */
    suspend fun reject(detail: String) {
        locked {
            val current = read() ?: throw noRecord()
            val failed = DeployTransitions.fail(
                current,
                current.deployId,
                setOf(DeployPhase.APP_INSTALLED),
                detail,
                System.currentTimeMillis(),
            ) ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the deployment is in ${current.status.phase} and is not waiting for the App",
            )
            record.write(failed)
        }
        handoverSignal.complete(Unit)
    }

    /** Runs [block] holding the record in this process and across tekadbd and tekboot. */
    private suspend fun <T> locked(block: () -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            val lock = ProcessLock.acquire(Endpoints.DEPLOY_LOCK_NAME, LOCK_TIMEOUT_MS) ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "${Endpoints.SDCARD_DEPLOY_STATE_PATH} stayed locked by another process for ${LOCK_TIMEOUT_MS / 1000}s",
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
        RpcException(ErrorCode.NOT_FOUND, "there is no deployment record at ${Endpoints.SDCARD_DEPLOY_STATE_PATH}")

    private companion object {
        const val TAG = "teksystemd-deploy"
        const val LOCK_TIMEOUT_MS = 10_000L
    }
}
