package app.tekit.daemon.update

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.describe
import java.util.concurrent.CancellationException

/** One commit target, stored before dispatch and retired by the Daemon running its APK. */
internal data class PendingUpdate(
    val userId: Int,
    val request: UpdateRequest,
    val previousApkPath: String,
    val readBackUntil: Long,
    val handoffsLeft: Int = MAX_HANDOFFS,
) {
    val handoffStarted: Boolean get() = handoffsLeft < MAX_HANDOFFS

    fun encode(): String = with(request) {
        listOf(
            FORMAT, userId, versionCode, versionName, signature, md5, size,
            timeoutMs, readBackUntil, handoffsLeft, previousApkPath,
        ).joinToString("\n")
    }

    companion object {
        fun decode(value: String): PendingUpdate {
            val fields = value.split('\n')
            require(fields.size == 11 && fields[0] == FORMAT) { "unrecognized update journal format" }
            val userId = requireNotNull(Endpoints.parseManagedProfileUserId(fields[1])) {
                "invalid update journal user"
            }
            val request = UpdateRequest.validate(
                UpdateInstallParams(
                    packageName = Endpoints.APP_PACKAGE,
                    versionCode = fields[2].toInt(),
                    versionName = fields[3],
                    signature = fields[4],
                    md5 = fields[5],
                    size = fields[6].toLong(),
                    timeoutMs = fields[7].toLong(),
                ),
                fileCount = 1,
            )
            val deadline = fields[8].toLong()
            val handoffsLeft = fields[9].toInt()
            require(deadline > 0 && handoffsLeft in 0..MAX_HANDOFFS) { "invalid update recovery window or attempt count" }
            val previousApkPath = fields[10]
            require(previousApkPath.isNotBlank()) { "missing update journal previous APK path" }
            return PendingUpdate(userId, request, previousApkPath, deadline, handoffsLeft)
        }

        private const val FORMAT = "tekit.update.journal/1"
        private const val MAX_HANDOFFS = 3
    }
}

internal enum class UpdateHandoff {
    /** The successor requested the lock and the holder is shutting down. */
    YIELDED,
    /** No launched successor is still alive. */
    FAILED,
    /** A previously launched successor may still request the lock. */
    LIVE_SUCCESSOR,
}

/** All journal reads, mutations and restart attempts run under Daemon's exclusive operation gate. */
internal class UpdateRecovery(
    private val userId: Int,
    private val read: () -> String?,
    private val write: (String?) -> Unit,
    private val runningApkPath: String?,
    private val hasLiveReplacement: () -> Boolean,
    private val restart: (String) -> UpdateHandoff,
    private val reportError: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun requireIdle() {
        if (readPending() != null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Daemon is still settling the previous tekit update")
        }
    }

    fun begin(request: UpdateRequest, previousApkPath: String) {
        val deadline = Math.addExact(now(), Math.addExact(request.timeoutMs, READBACK_GRACE_MS))
        store(PendingUpdate(userId, request, previousApkPath, deadline))
    }

    fun clear() = store(null)

    /** Returns true to check again. Installation is observed through PackageManager and is never submitted again. */
    fun recover(readInstalled: () -> InstalledUpdateApp): Boolean {
        val pending = readPending() ?: return false
        if (hasLiveReplacement()) {
            if (now() < pending.readBackUntil) return true
            reportError("The tekit update recovery window ended while the replacement Daemon was still running")
            return false
        }

        var installedPath: String? = null
        val installed = try {
            readInstalled().also {
                installedPath = it.sourceDir
                if (it.sourceDir == pending.previousApkPath) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "Android still reports the APK path from before commit")
                }
                pending.request.confirmInstalled(it)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            // Once a handoff has started, this journal is also the durable evidence that the
            // installation completed. Keep it through a failed read in a later process.
            if (pending.handoffStarted && installedPath != null && installedPath == runningApkPath &&
                failure is RpcException && (failure.code == ErrorCode.UNAVAILABLE || failure.code == ErrorCode.INTERNAL)
            ) {
                // A subsequent Android replacement or rollback can supersede the recorded APK.
                // This instance already runs from the current Android installation.
                clear()
                return false
            }
            if (now() < pending.readBackUntil) return true
            if (!pending.handoffStarted) clear()
            reportError("Could not confirm the installed tekit APK during update recovery: ${failure.describe()}")
            return false
        }
        if (installed.sourceDir == runningApkPath) {
            clear()
            return false
        }
        if (pending.handoffsLeft == 0) {
            reportError("Tekit was updated, but Daemon could not hand off to the installed APK")
            return false
        }
        if (pending.handoffStarted && now() >= pending.readBackUntil) {
            reportError("The tekit update recovery window ended before Daemon could hand off to the installed APK")
            return false
        }
        store(pending.copy(handoffsLeft = pending.handoffsLeft - 1))
        return restart(installed.sourceDir) != UpdateHandoff.YIELDED
    }

    private fun readPending(): PendingUpdate? = read()?.let { encoded ->
        val pending = try {
            PendingUpdate.decode(encoded)
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.INTERNAL, "Could not read the tekit update journal: ${failure.describe()}", failure)
        }
        pending.takeIf { it.userId == userId }
    }

    private fun store(pending: PendingUpdate?) {
        val value = pending?.encode()
        write(value)
        if (read() != value) {
            throw RpcException(ErrorCode.IO_ERROR, "The tekit update journal write could not be verified")
        }
    }

    private companion object {
        const val READBACK_GRACE_MS = 60_000L
    }
}
