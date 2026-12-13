package app.tekit.daemon.install

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.system.Installer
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
        removePackage(installer, packageName)
        runtime.mdmCatalog.delete(packageName)
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
    }

    private fun removePackage(installer: Installer, packageName: String) {
        try {
            installer.uninstall(packageName)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                throw failure
            }
        } catch (failure: IllegalArgumentException) {
            // The package was already absent; there is nothing left to remove.
        }
    }
}
