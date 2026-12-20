package app.tekit.primary.apps

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryRuntime
import app.tekit.protocol.Endpoints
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
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * The base APK's facts, read locally before an install request; [md5] and [size] describe exactly
 * the bytes that were inspected.
 */
data class LocalApk(
    val packageName: String,
    val longVersionCode: Long,
    private val manifestVersionName: String?,
    val signature: String,
    val md5: String,
    val size: Long,
    val label: String,
) {
    val versionCode: Int get() = longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val versionName: String get() = manifestVersionName ?: versionCode.toString()
}

/** The install succeeded, but its local result could not be saved. */
internal class OutsideInstallRecordException(cause: RuntimeException) :
    IOException("无法保存域外安装结果：${cause.describe()}", cause)

/** Catalogue and package operations for the main user. */
object ManagedApps {
    const val DEFAULT_INSTALL_TIMEOUT_MS = 300_000L

    fun inspect(context: Context, file: File): LocalApk {
        if (!file.isFile) {
            throw IllegalArgumentException("${file.path} is not a readable file")
        }
        val packageManager = context.packageManager
        val info = archiveInfo(packageManager, file)
            ?: throw IllegalArgumentException("cannot read an APK from ${file.path}")
        val applicationInfo = info.applicationInfo
            ?: throw IllegalArgumentException("${file.path} has no application info")
        applicationInfo.sourceDir = file.path
        applicationInfo.publicSourceDir = file.path
        val packageName = info.packageName
        if (packageName.isNullOrBlank()) {
            throw IllegalArgumentException("${file.path} has no package name")
        }
        return LocalApk(
            packageName = packageName,
            longVersionCode = info.longVersionCode,
            manifestVersionName = info.versionName?.takeIf { it.isNotBlank() },
            signature = signatureMd5(info)
                ?: throw IllegalArgumentException("${file.path} has no signing certificate"),
            md5 = md5Hex(file),
            size = file.length(),
            label = packageManager.getApplicationLabel(applicationInfo).toString(),
        )
    }

    /** A catalogue row for [local]; the App has no server app id or download URL yet. */
    fun toMdmRow(local: LocalApk): MdmRow =
        MdmRow(
            appId = 0L,
            name = local.label,
            iconUrl = null,
            packageName = local.packageName,
            downloadUrl = "",
            type = 0,
            size = local.size,
            versionCode = local.versionCode,
            versionName = local.versionName,
            signature = local.signature,
            md5 = local.md5,
            rating = 0f,
        )

    internal suspend fun register(
        runtime: PrimaryRuntime,
        prepared: PreparedInstall,
        acceptUnknownVersion: Boolean,
        daemon: DaemonClient,
    ) = PackageOperations.withLock {
        prepared.requireOutsideCompatible()
        val row = toMdmRow(prepared.base)
        val catalogue = daemon.call(Methods.MdmApps, Unit)
        requireOutsideRegistrationVersion(
            catalogue.observeOutsideInstall(row.packageName),
            row.versionCode,
            acceptUnknownVersion,
        )
        val wasScoped = row.packageName in runtime.state.mdmScope
        persist(runtime, "无法保存域外目录登记范围") { state ->
            state.copy(mdmScope = state.mdmScope.withPackage(row.packageName))
        }
        try {
            daemon.call(Methods.MdmRowWrite, row)
        } catch (failure: RpcException) {
            if (!wasScoped && !failure.code.mayHaveExecuted) {
                persist(runtime, "域外目录登记失败（${failure.describe()}），无法撤销本地登记范围") { state ->
                    state.copy(mdmScope = state.mdmScope - row.packageName)
                }
            }
            throw failure
        }
    }

    internal suspend fun deleteRegistration(runtime: PrimaryRuntime, packageName: String, daemon: DaemonClient) =
        PackageOperations.withLock {
            daemon.call(Methods.MdmRowDelete, PackageParams(packageName))
            persist(runtime, "域外目录已删除，但无法清除本地登记范围") { state ->
                state.copy(mdmScope = state.mdmScope - packageName)
            }
        }

