package app.tekit.primary.bootstrap

import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest

/** Owns the latest Primary startup request and its in-memory outcome. */
internal object PrimaryStartupReceipt {
    class Request internal constructor(val token: String, val deadline: Long)

    enum class Outcome { READY, PREPARATION_FAILED }

    private class Completion(
        val outcome: Outcome,
        val expiryMillis: Long,
        val publishedBy: Request,
    )

    private class Entry(
        val owner: Request,
        var completion: Completion?,
        var released: Boolean = false,
    )

    private var current: Entry? = null

    @Synchronized
    fun begin(token: String, now: Long, restoredDeadline: Long? = null): Request {
        val previous = current
        val sameRequest = previous?.takeIf { it.owner.token == token }
        val deadline = sameRequest?.owner?.deadline ?: restoredDeadline ?: (now + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS)
        val request = Request(token, deadline)
        // A restored window can reclaim its request if it is current or the process has no request yet.
        if (restoredDeadline == null || previous == null || sameRequest != null) {
            current = Entry(request, sameRequest?.completion)
        }
        return request
    }

    @Synchronized
    fun publish(request: Request, now: Long) {
        complete(request, now, Outcome.READY)
    }

    @Synchronized
    fun failPreparation(request: Request, now: Long) {
        complete(request, now, Outcome.PREPARATION_FAILED)
    }

    private fun complete(request: Request, now: Long, outcome: Outcome) {
        val entry = current ?: return
        if (entry.owner !== request || entry.released || now >= request.deadline) return
        val previous = entry.completion
        if (previous != null && (previous.outcome != outcome || previous.publishedBy === request)) return
        entry.completion = Completion(outcome, previous?.expiryMillis ?: (now + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS), request)
    }

    @Synchronized
    fun release(request: Request) {
        val entry = current ?: return
        if (entry.owner === request) entry.released = true
    }

    @Synchronized
    fun read(request: String, userId: Int, productVersion: String, now: Long): Outcome? {
        val entry = current ?: return null
        val completion = entry.completion ?: return null
        if (entry.released || request != entry.owner.token || now >= completion.expiryMillis ||
            !PrimaryStartupRequest.matches(request, userId, productVersion)
        ) return null
        // Preparation failure is terminal for the token. A ready receipt belongs to the foreground window.
        if (completion.outcome == Outcome.READY && completion.publishedBy !== entry.owner) return null
        return completion.outcome
    }
}
