package app.tekit.daemon

import app.tekit.protocol.AppRole
import app.tekit.protocol.Methods

/** RPC capabilities of an attached App role. All protocol methods remain wire-compatible. */
internal object RoleAccess {
    private val companion = setOf(
        Methods.SystemHello.name,
        Methods.SystemStatus.name,
        Methods.SystemHydration.name,
        Methods.SystemHydrateMain.name,
    )

    fun allows(role: AppRole, method: String): Boolean = when (role) {
        AppRole.MAIN -> method != Methods.SystemHydrateMain.name
        AppRole.COMPANION -> method in companion
    }
}
