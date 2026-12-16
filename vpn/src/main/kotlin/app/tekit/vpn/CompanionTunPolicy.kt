package app.tekit.vpn

/** What the core role does with its second TUN inbound after sampling the companion channel. */
internal enum class CompanionTunAction {
    /** Leave the second TUN exactly as it is. */
    Keep,

    /** Attach the taken descriptor as the second TUN. */
    Attach,

    /** Release the taken descriptor because a second TUN is already attached. */
    Discard,

    /** Remove the second TUN because the channel holds no descriptor. */
    Detach,
}

/** True when a second TUN descriptor is attached to the core. */
internal fun hasForwardTun(forwardTunFd: Int?): Boolean = forwardTunFd != null

/**
 * Decides the second TUN state from whether it is attached and the channel sample. [offered] is
 * true when the channel returned a descriptor, false when it answered that none is held, and null
 * when the channel was unavailable.
 */
internal fun companionTunAction(attached: Boolean, offered: Boolean?): CompanionTunAction =
    when {
        offered == null -> CompanionTunAction.Keep
        attached && offered -> CompanionTunAction.Discard
        attached -> CompanionTunAction.Detach
        offered -> CompanionTunAction.Attach
        else -> CompanionTunAction.Keep
    }

/** The next retry delay after [currentMs], capped at [maxMs]. */
internal fun nextBackoff(currentMs: Long, maxMs: Long): Long =
    (currentMs * 2).coerceAtMost(maxMs)
