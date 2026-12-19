package app.tekit.primary.apps

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.ProductRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstallFile
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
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
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val label: String,
)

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
        val versionCode = info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return LocalApk(
            packageName = packageName,
            versionCode = versionCode,
            versionName = info.versionName?.takeIf { it.isNotBlank() } ?: versionCode.toString(),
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
        runtime: ProductRuntime,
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
        runtime.updateState { state ->
            state.copy(mdmScope = state.mdmScope.withPackage(row.packageName))
        }
        try {
            daemon.call(Methods.MdmRowWrite, row)
        } catch (failure: RpcException) {
            if (!wasScoped && !failure.code.mayHaveExecuted) {
                runtime.updateState { state -> state.copy(mdmScope = state.mdmScope - row.packageName) }
            }
            throw failure
        }
    }

    internal suspend fun deleteRegistration(runtime: ProductRuntime, packageName: String, daemon: DaemonClient) =
        PackageOperations.withLock {
            daemon.call(Methods.MdmRowDelete, PackageParams(packageName))
            runtime.updateState { state -> state.copy(mdmScope = state.mdmScope - packageName) }
        }

    internal suspend fun install(
        runtime: ProductRuntime,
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
        val previousClaim = runtime.state.installClaims.lastOrNull { it.packageName == base.packageName }
        val wasPending = PendingInstalls.contains(base.packageName)
        recordClaim(runtime, base)
        PendingInstalls.add(base.packageName)
        runtime.refreshVpnConfig()
        try {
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
            completeInstall(runtime, base.packageName)
            PendingInstalls.remove(base.packageName)
            runtime.refreshVpnConfig()
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val unconfirmed = InstallClaimPolicy.survives(failure)
            if (!unconfirmed) {
                restoreClaim(runtime, base.packageName, previousClaim)
                if (!wasPending) PendingInstalls.remove(base.packageName)
                runtime.refreshVpnConfig()
            }
            if (unconfirmed && failure !is RpcException) {
                throw RpcException(ErrorCode.INTERNAL, "无法核对域外安装结果：${failure.describe()}", failure)
            }
            throw failure
        }
    }

    internal suspend fun uninstall(runtime: ProductRuntime, packageName: String, daemon: DaemonClient) {
        require(packageName.isNotBlank())
        PackageOperations.withLock {
            try {
                daemon.call(Methods.MdmUninstall, PackageParams(packageName))
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
            runtime.updateState { state ->
                state.copy(
                    managedApps = state.managedApps - packageName,
                    installClaims = state.installClaims.filterNot { it.packageName == packageName },
                )
            }
            PendingInstalls.remove(packageName)
            runtime.refreshVpnConfig()
        }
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

    private fun recordClaim(runtime: ProductRuntime, base: LocalApk) {
        val claimedAt = System.currentTimeMillis()
        runtime.updateState { state ->
            state.copy(
                installClaims =
                    state.installClaims.filterNot { it.packageName == base.packageName } +
                        InstallClaim(base.packageName, base.versionCode, claimedAt),
            )
        }
    }

    private fun completeInstall(runtime: ProductRuntime, packageName: String) {
        runtime.updateState { state ->
            state.copy(
                managedApps = state.managedApps.withPackage(packageName),
                installClaims = state.installClaims.filterNot { it.packageName == packageName },
            )
        }
    }

    private fun restoreClaim(runtime: ProductRuntime, packageName: String, previousClaim: InstallClaim?) {
        runtime.updateState { state ->
            state.copy(
                installClaims = state.installClaims.filterNot { it.packageName == packageName } +
                    listOfNotNull(previousClaim),
            )
        }
    }

    private fun List<String>.withPackage(packageName: String): List<String> =
        if (packageName in this) this else this + packageName
}

/** The step of [installCatalogueRow] that is running or failed. */
internal enum class InstallStep {
    WRITE_ROW,
    INSTALL,
    CORRECT_ROW,
}

/**
 * The catalogue sequence of one install: write the row, install, and write the row again when the
 * installed version differs from the requested one. [onStep] reports the step before its work starts,
 * so a caller can decide whether a failure definitely prevented the install.
 */
internal suspend fun installCatalogueRow(
    row: MdmRow,
    writeRow: suspend (MdmRow) -> Unit,
    install: suspend () -> MdmInstalled,
    onStep: (InstallStep) -> Unit = {},
): MdmRow {
    onStep(InstallStep.WRITE_ROW)
    writeRow(row)
    onStep(InstallStep.INSTALL)
    val installed = install()
    if (installed.packageName != row.packageName) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "mdm.install installed ${installed.packageName} instead of ${row.packageName}",
        )
    }
    val corrected = correctedRow(row, installed) ?: return row
    onStep(InstallStep.CORRECT_ROW)
    writeRow(corrected)
    return corrected
}

/** The row to write after the install, or null when the requested version is what was installed. */
internal fun correctedRow(row: MdmRow, installed: MdmInstalled): MdmRow? =
    if (installed.versionCode == row.versionCode) {
        null
    } else {
        row.copy(
            versionCode = installed.versionCode,
            versionName = installed.versionName.ifBlank { row.versionName },
        )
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
