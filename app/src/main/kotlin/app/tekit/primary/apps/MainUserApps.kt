package app.tekit.primary.apps

import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryDaemonSession
import app.tekit.primary.PrimaryState
import app.tekit.primary.mdm.ApiClient
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstallFile
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.PackageVersionsParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.InstallClaim
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The install succeeded, but its local result could not be saved. */
internal class OutsideInstallRecordException(cause: RuntimeException) :
    IOException("无法保存域外安装结果：${cause.describe()}", cause)

/** Runs Main User package operations and settles install claims from installed-version observations. */
internal class MainUserApps(
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
    private val onPendingInstallsChanged: () -> Unit,
) {
    /** Reads the Main User version for an install preview. */
    suspend fun observeOutsideInstall(packageName: String): OutsideInstallObservation {
        val attachment = daemonSession.readyAttachment() ?: return OutsideInstallObservation.Unknown
        return daemonSession.clientFor(attachment).observeOutsideInstall(packageName)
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
        val versionCode = prepared.requireOutsideCompatible()
        val base = prepared.base
        if (base.packageName !in record.state.mdmScope) {
            throw InstallPackageException("请先登记此安装包的域外目录")
        }
        val apks = prepared.files(selected)
        val claim = InstallClaim(base.packageName, versionCode, System.currentTimeMillis())
        val previousClaims = record.state.installClaims.filter { it.matches(claim) }
        val wasPending = PendingInstalls.contains(base.packageName)
        record.persistPackageChange("无法保存域外安装记录") { state ->
            state.copy(installClaims = state.installClaims - previousClaims.toSet() + claim)
        }
        PendingInstalls.add(base.packageName)
        onPendingInstallsChanged()
        val installed = try {
            DaemonStreams.stream(apks.map { apk -> apk::writeTo }) { descriptors ->
                daemon.callWithFiles(
                    Methods.MdmInstall,
                    MdmInstallParams(
                        packageName = base.packageName,
                        versionCode = claim.versionCode,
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
            val unconfirmed = InstallClaimPolicy.survives(failure)
            if (!unconfirmed) {
                if (!wasPending) PendingInstalls.remove(base.packageName)
                onPendingInstallsChanged()
                record.persistPackageChange("域外安装未执行（${failure.describe()}），无法恢复本地安装记录") { state ->
                    state.copy(installClaims = state.installClaims - claim + previousClaims)
                }
            }
            if (unconfirmed && failure !is RpcException) {
                throw RpcException(ErrorCode.INTERNAL, "无法核对域外安装结果：${failure.describe()}", failure)
            }
            throw failure
        }
        record.settleOutsideInstall(claim, installed)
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
            record.persistPackageChange("域外应用已卸载，但无法清除本地安装记录") { state ->
                state.copy(
                    managedApps = state.managedApps - packageName,
                    installClaims = state.installClaims.filterNot { it.packageName == packageName },
                )
            }
            clearPendingInstalls(listOf(packageName))
        }
    }

    /** Reads the catalogue and settles claimed versions observed in Main User. */
    suspend fun refreshCatalogue(): MainUserCatalogue? {
        val attachment = daemonSession.readyAttachment() ?: return null
        val daemon = daemonSession.clientFor(attachment)
        val readback = withContext(Dispatchers.IO) { readCatalogue(daemon) }
        return readback.takeIf { daemon.isAvailable() }
    }

    private suspend fun readCatalogue(daemon: DaemonClient): MainUserCatalogue? =
        PackageOperations.withLock {
            val catalogueResult = try {
                Result.success(daemon.call(Methods.MdmApps, Unit))
            } catch (failure: RpcException) {
                if (!daemon.isAvailable()) throw failure
                Result.failure(failure)
            }
            val missing = record.state.outsideAppPackages().filterTo(mutableSetOf(), String::isOutsidePackageName)
            catalogueResult.getOrNull()?.apps?.forEach { missing.remove(it.row.packageName) }
            val versions = mutableMapOf<String, InstalledPackageVersion?>()
            for (batch in missing.chunked(PackageVersionsParams.MAX_PACKAGES)) {
                if (!daemon.isAvailable()) return@withLock null
                versions.putAll(daemon.readPackageVersions(batch))
            }
            val readback = MainUserCatalogue(catalogueResult, versions)
            val confirmed = readback.confirmedClaims(record.state.installClaims)
            if (!daemon.isAvailable()) return@withLock null
            if (confirmed.isNotEmpty()) {
                val confirmedPackages = confirmed.map { it.packageName }
                record.persistPackageChange("已读到域外安装版本，但无法保存本地安装结果") { state ->
                    state.copy(
                        managedApps = (state.managedApps + confirmedPackages).distinct(),
                        installClaims = state.installClaims - confirmed,
                    )
                }
                clearPendingInstalls(confirmedPackages)
            }
            readback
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

    private fun InstallClaim.matches(other: InstallClaim): Boolean =
        packageName == other.packageName && versionCode == other.versionCode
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
        versionCode = requireCatalogueVersion(),
        versionName = versionName,
        signature = signature,
        md5 = md5,
        rating = 0f,
    )

internal const val DEFAULT_INSTALL_TIMEOUT_MS = 300_000L

/** A successful RPC settles the claim only when its installed facts match the requested package and version. */
internal fun PrimaryState.settleOutsideInstall(claim: InstallClaim, installed: MdmInstalled) {
    if (installed.packageName != claim.packageName || installed.versionCode != claim.versionCode.toLong()) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "无法确认域外安装结果：请求 ${claim.packageName} (${claim.versionCode})，" +
                "返回 ${installed.packageName} (${installed.versionCode})",
        )
    }
    try {
        persist { state ->
            state.copy(
                managedApps = state.managedApps.withPackage(claim.packageName),
                installClaims = state.installClaims - claim,
            )
        }
    } catch (failure: RuntimeException) {
        throw OutsideInstallRecordException(failure)
    }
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

/** Keeps an install claim when reconciliation may be needed to settle it. */
internal object InstallClaimPolicy {
    fun survives(code: ErrorCode): Boolean = code.mayHaveExecuted

    fun survives(failure: Throwable): Boolean = when (val callFailure = failure.installCallFailure()) {
        null -> false
        is RpcException -> survives(callFailure.code)
        is DaemonStreamWriteException -> survives(callFailure)
        else -> true
    }
}

/** Rejected input prevents the install regardless of the call failure. */
private fun Throwable.installCallFailure(): Throwable? = when (this) {
    is DaemonStreamWriteException -> if (inputRejected) null else callFailure
    else -> this
}

internal fun isSystemAppInstallUnconfirmed(failure: Exception): Boolean =
    (failure.installCallFailure() as? RpcException)?.code?.mayHaveExecuted == true

internal fun isPackageUninstallUnconfirmed(failure: Exception): Boolean =
    failure is RpcException && failure.code.mayHaveExecuted

internal sealed interface OutsideUninstallFailure {
    data class Failed(val detail: String) : OutsideUninstallFailure
    data class Unconfirmed(val detail: String) : OutsideUninstallFailure
    data class RecordWriteFailed(val detail: String) : OutsideUninstallFailure
}

internal fun outsideUninstallFailure(failure: Exception): OutsideUninstallFailure = when {
    failure is InstallPackageException ->
        OutsideUninstallFailure.RecordWriteFailed(failure.message ?: failure.describe())
    isPackageUninstallUnconfirmed(failure) -> OutsideUninstallFailure.Unconfirmed(failure.describe())
    else -> OutsideUninstallFailure.Failed(failure.describe())
}
