package app.tekit.daemon.mdm

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods

/**
 * The OEM-facing login method. Catalogue installation, uninstallation and tekit's own registration
 * are separate components and register their own methods.
 */
internal class MdmHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.IflyLogin) { runtime.iflyLogin.read() }
    }
}
