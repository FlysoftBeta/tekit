package app.tekit.install

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.ProductRuntime
import app.tekit.catalog.OwnedApps
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.InstallClaim
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * The installed APK's facts, read locally before an install request.
 *
 * [file] is the file that was inspected; [md5] and [size] describe exactly that file.
 */
data class LocalApk(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val label: String,
    val file: File,
)

/**
 * The App side of managed APK install and uninstall.
 *
 * The App records its intent before the daemon call: the package joins `mdmScope`, an
 * [InstallClaim] is persisted and the package enters [PendingInstalls]. The catalogue row is written
 * with `mdm.rowWrite`, the APK is installed with `mdm.install`, and a row whose installed version
 * differs is written again. A confirmed success moves the package to `managedApps`; a definite
 * failure drops the claim; a failure that may have executed keeps the claim and the scope so a later
 * reconcile can settle them. `mdmScope` is never removed on install failure, because the catalogue
 * row is written before the install.
 *
 * [PackageOperations] serialises install and uninstall together with the system-app operations, so a
 * second operation cannot interleave with the claim and scope writes of the first. There is no
 * background worker: the caller waits for the daemon call.
 */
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
            file = file,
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

    /**
     * The base catalogue row of an installed package, rebuilt from the installed APK and the package
     * manager. Null when the package is not installed or its metadata cannot be read.
     */
    @Suppress("DEPRECATION")
    internal fun installedMdmRow(context: Context, packageName: String): MdmRow? {
        val packageManager = context.packageManager
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
            PackageManager.GET_SIGNATURES or
            PackageManager.GET_SIGNING_CERTIFICATES
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                packageManager.getPackageInfo(packageName, flags)
            }
        } catch (failure: PackageManager.NameNotFoundException) {
            return null
        } catch (failure: RuntimeException) {
            return null
        }
        val applicationInfo = info.applicationInfo ?: return null
        val sourceDir = applicationInfo.sourceDir ?: return null
        val file = File(sourceDir)
        if (!file.isFile) return null
        val signature = signatureMd5(info) ?: return null
        val versionCode = info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val versionName = info.versionName?.takeIf { it.isNotBlank() } ?: versionCode.toString()
        val local = LocalApk(
            packageName = packageName,
            versionCode = versionCode,
            versionName = versionName,
            signature = signature,
            md5 = md5Hex(file),
            size = file.length(),
            label = packageManager.getApplicationLabel(applicationInfo).toString(),
            file = file,
        )
        return toMdmRow(local)
    }

    /**
     * Installs one package with the [selected] splits through `mdm.rowWrite` and `mdm.install`. The
     * row describes the base APK; the splits travel only as descriptors. The claim and scope are persisted before the row write;
     * the returned row carries the version PackageManager actually reports, which may differ from the
     * requested one. The App's RPC deadline outlives [timeoutMs], so the daemon's own result is
     * awaited instead of reporting a premature TIMEOUT.
     *
     * The App records the daemon's confirmed result before writing OBB files. A failure in either
     * App-owned step reports that the APK is installed. The caller keeps [prepared] and deletes it.
     */
    internal suspend fun install(
        runtime: ProductRuntime,
        prepared: PreparedInstall,
        selected: Set<String>,
        timeoutMs: Long = DEFAULT_INSTALL_TIMEOUT_MS,
    ): MdmRow =
        runtime.withPackageMutation {
            val baseRow = toMdmRow(prepared.base)
            val apks = prepared.apks(selected)
            recordClaim(runtime, baseRow)
            PendingInstalls.add(baseRow.packageName)
            var step = InstallStep.WRITE_ROW
            val installedRow = try {
                runtime.refreshVpnConfig()
                val row = OwnedApps.own(runtime, baseRow)
                installCatalogueRow(
                    row = row,
                    writeRow = { target ->
                        if (target != row) {
                            OwnedApps.writeOwnerRow(runtime, target)
                        }
                    },
                    install = {
                        runtime.daemonClient.callWithFiles(
                            Methods.MdmInstall,
                            MdmInstallParams(
                                packageName = row.packageName,
                                versionCode = row.versionCode,
                                size = apks.sumOf { it.length() },
                                timeoutMs = timeoutMs,
                            ),
                            openForInstall(apks),
                            installRpcTimeout(timeoutMs),
                        )
                    },
                    onStep = { step = it },
                )
            } catch (failure: CancellationException) {
                if (step == InstallStep.WRITE_ROW) clearFailedInstall(runtime, baseRow.packageName, failure)
                throw failure
            } catch (failure: Exception) {
                val code = (failure as? RpcException)?.code ?: ErrorCode.INTERNAL
                if (step == InstallStep.CORRECT_ROW) {
                    throw InstallPackageException(
                        "${baseRow.name} 的 APK 已安装，目录记录待核对：${failure.describe()}",
                        failure,
                    )
                }
                if (installClaimSurvives(step, code)) {
                    throw InstallPackageException(
                        "${baseRow.name} 的 APK 安装结果待核对：${failure.describe()}",
                        failure,
                    )
                }
                clearFailedInstall(runtime, baseRow.packageName, failure)
                if (failure is RpcException) throw failure
                throw RpcException(
                    code,
                    "cannot install ${baseRow.packageName}: ${failure.describe()}",
                    failure,
                )
            }
            saveInstalledResult(baseRow.name) { completeInstall(runtime, installedRow.packageName) }
            PendingInstalls.remove(installedRow.packageName)
            runtime.refreshVpnConfig()
            try {
                prepared.writeExpansions()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                throw InstallPackageException(
                    "${baseRow.name} 的 APK 已安装，数据包（OBB）写入失败：${failure.describe()}",
                    failure,
                )
            }
            installedRow
        }

    /**
     * Uninstalls [packageName] through `mdm.uninstall`, then deletes its catalogue row with
     * `mdm.rowDelete`. The local state is cleared only after the row delete succeeds: a failed row
     * delete keeps the package in `mdmScope` so a retry can remove the row instead of leaving an
     * orphan scope entry. A package the daemon reports as NOT_FOUND is already gone, so it is
     * removed from the App state as well.
     */
    suspend fun uninstall(runtime: ProductRuntime, packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        runtime.withPackageMutation {
            try {
                runtime.daemonClient.call(Methods.MdmUninstall, PackageParams(packageName))
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) throw failure
            }
            OwnedApps.release(runtime, packageName)
            runtime.daemonClient.call(Methods.MdmRowDelete, PackageParams(packageName))
            runtime.updateState { state ->
                state.copy(
                    managedApps = state.managedApps - packageName,
                    mdmScope = state.mdmScope - packageName,
                    installClaims = state.installClaims.filterNot { it.packageName == packageName },
                )
            }
            PendingInstalls.remove(packageName)
            runtime.refreshVpnConfig()
        }
    }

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

    private fun recordClaim(runtime: ProductRuntime, row: MdmRow) {
        val claim = InstallClaim(row.packageName, row.versionCode, System.currentTimeMillis())
        runtime.persistState { it.beginInstall(claim) }
    }

    private fun completeInstall(runtime: ProductRuntime, packageName: String) {
        runtime.persistState { state ->
            state.copy(
                managedApps = state.managedApps.withPackage(packageName),
                installClaims = state.installClaims.filterNot { it.packageName == packageName },
            )
        }
    }

    /** Discards the claim only when the install request could not have reached the installer. */
    private fun clearFailedInstall(runtime: ProductRuntime, packageName: String, cause: Exception) {
        PendingInstalls.remove(packageName)
        try {
            runtime.persistState { state ->
                state.copy(installClaims = state.installClaims.filterNot { it.packageName == packageName })
            }
        } catch (failure: Exception) {
            cause.addSuppressed(failure)
            Log.w("ManagedApps", "could not clear the install claim of $packageName", failure)
        } finally {
            runtime.refreshVpnConfig()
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
 * Whether the persisted claim must survive a failure at [step].
 *
 * A failed row write means the install never started, so the claim is dropped. A failed install
 * keeps the claim when the request may have run or when there is no valid reply. A failed
 * correction runs after a successful install, so the next reconcile settles its claim.
 */
internal fun installClaimSurvives(step: InstallStep, code: ErrorCode): Boolean =
    when (step) {
        InstallStep.WRITE_ROW -> false
        InstallStep.INSTALL -> code == ErrorCode.PROTOCOL || InstallClaimPolicy.survives(code)
        InstallStep.CORRECT_ROW -> true
    }

/** Opens [file] read-only for a `callWithFile`, reporting an unreadable file as a request error. */
internal fun openForInstall(file: File): ParcelFileDescriptor =
    try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    } catch (failure: FileNotFoundException) {
        throw RpcException(
            ErrorCode.BAD_REQUEST,
            "cannot open ${file.name} for install: ${failure.describe()}",
            failure,
        )
    }

/** Opens every APK of one install; when one cannot be opened the earlier ones are closed again. */
internal fun openForInstall(files: List<File>): List<ParcelFileDescriptor> {
    val opened = mutableListOf<ParcelFileDescriptor>()
    try {
        files.forEach { opened += openForInstall(it) }
    } catch (failure: Exception) {
        for (descriptor in opened) {
            try {
                descriptor.close()
            } catch (closeFailure: Exception) {
                failure.addSuppressed(closeFailure)
            }
        }
        throw failure
    }
    return opened
}

/**
 * Process-local packages whose install the daemon may still be running. The hidden-app rewrite
 * reads it; it is neither persisted nor shown in the UI. Across a process death the persisted
 * `installClaims` carry the same information.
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
