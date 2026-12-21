package app.tekit.daemon.install

import android.os.ParcelFileDescriptor
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonServer
import app.tekit.daemon.system.InstallMetadata
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.ProfileInstallParams
import app.tekit.protocol.ProfileInstalled
import app.tekit.protocol.RpcException

/**
 * `profile.install`: installs an ordinary App APK set into the daemon's Managed Profile through
 * the profile's package installer. Daemon ensures the device install allowlist and runs the
 * session under the exclusive call. Primary verifies the installation and displays the outcome.
 *
 * The handler never closes the descriptors (the server owns them) and keeps no state of its own.
 */
internal class ProfileInstallHandlers(private val runtime: DaemonRuntime) {
    fun register(server: DaemonServer) {
        server.registerFile(Methods.ProfileInstall) { params, files -> install(params, files) }
    }

    private fun install(
        params: ProfileInstallParams,
        files: List<ParcelFileDescriptor>,
    ): ProfileInstalled {
        val binding = runtime.requirePrimaryBinding()
        val request = InstallRequest.validate(params, files.size)
        val metadata = InstallMetadata(request.packageName, request.versionCode)
        val settings = runtime.mainScope.settings
        runtime.requireCurrentPrimary(binding)
        frameworkInstall(settings).install(metadata, request.files, files.size, request.timeoutMs) {
            if (!settings.hasInstallWhitelistEntry(request.packageName)) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the install allowlist entry for ${request.packageName} did not read back",
                )
            }
            runtime.requireCurrentPrimary(binding)
            binding.installer.installFromFds(files, request.files, metadata, request.timeoutMs)
        }
        val installed = binding.packages.getPackageInfo(request.packageName, 0)
        return ProfileInstalled(
            packageName = request.packageName,
            versionCode = installed.longVersionCode,
            versionName = installed.installedVersionName(),
        )
    }
}
