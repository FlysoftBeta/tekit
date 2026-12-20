package app.tekit.daemon

import app.tekit.protocol.Methods

/**
 * The methods the main-user companion session may call.
 *
 * Companion may call the two lifecycle queries. The daemon refuses other methods, file calls,
 * log streams and task snapshots with PERMISSION_DENIED before dispatch.
 */
internal object CompanionMethods {
    private val names: Set<String> = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
    )

    fun allows(method: String): Boolean = method in names
}
