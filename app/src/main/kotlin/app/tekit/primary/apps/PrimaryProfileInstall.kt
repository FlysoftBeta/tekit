package app.tekit.primary.apps

import android.content.Context
import android.content.Intent
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryDaemonSession
import app.tekit.protocol.InstallFile
import app.tekit.protocol.Methods
import app.tekit.protocol.ProfileInstallParams
import kotlinx.coroutines.CancellationException

/**
 * Installs one package into Primary's Managed Profile. A live ready Daemon ensures the install
 * allowlist and executes the session. Otherwise Primary uses the local PackageInstaller and
 * handles Android's confirmation.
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
