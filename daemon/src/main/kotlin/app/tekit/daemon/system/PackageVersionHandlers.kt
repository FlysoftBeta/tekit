package app.tekit.daemon.system

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageVersions
import app.tekit.protocol.PackageVersionsParams
import app.tekit.protocol.RpcException

/** Reads named package versions from the attached Main User package service. */
internal class PackageVersionHandlers(private val mainPackages: () -> PackageVersionLookup?) {
    fun register(handlers: Handlers) {
        handlers.on(Methods.PackageVersions) { params -> versions(params.packageNames) }
    }

    private fun versions(packageNames: List<String>): PackageVersions {
        val max = PackageVersionsParams.MAX_PACKAGES
        if (packageNames.size !in 1..max) {
            throw RpcException(ErrorCode.BAD_REQUEST, "packages.versions takes 1 to $max package names")
        }
        val seen = HashSet<String>(packageNames.size)
        for (packageName in packageNames) {
            when {
                packageName.isBlank() ->
                    throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
                packageName == Endpoints.APP_PACKAGE -> throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "app.tekit cannot be queried by packages.versions",
                )
                !seen.add(packageName) ->
                    throw RpcException(ErrorCode.BAD_REQUEST, "duplicate package name: $packageName")
            }
        }
        val packages = mainPackages()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        return PackageVersions(packageNames.associateWith(packages::findInstalledVersion))
    }
}
