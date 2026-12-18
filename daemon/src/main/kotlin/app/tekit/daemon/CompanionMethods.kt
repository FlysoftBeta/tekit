package app.tekit.daemon

import app.tekit.protocol.Methods

/**
 * The methods the main-user companion session may call.
 *
 * The companion session is limited to the two lifecycle queries and the fixed dock launch. Every
 * other method, including file methods, log streams and task snapshots, is refused with
 * PERMISSION_DENIED before dispatch.
 */
internal object CompanionMethods {
    private val names: Set<String> = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
        Methods.DockOpen.name,
    )

    /**
     * Methods that only the companion session may call. The caller must refuse these for the
     * primary session too; [allows] alone only limits the companion.
     */
    private val companionOnly: Set<String> = setOf(
        Methods.DockOpen.name,
    )

    fun allows(method: String): Boolean = method in names

    fun isCompanionOnly(method: String): Boolean = method in companionOnly
}
