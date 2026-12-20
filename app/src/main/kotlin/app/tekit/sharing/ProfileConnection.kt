package app.tekit.sharing

import java.io.Closeable

internal inline fun profileConnectionActive(
    connectionId: String,
    authorizedConnectionId: () -> String?,
): Boolean = runCatching { authorizedConnectionId() == connectionId }.getOrDefault(false)

internal fun closeTunDescriptor(descriptor: Closeable) {
    try {
        descriptor.close()
    } catch (_: Exception) {
        // A failed close must still let the publication release its owner lookup.
    }
}

internal fun profileResponseFresh(lastResponseAt: Long, now: Long): Boolean =
    now - lastResponseAt < SESSION_TIMEOUT_MS

internal const val CORE_STOPPED = "stopped"
internal const val CORE_READY = "ready"
internal const val PROFILE_REFRESH_INTERVAL_MS = 2_000L
private const val SESSION_TIMEOUT_MS = 6_000L
