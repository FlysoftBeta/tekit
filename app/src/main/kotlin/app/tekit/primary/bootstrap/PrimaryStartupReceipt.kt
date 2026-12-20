package app.tekit.primary.bootstrap

import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest

/** Owns the latest Primary startup request and its in-memory receipt. */
internal object PrimaryStartupReceipt {
    class Request internal constructor(val token: String, val deadline: Long)

    private enum class Status { PREPARING, READY, RELEASED }

    private class Entry(
        val owner: Request,
        var expiryMillis: Long?,
        var status: Status = Status.PREPARING,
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
            current = Entry(request, sameRequest?.expiryMillis)
        }
        return request
    }

    @Synchronized
    fun publish(request: Request, now: Long) {
        val entry = current ?: return
        if (entry.owner !== request || entry.status == Status.RELEASED || now >= request.deadline) return
        if (entry.expiryMillis == null) entry.expiryMillis = now + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS
        entry.status = Status.READY
    }

    @Synchronized
    fun release(request: Request) {
        val entry = current ?: return
        if (entry.owner === request) entry.status = Status.RELEASED
    }

    @Synchronized
    fun read(request: String?, userId: Int, versionCode: Int, now: Long): String? {
        val entry = current ?: return null
        val expiry = entry.expiryMillis ?: return null
        return request?.takeIf {
            entry.status == Status.READY && it == entry.owner.token && now < expiry &&
                PrimaryStartupRequest.matches(it, userId, versionCode)
        }
    }
}
