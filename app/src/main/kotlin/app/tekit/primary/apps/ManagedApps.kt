package app.tekit.primary.apps

import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryDaemonSession
import app.tekit.primary.PrimaryState
import app.tekit.primary.mdm.ApiClient
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstallFile
import app.tekit.protocol.MdmApps
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The install succeeded, but its local result could not be saved. */
internal class OutsideInstallRecordException(cause: RuntimeException) :
    IOException("无法保存域外安装结果：${cause.describe()}", cause)

/** Owns the Primary's catalogue and package operations for Main User applications. */
internal class ManagedApps(
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
    private val onPendingInstallsChanged: () -> Unit,
) {
    /** Reads the Main User version for an install preview. */
    suspend fun observeOutsideInstall(packageName: String): OutsideInstallObservation =
        try {
            daemonSession.client.call(Methods.MdmApps, Unit).observeOutsideInstall(packageName)
        } catch (_: RpcException) {
            OutsideInstallObservation.Unknown
        }

    suspend fun registerOutside(prepared: PreparedInstall, acceptUnknownVersion: Boolean) {
        val daemon = daemonSession.requireReadyClient()
        PackageOperations.withLock {
            prepared.requireOutsideCompatible()
            val row = prepared.base.toMdmRow()
            val catalogue = daemon.call(Methods.MdmApps, Unit)
            requireOutsideRegistrationVersion(
                catalogue.observeOutsideInstall(row.packageName),
                row.versionCode,
                acceptUnknownVersion,
            )
            val wasScoped = row.packageName in record.state.mdmScope
            persist("无法保存域外目录登记范围") { state ->
                state.copy(mdmScope = state.mdmScope.withPackage(row.packageName))
            }
            try {
                daemon.call(Methods.MdmRowWrite, row)
            } catch (failure: RpcException) {
                if (!wasScoped && !failure.code.mayHaveExecuted) {
                    persist("域外目录登记失败（${failure.describe()}），无法撤销本地登记范围") { state ->
                        state.copy(mdmScope = state.mdmScope - row.packageName)
                    }
                }
                throw failure
            }
        }
    }

    suspend fun deleteOutsideRegistration(packageName: String) {
        val daemon = daemonSession.requireReadyClient()
        PackageOperations.withLock {
            daemon.call(Methods.MdmRowDelete, PackageParams(packageName))
            persist("域外目录已删除，但无法清除本地登记范围") { state ->
                state.copy(mdmScope = state.mdmScope - packageName)
            }
        }
    }

    suspend fun installOutside(
        prepared: PreparedInstall,
        selected: Set<String>,
        current: PackageVersion?,
    ): OutsideFileInstallResult = installOutsideFile(
        prepared.base.packageName,
        current,
        alwaysRunApps = { record.state.config.alwaysRunApps },
    ) {
        installPreparedOutside(prepared, selected, daemonSession.requireReadyClient())
    }

    private suspend fun installPreparedOutside(
        prepared: PreparedInstall,
        selected: Set<String>,
        daemon: DaemonClient,
    ) = PackageOperations.withLock {
        prepared.requireOutsideCompatible()
        val base = prepared.base
        if (base.packageName !in record.state.mdmScope) {
            throw InstallPackageException("请先登记此安装包的域外目录")
        }
        val apks = prepared.files(selected)
        val claim = InstallClaim(base.packageName, base.versionCode, System.currentTimeMillis())
        val previousClaims = record.state.installClaims.filter { it.matches(claim) }
        val wasPending = PendingInstalls.contains(base.packageName)
        persist("无法保存域外安装记录") { state ->
            state.copy(installClaims = state.installClaims - previousClaims.toSet() + claim)
        }
        PendingInstalls.add(base.packageName)
        onPendingInstallsChanged()
        try {
            val result = DaemonStreams.stream(apks.map { apk -> apk::writeTo }) { descriptors ->
                daemon.callWithFiles(
                    Methods.MdmInstall,
                    MdmInstallParams(
                        packageName = base.packageName,
                        versionCode = base.versionCode,
                        files = apks.map { InstallFile(it.size, it.md5) },
                        timeoutMs = DEFAULT_INSTALL_TIMEOUT_MS,
                    ),
                    descriptors,
                    installRpcTimeout(DEFAULT_INSTALL_TIMEOUT_MS),
                )
            }
            if (result.packageName != base.packageName) {
                throw RpcException(ErrorCode.INTERNAL, "域外安装返回了其他包名：${result.packageName}")
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val unconfirmed = InstallClaimPolicy.survives(failure)
            if (!unconfirmed) {
                if (!wasPending) PendingInstalls.remove(base.packageName)
                onPendingInstallsChanged()
                persist("域外安装未执行（${failure.describe()}），无法恢复本地安装记录") { state ->
                    state.copy(installClaims = state.installClaims - claim + previousClaims)
                }
            }
            if (unconfirmed && failure !is RpcException) {
                throw RpcException(ErrorCode.INTERNAL, "无法核对域外安装结果：${failure.describe()}", failure)
            }
            throw failure
        }
        try {
            record.persist { state ->
                state.copy(
                    managedApps = state.managedApps.withPackage(base.packageName),
                    installClaims = state.installClaims - claim,
                )
            }
        } catch (failure: RuntimeException) {
            throw OutsideInstallRecordException(failure)
        }
        clearPendingInstalls(listOf(base.packageName))
    }

    suspend fun uninstallOutside(packageName: String) {
        val daemon = daemonSession.requireReadyClient()
        require(packageName.isNotBlank())
        PackageOperations.withLock {
            try {
                daemon.call(Methods.MdmUninstall, PackageParams(packageName))
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
            persist("域外应用已卸载，但无法清除本地安装记录") { state ->
                state.copy(
                    managedApps = state.managedApps - packageName,
                    installClaims = state.installClaims.filterNot { it.packageName == packageName },
                )
            }
            clearPendingInstalls(listOf(packageName))
        }
    }

    /** Reads the catalogue and settles claimed versions observed in Main User. */
    suspend fun refreshCatalogue(): MdmApps? {
        val attachment = daemonSession.readyAttachment() ?: return null
        val daemon = daemonSession.clientFor(attachment)
        val catalogue = withContext(Dispatchers.IO) { readCatalogue(daemon) }
        return catalogue.takeIf { daemon.isAvailable() }
    }

    private suspend fun readCatalogue(daemon: DaemonClient): MdmApps =
        PackageOperations.withLock {
            val catalogue = daemon.call(Methods.MdmApps, Unit)
            if (!daemon.isAvailable()) return@withLock catalogue
            val confirmed = catalogue.confirmedClaims(record.state.installClaims)
            if (confirmed.isNotEmpty()) {
                val confirmedPackages = confirmed.map { it.packageName }
                persist("已读到域外安装版本，但无法保存本地安装结果") { state ->
                    state.copy(
                        managedApps = (state.managedApps + confirmedPackages).distinct(),
                        installClaims = state.installClaims - confirmed,
                    )
                }
                clearPendingInstalls(confirmedPackages)
            }
            catalogue
        }

    private fun clearPendingInstalls(packages: List<String>) {
        val unresolved = record.state.installClaims.mapTo(mutableSetOf()) { it.packageName }
        (packages - unresolved).forEach(PendingInstalls::remove)
        onPendingInstallsChanged()
    }

    /**
     * Downloads and installs one system app.
     *
     * The existing catalogue row supplies the download and validation metadata. The APK streams
     * into the daemon's install session through a pipe. A mismatch in MD5, package name, version,
     * signing certificate or size closes the pipe with an error and the daemon abandons the session.
     * The result describes the version observed by the daemon.
     */
    suspend fun installSystemApp(
        app: SystemApp,
        timeoutMs: Long = DEFAULT_INSTALL_TIMEOUT_MS,
        api: ApiClient = ApiClient(),
    ): MdmInstalled {
        val row = app.row
        app.requireInstallable()
        val daemon = daemonSession.requireReadyClient()
        return PackageOperations.withLock {
            requireNotManaged(row.packageName)
            val installed = DaemonStreams.stream(listOf { sink -> downloadSystemApp(api, row, sink) }) { descriptors ->
                daemon.callWithFiles(
                    Methods.MdmInstall,
                    MdmInstallParams(
                        packageName = row.packageName,
                        versionCode = row.versionCode,
                        files = listOf(InstallFile(row.size, row.md5)),
                        timeoutMs = timeoutMs,
                    ),
                    descriptors,
                    installRpcTimeout(timeoutMs),
                )
            }
            if (installed.packageName != row.packageName) {
                throw RpcException(
                    ErrorCode.PROTOCOL,
                    "mdm.install installed ${installed.packageName} instead of ${row.packageName}",
                )
            }
            installed
        }
    }

    /** Uninstalls one system-app package; its catalogue row is left untouched. */
    suspend fun uninstallSystemApp(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        PackageOperations.withLock {
            requireNotManaged(packageName)
            daemonSession.client.call(Methods.MdmUninstall, PackageParams(packageName))
        }
    }

    /** Packages tracked by outside app management use its own actions. */
    private fun requireNotManaged(packageName: String) {
        if (packageName in record.state.outsideAppPackages()) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "package $packageName is managed by tekit; use 域外应用",
            )
        }
    }

    private fun persist(message: String, update: (AppState) -> AppState) {
        try {
            record.persist(update)
        } catch (failure: RuntimeException) {
            throw InstallPackageException("$message：${failure.describe()}", failure)
        }
    }

    private fun InstallClaim.matches(other: InstallClaim): Boolean =
        packageName == other.packageName && versionCode == other.versionCode

    private fun List<String>.withPackage(packageName: String): List<String> =
        if (packageName in this) this else this + packageName
}

