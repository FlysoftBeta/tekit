package app.tekit.daemon.install

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.mdm.InstallWhitelist
import app.tekit.daemon.system.Installer
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * `mdm.uninstall`: removes the installed package and leaves the catalogue alone; `mdm.rowDelete`
 * owns the row.
 *
 * A package that is already absent counts as success, so a retried or duplicated call converges.
 * `app.tekit` is out of scope: self-update and teardown own its removal.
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
                "app.tekit is removed by self-update or teardown, not by mdm.uninstall",
            )
        }
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
        val installer = runtime.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
        uninstallPackage(runtime, installer, packageName)
    }
}

/**
 * Removes an installed package and its install-whitelist entry. `mdm.uninstall` and teardown share
 * it, so a removed package never keeps its entry. An already-absent package is success for the
 * installer and still loses the entry.
 */
internal fun uninstallPackage(runtime: DaemonRuntime, installer: Installer, packageName: String) {
    installer.uninstall(packageName)
    InstallWhitelist.remove(runtime.settings, packageName)
}
