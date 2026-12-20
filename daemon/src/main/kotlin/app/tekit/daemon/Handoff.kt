package app.tekit.daemon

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

    /** A waiting restart caller finishes its reply before exit. Other yields stop the holder. */
    fun onYieldRequested(stopHolder: () -> Unit) {
        synchronized(guard) {
            val running = pending
            if (running != null) {
                running.complete(true)
                return
            }
        }
        stopHolder()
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
