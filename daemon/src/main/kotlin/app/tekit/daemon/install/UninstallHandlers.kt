package app.tekit.daemon.install

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.system.requireVpnProviderRemovable
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * `mdm.uninstall`: removes the package from the main-user install whitelist, uninstalls it from the
 * main user and sends the MDM catalogue refresh. The catalogue row is left alone; `mdm.rowDelete`
 * owns the row.
 *
 * A package that is already absent counts as success, so a retried or duplicated call converges.
 * `app.tekit` is out of scope: self-update and `companion.remove` own its removal.
 */
internal class UninstallHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.MdmUninstall) { params -> uninstall(params.packageName) }
    }

    private fun uninstall(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit is removed by self-update or companion.remove, not by mdm.uninstall",
            )
        }
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
        val installer = runtime.mainScope.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the main installer is not available")
        val settings = runtime.mainScope.settings
        settings.requireVpnProviderRemovable(packageName)
        UninstallOperation(
            removeWhitelist = { name -> settings.removeInstallWhitelist(name) },
            uninstall = { name ->
                settings.requireVpnProviderRemovable(name)
                installer.uninstall(name)
            },
            refresh = { runtime.mdmCatalog.sendRefreshBroadcast(runtime.system) },
        ).run(packageName)
    }
}

/**
 * The `mdm.uninstall` composition: remove the install-whitelist entry, uninstall the package and
 * then send the MDM catalogue refresh. The row delete stays a separate MDM call.
 */
internal class UninstallOperation(
    private val removeWhitelist: (String) -> Unit,
    private val uninstall: (String) -> Unit,
    private val refresh: () -> Unit,
) {
    fun run(packageName: String) {
        removeWhitelist(packageName)
        uninstall(packageName)
        refresh()
    }
}
