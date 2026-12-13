package app.tekit.daemon.install

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * `mdm.uninstall`: the package is removed first and its catalogue row second. Deleting the row first
 * would leave a window in which mdmservice still sees the package installed without a row; removing
 * the package first only leaves a row that the refresh and the next reconcile drop.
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
        // An already-absent package is success, so a retried or duplicated call converges.
        installer.uninstall(packageName)
        runtime.mdmCatalog.delete(packageName)
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
    }
}
