package app.tekit.daemon

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Serializes the attach loop and the local session callbacks for one App bridge. Provider calls
 * and death recipient release run outside the guard.
 */
internal class AppBridgeConnection<A : Any>(
    private val scope: CoroutineScope,
    private val publishSession: (A) -> Unit,
    private val withdrawSession: () -> Unit,
    private val release: (A) -> Unit,
) {
    private val guard = Any()
    private var stopped = false
    private var job: Job? = null
    private var current: A? = null

    fun start(run: suspend () -> Unit) {
        val loop = synchronized(guard) {
            if (stopped || job?.isCompleted == false) {
                return
            }
            scope.launch(start = CoroutineStart.LAZY) { run() }.also { job = it }
        }
        loop.start()
    }

    fun stop() {
        val (loop, attachment) = synchronized(guard) {
            stopped = true
            val loop = job
            job = null
            loop to withdrawCurrent()
        }
        loop?.cancel()
        attachment?.let(release)
    }

    /** Takes responsibility for releasing the linked attachment, including a rejected reply. */
    fun publish(attachment: A): Boolean {
        var published = false
        try {
            return synchronized(guard) {
                if (stopped || job?.isActive != true) {
                    return false
                }
                try {
                    publishSession(attachment)
                } catch (failure: Throwable) {
                    withdrawSession()
                    throw failure
                }
                current = attachment
                published = true
                true
            }
        } finally {
            if (!published) {
                release(attachment)
            }
        }
    }

    fun detach(attachment: A) {
        val detached = synchronized(guard) {
            if (current !== attachment) {
                return
            }
            withdrawCurrent()
        }
        detached?.let(release)
    }

    private fun withdrawCurrent(): A? {
        val attachment = current ?: return null
        current = null
        withdrawSession()
        return attachment
    }
}
