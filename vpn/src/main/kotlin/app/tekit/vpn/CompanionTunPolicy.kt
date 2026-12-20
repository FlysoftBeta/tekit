package app.tekit.vpn

/** What the core role does with its second TUN inbound after sampling the companion channel. */
internal enum class CompanionTunAction {
    /** Leave the second TUN exactly as it is. */
    Keep,

    /** Attach the offered descriptor as the second TUN. */
    Attach,

    /** Close the offered descriptor because the attached second TUN carries the same token. */
    Discard,

    /** Replace the attached second TUN with the offered descriptor. */
    Replace,

    /** Remove the second TUN because the channel holds no descriptor. */
    Detach,
}

/** What one companion channel sample reports about the published descriptor. */
internal sealed interface CompanionTunSample {
    /** The channel holds no descriptor. */
    data object Absent : CompanionTunSample

    /** The channel returned a lease tagged with [token]. */
    data class Offered(val token: String) : CompanionTunSample

    /** The channel could not be reached. */
    data object Unavailable : CompanionTunSample
}

/**
 * Decides the second TUN state from the token of the attached TUN and the channel sample.
 *
 * [currentToken] is the token of the attached second TUN, or null when none is attached. An offer
 * whose token equals the attached token is a duplicate and is discarded; an offer with a different
 * token replaces the attached TUN. An unavailable channel invalidates an attached lease.
 */
internal fun companionTunAction(
    currentToken: String?,
    sample: CompanionTunSample,
): CompanionTunAction = when (sample) {
    CompanionTunSample.Unavailable, CompanionTunSample.Absent ->
        if (currentToken == null) CompanionTunAction.Keep else CompanionTunAction.Detach
    is CompanionTunSample.Offered -> when {
        currentToken == null -> CompanionTunAction.Attach
        currentToken == sample.token -> CompanionTunAction.Discard
        else -> CompanionTunAction.Replace
    }
}

/** A forwarder offers its TUN while the core has time to confirm the current lease. */
class ForwarderAttachmentWindow(startedAt: Long, private val timeoutMs: Long = 10_000L) {
    private var lastAttachedAt = startedAt

    fun expired(now: Long, attached: Boolean): Boolean {
        if (attached) lastAttachedAt = now
        return now - lastAttachedAt >= timeoutMs
    }
}

/** The next retry delay after [currentMs], capped at [maxMs]. */
internal fun nextBackoff(currentMs: Long, maxMs: Long): Long =
    (currentMs * 2).coerceAtMost(maxMs)