/** A catalogue row for this APK; the App has no server app id or download URL yet. */
internal fun LocalApk.toMdmRow(): MdmRow =
    MdmRow(
        appId = 0L,
        name = label,
        iconUrl = null,
        packageName = packageName,
        downloadUrl = "",
        type = 0,
        size = size,
        versionCode = versionCode,
        versionName = versionName,
        signature = signature,
        md5 = md5,
        rating = 0f,
    )

private const val DEFAULT_INSTALL_TIMEOUT_MS = 300_000L

internal fun MdmApps.confirmedClaims(claims: List<InstallClaim>): Set<InstallClaim> {
    val installed = apps.associate { it.row.packageName to it.installedVersionCode }
    return claims.filterTo(mutableSetOf()) { installed[it.packageName] == it.versionCode }
}

/**
 * Process-local packages whose install the daemon may still be running. The hidden-app rewrite
 * reads it. Persisted `installClaims` identify packages whose install outcome is pending.
 */
object PendingInstalls {
    private val packages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun add(packageName: String) {
        packages.add(packageName)
    }

    fun remove(packageName: String) {
        packages.remove(packageName)
    }

    fun contains(packageName: String): Boolean = packageName in packages

    fun snapshot(): Set<String> = packages.toSet()
}

/**
 * The App-side RPC deadline for an install: the daemon's own install timeout plus one reply grace
 * period, so the App waits for the daemon's result instead of timing out first.
 */
internal fun installRpcTimeout(daemonTimeoutMs: Long): Long =
    daemonTimeoutMs.coerceAtMost(Long.MAX_VALUE - RPC_DEADLINE_GRACE_MS) + RPC_DEADLINE_GRACE_MS

private const val RPC_DEADLINE_GRACE_MS = 30_000L

/**
 * Whether an install claim must survive a failure. Only a code whose request definitely did not run
 * may drop the claim; a possibly executed request keeps it for the next reconcile.
 */
internal object InstallClaimPolicy {
    fun survives(code: ErrorCode): Boolean = code.mayHaveExecuted

    fun survives(failure: Throwable): Boolean = when (failure) {
        is RpcException -> survives(failure.code)
        is DaemonStreamWriteException -> !failure.inputRejected && survives(failure.callFailure)
        else -> true
    }
}
