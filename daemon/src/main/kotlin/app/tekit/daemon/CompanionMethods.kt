package app.tekit.daemon

import app.tekit.protocol.Methods

/**
 * The methods the main-user companion session may call.
 *
 * Companion may query Daemon lifecycle and set Main User's live VPN policy. Other methods,
 * file calls, log streams and task snapshots require Primary.
 */
internal object CompanionMethods {
    private val names: Set<String> = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
        Methods.MainUserVpnPolicy.name,
    )

    fun allows(method: String): Boolean = method in names
}
