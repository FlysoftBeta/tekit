package app.tekit.daemon

import app.tekit.protocol.Methods

/**
 * The methods the main-user companion session may call.
 *
 * The companion session is read-only and limited to the two lifecycle queries. Every other method,
 * including file methods, log streams and task snapshots, is refused with PERMISSION_DENIED before
 * dispatch.
 */
internal object CompanionMethods {
    private val names: Set<String> = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
    )

    fun allows(method: String): Boolean = method in names
}