    internal suspend fun install(
        runtime: PrimaryRuntime,
        prepared: PreparedInstall,
        selected: Set<String>,
        daemon: DaemonClient,
        timeoutMs: Long = DEFAULT_INSTALL_TIMEOUT_MS,
    ): MdmInstalled = PackageOperations.withLock {
        prepared.requireOutsideCompatible()
        val base = prepared.base
        if (base.packageName !in runtime.state.mdmScope) {
            throw InstallPackageException("请先登记此安装包的域外目录")
        }
        val apks = prepared.files(selected)
        val claim = InstallClaim(base.packageName, base.versionCode, System.currentTimeMillis())
        val previousClaims = runtime.state.installClaims.filter { it.matches(claim) }
        val wasPending = PendingInstalls.contains(base.packageName)
        persist(runtime, "无法保存域外安装记录") { state ->
            state.copy(installClaims = state.installClaims - previousClaims.toSet() + claim)
        }
        PendingInstalls.add(base.packageName)
        runtime.refreshVpnConfig()
        val installed = try {
            val result = DaemonStreams.stream(apks.map { apk -> apk::writeTo }) { descriptors ->
                daemon.callWithFiles(
                    Methods.MdmInstall,
                    MdmInstallParams(
                        packageName = base.packageName,
                        versionCode = base.versionCode,
                        files = apks.map { InstallFile(it.size, it.md5) },
                        timeoutMs = timeoutMs,
                    ),
                    descriptors,
                    installRpcTimeout(timeoutMs),
                )
            }
            if (result.packageName != base.packageName) {
                throw RpcException(ErrorCode.INTERNAL, "域外安装返回了其他包名：${result.packageName}")
            }
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val unconfirmed = InstallClaimPolicy.survives(failure)
            if (!unconfirmed) {
                if (!wasPending) PendingInstalls.remove(base.packageName)
                runtime.refreshVpnConfig()
                persist(runtime, "域外安装未执行（${failure.describe()}），无法恢复本地安装记录") { state ->
                    state.copy(installClaims = state.installClaims - claim + previousClaims)
                }
            }
            if (unconfirmed && failure !is RpcException) {
                throw RpcException(ErrorCode.INTERNAL, "无法核对域外安装结果：${failure.describe()}", failure)
            }
            throw failure
        }
        try {
            runtime.persistState { state ->
                state.copy(
                    managedApps = state.managedApps.withPackage(base.packageName),
                    installClaims = state.installClaims - claim,
                )
            }
        } catch (failure: RuntimeException) {
            throw OutsideInstallRecordException(failure)
        }
        clearPendingInstalls(runtime, listOf(base.packageName))
        installed
    }

    internal suspend fun uninstall(runtime: PrimaryRuntime, packageName: String, daemon: DaemonClient) {
        require(packageName.isNotBlank())
        PackageOperations.withLock {
            try {
                daemon.call(Methods.MdmUninstall, PackageParams(packageName))
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
            persist(runtime, "域外应用已卸载，但无法清除本地安装记录") { state ->
                state.copy(
                    managedApps = state.managedApps - packageName,
                    installClaims = state.installClaims.filterNot { it.packageName == packageName },
                )
            }
            clearPendingInstalls(runtime, listOf(packageName))
        }
    }

    /** Reads the catalogue and settles claimed versions observed in Main User. */
    internal suspend fun readCatalogue(runtime: PrimaryRuntime, daemon: DaemonClient): MdmApps =
        PackageOperations.withLock {
            val catalogue = daemon.call(Methods.MdmApps, Unit)
            if (!daemon.isAvailable()) return@withLock catalogue
            val confirmed = catalogue.confirmedClaims(runtime.state.installClaims)
            if (confirmed.isNotEmpty()) {
                val confirmedPackages = confirmed.map { it.packageName }
                persist(runtime, "已读到域外安装版本，但无法保存本地安装结果") { state ->
                    state.copy(
                        managedApps = (state.managedApps + confirmedPackages).distinct(),
                        installClaims = state.installClaims - confirmed,
                    )
                }
                clearPendingInstalls(runtime, confirmedPackages)
            }
            catalogue
        }

    private fun clearPendingInstalls(runtime: PrimaryRuntime, packages: List<String>) {
        val unresolved = runtime.state.installClaims.mapTo(mutableSetOf()) { it.packageName }
        (packages - unresolved).forEach(PendingInstalls::remove)
        runtime.refreshVpnConfig()
    }

    /** The checks of a managed install on facts read elsewhere; every refusal is a BAD_REQUEST. */
    internal fun validateForInstall(local: LocalApk): LocalApk = local.also(::validate)

    /** [inspect] plus the checks of a managed install; every refusal is a BAD_REQUEST. */
    internal fun inspectForInstall(context: Context, file: File): LocalApk =
        try {
            inspect(context, file).also(::validate)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "invalid APK ${file.name}: ${failure.describe()}",
                failure,
            )
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "cannot read APK ${file.name}: ${failure.describe()}",
                failure,
            )
        }

    @Suppress("DEPRECATION")
    private fun archiveInfo(packageManager: PackageManager, file: File): PackageInfo? {
        // API 28 collects archive signatures only through GET_SIGNATURES; 33+ takes a long flags
        // argument. Both flags are needed for signingInfo to be populated on 28.
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                file.path,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            packageManager.getPackageArchiveInfo(file.path, flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun signatureMd5(info: PackageInfo): String? {
        val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: info.signatures?.firstOrNull()
        return signer?.let { md5Hex(it.toByteArray()) }
    }

    private fun validate(local: LocalApk) {
        if (local.packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit is installed by self-update, not by the managed installer",
            )
        }
        if (local.versionCode <= 0) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "version code ${local.versionCode} is not positive",
            )
        }
        if (local.signature.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the APK has no signing certificate")
        }
    }

    private fun persist(runtime: PrimaryRuntime, message: String, update: (AppState) -> AppState) {
        try {
            runtime.persistState(update)
        } catch (failure: RuntimeException) {
            throw InstallPackageException("$message：${failure.describe()}", failure)
        }
    }

    private fun InstallClaim.matches(other: InstallClaim): Boolean =
        packageName == other.packageName && versionCode == other.versionCode

    private fun List<String>.withPackage(packageName: String): List<String> =
        if (packageName in this) this else this + packageName
}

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

private fun md5Hex(file: File): String {
    val digest = MessageDigest.getInstance("MD5")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().toHex()
}

private fun md5Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(bytes).toHex()

private fun ByteArray.toHex(): String =
    joinToString("") { "%02x".format(it.toInt() and 0xff) }
