package app.tekit.daemon

import app.tekit.protocol.Endpoints
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The holder's side of one instance handoff.
 *
 * The holder keeps the instance lock and keeps serving while the replacement process starts. The
 * replacement asks for the lock once it is ready to run, and that yield request is the only success
 * signal; a replacement that dies or stays silent leaves the holder untouched. Callers that arrive
 * during a handoff share its outcome instead of starting another process.
 */
internal class Handoff(private val pollMs: Long = POLL_MS) {
    private val guard = Any()
    private var pending: CompletableFuture<Boolean>? = null

    /**
     * Runs [start] and waits up to [timeoutMs] for the yield request of the process it started,
     * while [isAlive] holds. Returns whether the replacement asked for the instance; the caller
     * must then exit. A failure of [start] is rethrown after the handoff is closed.
     */
    fun <T> run(timeoutMs: Long, start: () -> T, isAlive: (T) -> Boolean): Boolean {
        val mine = CompletableFuture<Boolean>()
        val running = synchronized(guard) {
            pending.also { if (it == null) pending = mine }
        }
        if (running != null) {
            return running.get()
        }
        try {
            val replacement = start()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (isAlive(replacement) && System.nanoTime() < deadline) {
                try {
                    return mine.get(pollMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // Not asked yet; check the replacement again.
                }
            }
        } catch (failure: Throwable) {
            close(mine)
            throw failure
        }
        return close(mine)
    }

    /** Records a yield request. False when no handoff runs, so the holder must stop by itself. */
    fun onYieldRequested(): Boolean = synchronized(guard) {
        val running = pending ?: return false
        running.complete(true)
        true
    }

    /** Ends an unanswered handoff; true when the yield request arrived first. */
    private fun close(mine: CompletableFuture<Boolean>): Boolean = synchronized(guard) {
        if (mine.complete(false)) {
            pending = null
        }
        mine.get()
    }

    private companion object {
        const val POLL_MS = 50L
    }
}

/** What a starting daemon does when another instance already holds the lock. */
internal enum class HeldLockAction {
    /** Ask the holder to yield and take the instance. */
    TAKE_OVER,

    /** Leave the holder in place and ask it to attach to the App again. */
    REATTACH,
}

/**
 * A `daemon` start is the replacement its holder spawned, so it always takes over. A `boot` start
 * is an activation: it replaces a holder that targets another user, predates target queries for a
 * non-main target, is older than this build or reports no version; otherwise it only makes the
 * running holder attach again.
 */
internal fun heldLockAction(
    mode: StartMode,
    holderVersion: Int?,
    ownVersion: Int,
    holderTarget: Int? = null,
    ownTarget: Int = Endpoints.USER_ID,
): HeldLockAction =
    when {
        mode == StartMode.DAEMON -> HeldLockAction.TAKE_OVER
        holderTarget != null && holderTarget != ownTarget -> HeldLockAction.TAKE_OVER
        // A holder that does not answer the target query predates target-aware daemons. Only user 0
        // can reuse it; switching to a profile has to take the instance.
        holderTarget == null && ownTarget != Endpoints.USER_ID -> HeldLockAction.TAKE_OVER
        holderVersion == null || holderVersion < ownVersion -> HeldLockAction.TAKE_OVER
        else -> HeldLockAction.REATTACH
    }
