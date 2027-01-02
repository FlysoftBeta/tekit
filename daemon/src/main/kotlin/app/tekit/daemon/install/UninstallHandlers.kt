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
        runtime.requireMainSession()
        val installer = runtime.installer
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the installer is not available")
        uninstallPackage(
            runtime, installer, packageName,
            releasePersistence = runtime.policyReconciler.managesPersistence(packageName),
        )
    }
}

/**
 * Removes a package and its install-whitelist entry. Managed removals release persistent
 * membership as well. An already-absent package follows the same settings cleanup.
 */
internal fun uninstallPackage(
    runtime: DaemonRuntime,
    installer: Installer,
    packageName: String,
    releasePersistence: Boolean,
) {
    installer.uninstall(packageName)
    if (releasePersistence) runtime.settings.forgetPersistentApps(listOf(packageName))
    InstallWhitelist.remove(runtime.settings, packageName)
}
