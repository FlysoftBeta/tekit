package app.tekit.primary.apps

import android.content.Context
import android.content.Intent
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryDaemonSession
import app.tekit.protocol.InstallFile
import app.tekit.protocol.Methods
import app.tekit.protocol.ProfileInstallParams
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException

/**
 * Installs one package into Primary's Managed Profile. With a live ready Daemon, Primary ensures
 * the install allowlist and has Daemon finish the system-installer session. Without one, Primary
 * submits the local PackageInstaller session and handles Android's confirmation itself.
 */
internal class PrimaryProfileInstall(
    private val context: Context,
    private val daemonSession: PrimaryDaemonSession,
) {
    suspend fun install(
        prepared: PreparedInstall,
        selected: Set<String>,
        confirm: suspend (Intent) -> Unit,
    ): ProfileInstallResult {
        val daemon = readyDaemon()
            ?: return ProfileInstall.install(context, prepared, selected, confirm)
        return installThroughDaemon(daemon, prepared, selected)
    }

    private fun readyDaemon(): DaemonClient? {
        if (!daemonSession.hasLiveReadyAttachment()) return null
        val attachment = daemonSession.readyAttachment() ?: return null
        return daemonSession.clientFor(attachment)
    }

    private suspend fun installThroughDaemon(
        daemon: DaemonClient,
        prepared: PreparedInstall,
        selected: Set<String>,
    ): ProfileInstallResult {
        val base = prepared.base
        val splitNames = prepared.plan.splits.map { it.name }.intersect(selected)
        val apks = prepared.files(splitNames)
        try {
            InstallAllowlist.ensure(context, base.packageName)
        } catch (failure: RuntimeException) {
            throw InstallPackageException("无法写入安装白名单：${failure.describe()}", failure)
        }
        val installed = try {
            DaemonStreams.stream(apks.map { apk -> apk::writeTo }) { descriptors ->
                daemon.callWithFiles(
                    Methods.ProfileInstall,
                    ProfileInstallParams(
                        packageName = base.packageName,
                        versionCode = base.longVersionCode,
                        files = apks.map { InstallFile(it.size, it.md5) },
                        timeoutMs = DEFAULT_INSTALL_TIMEOUT_MS,
                    ),
                    descriptors,
                    installRpcTimeout(DEFAULT_INSTALL_TIMEOUT_MS),
                )
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (InstallClaimPolicy.survives(failure)) {
                throw ProfileInstallUnconfirmedException(failure)
            }
            throw failure
        }
        if (installed.packageName != base.packageName || installed.versionCode != base.longVersionCode) {
            throw ProfileInstallUnconfirmedException()
        }
        return ProfileInstall.completeProfileInstall(context, prepared, splitNames)
    }
}
