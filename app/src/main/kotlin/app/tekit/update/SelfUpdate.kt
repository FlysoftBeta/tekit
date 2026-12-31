package app.tekit.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.ProductRuntime
import app.tekit.catalog.OwnedApps
import app.tekit.install.installRpcTimeout
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import app.tekit.state.UpdateState
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * The facts of one candidate self-update APK, read from the chosen file.
 *
 * [md5] and [size] describe exactly [file]; the daemon writes them into tekit's own catalogue row
 * and the installer checks the streamed APK against the metadata.
 */
data class SelfApk(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
    val file: File,
)

/** The installed `app.tekit` facts a self-update candidate must match. */
internal data class InstalledSelf(
    val versionCode: Int,
    val signature: String,
)

/**
 * The package, version and signing checks of one self-update candidate.
 *
 * A candidate may replace the installed App only when it is the same package, does not downgrade it
 * and is signed with the same certificate: the daemon installs it as `app.tekit`, so a wrong APK
 * would replace the App with another build instead of failing loudly.
 */
internal object SelfUpdatePolicy {
    fun validate(candidate: SelfApk, installed: InstalledSelf) {
        if (candidate.packageName != Endpoints.APP_PACKAGE) {
            throw IllegalArgumentException(
                "self update must be ${Endpoints.APP_PACKAGE}, got ${candidate.packageName}",
            )
        }
        if (candidate.versionCode < installed.versionCode) {
            throw IllegalArgumentException(
                "self update version ${candidate.versionCode} is lower than the installed " +
                    "${installed.versionCode}",
            )
        }
        if (!candidate.signature.equals(installed.signature, ignoreCase = true)) {
            throw IllegalArgumentException(
                "self update signature ${candidate.signature} does not match the installed " +
                    "${installed.signature}",
            )
        }
    }
}

/**
 * The state a persisted update settles into.
 *
 * The installed version and, for a same-version replacement, the APK digest settle a lost reply.
 * An `INSTALLING`
 * record stays open for [SETTLE_GRACE_MS] because a live daemon may still be installing it (the
 * daemon's own install timeout is [SelfUpdate.DEFAULT_TIMEOUT_MS]); only after that deadline is it
 * recorded as failed. A success that lands later still turns a premature `FAILED` back into
 * `COMPLETE`, so the record never claims a permanently failed update that actually installed.
 */
internal object UpdateRecovery {
    /** The daemon's install timeout plus a reply grace period. */
    const val SETTLE_GRACE_MS: Long = SelfUpdate.DEFAULT_TIMEOUT_MS + 60_000L

    /** Time until the next check for a dated, unfinished install. */
    fun settleDelay(current: UpdateState, now: Long): Long? {
        if (current.phase != UpdatePhase.INSTALLING || current.startedAt <= 0L) return null
        return (SETTLE_GRACE_MS - (now - current.startedAt)).takeIf { it > 0L }
    }

    fun settle(
        current: UpdateState,
        installedVersionCode: Int,
        now: Long,
        installedMd5: () -> String? = { null },
    ): UpdateState? =
        when (current.phase) {
            UpdatePhase.INSTALLING -> when {
                matchesTarget(current, installedVersionCode, installedMd5) ->
                    current.copy(phase = UpdatePhase.COMPLETE, detail = null)
                current.startedAt > 0 && now - current.startedAt >= SETTLE_GRACE_MS ->
                    current.copy(
                        phase = UpdatePhase.FAILED,
                        detail =
                            "更新超时：已安装版本 $installedVersionCode，" +
                                "未确认安装目标 APK（版本 ${current.targetVersionCode}）",
                    )
                else -> null
            }
            UpdatePhase.INSTALLED -> current.copy(phase = UpdatePhase.COMPLETE)
            // The daemon may have finished the install after the deadline; never keep a stale failure.
            UpdatePhase.FAILED -> current.takeIf { matchesTarget(it, installedVersionCode, installedMd5) }
                ?.copy(phase = UpdatePhase.COMPLETE, detail = null)
            UpdatePhase.IDLE, UpdatePhase.COMPLETE -> null
        }

    private fun matchesTarget(current: UpdateState, installedVersion: Int, installedMd5: () -> String?): Boolean =
        current.targetVersionCode > 0 && (
            installedVersion > current.targetVersionCode ||
                installedVersion == current.targetVersionCode &&
                (current.targetMd5.isBlank() || current.targetMd5.equals(installedMd5(), ignoreCase = true))
            )
}

/**
 * Self update is the App replacing its own APK through `update.install`.
 *
 * The App records `INSTALLING` before the binder call, so a process death caused by the package
 * replacement still leaves a recovery point: the next start compares the target version with the
 * installed one. A failure whose request may have executed keeps `INSTALLING` for that recovery;
 * only a definite failure is recorded as `FAILED`.
 *
 * The candidate comes from the composite release package: [installPackage] extracts
 * `tekit/update/tekit.apk` from the whole `tar.zst` or its user-selected volumes, then [install]
 * validates that APK and copies it to a private cache file. The APK travels as one read descriptor
 * so the bytes that were validated are the bytes the daemon reads; the copies are removed in
 * `finally` (a process killed by the replacement leaves them to the system cache cleanup).
 */
object SelfUpdate {
    const val DEFAULT_TIMEOUT_MS = 600_000L

    private const val TAG = "SelfUpdate"

    /**
     * Reads [file] as a candidate and validates it against the installed App.
     *
     * @throws IllegalArgumentException when the file is not an APK, is not `app.tekit`, has a lower
     *   version than the installed one, or has no/different signing certificate.
     */
    fun inspect(context: Context, file: File): SelfApk {
        if (!file.isFile) {
            throw IllegalArgumentException("${file.path} is not a readable file")
        }
        val packageManager = context.packageManager
        val info = archiveInfo(packageManager, file)
            ?: throw IllegalArgumentException("cannot read an APK from ${file.path}")
        val packageName = info.packageName
        if (packageName.isNullOrBlank()) {
            throw IllegalArgumentException("${file.path} has no package name")
        }
        val versionCode = versionCodeOf(info)
        val signature = signatureMd5(info)
            ?: throw IllegalArgumentException("${file.path} has no signing certificate")
        val apk =
            SelfApk(
                packageName = packageName,
                versionCode = versionCode,
                versionName = info.versionName?.takeIf { it.isNotBlank() } ?: versionCode.toString(),
                signature = signature,
                md5 = md5Hex(file),
                size = file.length(),
                file = file,
            )
        SelfUpdatePolicy.validate(apk, installedSelf(context))
        return apk
    }

    /** The installed `app.tekit` version code, or 0 when PackageManager cannot read it. */
    fun installedVersionCode(context: Context): Int =
        installedPackageInfo(context, Endpoints.APP_PACKAGE)?.let(::versionCodeOf) ?: 0

    internal fun installedApkMd5(context: Context): String? {
        val sourceDir = installedPackageInfo(context, Endpoints.APP_PACKAGE)?.applicationInfo?.sourceDir
            ?: return null
        return try {
            md5Hex(File(sourceDir))
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Installs [file] as the new `app.tekit`.
     *
     * `INSTALLING` is persisted before the daemon is called; the daemon reply moves it to
     * `INSTALLED`. A request that may have executed keeps `INSTALLING`, and a definite failure
     * records `FAILED` and is rethrown. The persisted record is the recovery point when the package
     * replacement kills this process.
     */
    suspend fun install(
        context: Context,
        runtime: ProductRuntime,
        file: File,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UpdateStatus =
        runtime.withPackageMutation {
            val apk = inspect(context, file)
            val cached = copyToCache(context, apk)
            try {
                runtime.persistState { state ->
                    state.copy(
                        update =
                            UpdateState(
                                phase = UpdatePhase.INSTALLING,
                                targetVersionCode = apk.versionCode,
                                targetMd5 = apk.md5,
                                startedAt = System.currentTimeMillis(),
                            ),
                    )
                }
                val status = callInstall(runtime, cached, apk, timeoutMs)
                persistInstalled(runtime)
                status
            } finally {
                cached.delete()
            }
        }

    /**
     * Installs the APK from [packageFile] and returns the daemon's status.
     *
     * [packageFile] is the whole `*.tar.zst` or its first volume (`.00`). When the zstd stream
     * crosses a volume boundary, [nextVolume] is called with the 1-based number of the volume to
     * read next (2 is `.01`) and must return the file the user picked for it. [SelfUpdate.install]
     * performs the package, version and signature checks and the daemon call; the extracted APK is
     * deleted in `finally`.
     */
    suspend fun installPackage(
        context: Context,
        runtime: ProductRuntime,
        packageFile: File,
        nextVolume: suspend (number: Int) -> File,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UpdateStatus {
        val apk = withContext(Dispatchers.IO) {
            val extraction = coroutineContext[Job] ?: error("Update extraction requires a coroutine job")
            UpdatePackage.extractApk(context, packageFile) { number ->
                runBlocking(extraction) { nextVolume(number) }
            }
        }
        return try {
            install(context, runtime, apk, timeoutMs)
        } finally {
            apk.delete()
        }
    }

    private suspend fun callInstall(
        runtime: ProductRuntime,
        file: File,
        apk: SelfApk,
        timeoutMs: Long,
    ): UpdateStatus {
        val descriptor =
            try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (failure: Exception) {
                markFailed(runtime, "无法打开更新文件：${failure.describe()}")
                throw failure
            }
        try {
            OwnedApps.writeSelfTarget(runtime, apk)
        } catch (failure: Exception) {
            runCatching { descriptor.close() }
            markFailed(runtime, "无法写入 tekit 的 MDM 行：${failure.describe()}")
            restoreSelfQuietly(runtime)
            throw failure
        }
        return try {
            runtime.daemonClient.callWithFile(
                Methods.UpdateInstall,
                UpdateInstallParams(
                    packageName = apk.packageName,
                    versionCode = apk.versionCode,
                    versionName = apk.versionName,
                    signature = apk.signature,
                    md5 = apk.md5,
                    size = apk.size,
                    timeoutMs = timeoutMs,
                ),
                descriptor,
                installRpcTimeout(timeoutMs),
            )
        } catch (failure: RpcException) {
            restoreSelfQuietly(runtime)
            if (!failure.code.mayHaveExecuted) {
                markFailed(runtime, failure.describe())
            }
            throw failure
        } catch (failure: CancellationException) {
            // The daemon may still be installing; INSTALLING is settled from the installed version.
            throw failure
        } catch (failure: Exception) {
            restoreSelfQuietly(runtime)
            markFailed(runtime, failure.describe())
            throw failure
        }
    }

    private suspend fun restoreSelfQuietly(runtime: ProductRuntime) {
        try {
            OwnedApps.restoreSelf(runtime)
        } catch (failure: Exception) {
            Log.w(TAG, "could not restore tekit's MDM row: ${failure.describe()}", failure)
        }
    }

    private fun persistInstalled(runtime: ProductRuntime) {
        try {
            runtime.persistState { state ->
                state.copy(
                    update = state.update.copy(phase = UpdatePhase.INSTALLED, detail = null),
                )
            }
        } catch (failure: RuntimeException) {
            // The daemon already reported success; the open INSTALLING record settles by version.
            Log.w(TAG, "could not persist the installed update state: ${failure.describe()}")
        }
    }

    private fun markFailed(runtime: ProductRuntime, detail: String) {
        try {
            runtime.persistState { state ->
                state.copy(
                    update = state.update.copy(phase = UpdatePhase.FAILED, detail = detail),
                )
            }
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not persist the failed update state: ${failure.describe()}", failure)
        }
    }

    private fun installedSelf(context: Context): InstalledSelf {
        val info = installedPackageInfo(context, Endpoints.APP_PACKAGE)
            ?: throw IllegalStateException("cannot read the installed ${Endpoints.APP_PACKAGE}")
        return InstalledSelf(
            versionCode = versionCodeOf(info),
            signature =
                signatureMd5(info)
                    ?: throw IllegalStateException(
                        "the installed ${Endpoints.APP_PACKAGE} has no signing certificate",
                    ),
        )
    }

    private fun copyToCache(context: Context, apk: SelfApk): File {
        val directory = File(context.cacheDir, "self-update")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("cannot create the self-update cache $directory")
        }
        val target = File(directory, "${apk.md5}.apk")
        try {
            apk.file.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (failure: IOException) {
            target.delete()
            throw failure
        }
        if (target.length() != apk.size || md5Hex(target) != apk.md5) {
            target.delete()
            throw IllegalArgumentException("${apk.file.path} changed while it was copied")
        }
        return target
    }

    private fun versionCodeOf(info: PackageInfo): Int =
        info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    @Suppress("DEPRECATION")
    private fun archiveInfo(packageManager: PackageManager, file: File): PackageInfo? {
        // API 28 collects archive signatures only through GET_SIGNATURES; 33+ takes a long flags
        // argument. Both flags are needed so the signer is available on every supported OS.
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
    private fun installedPackageInfo(context: Context, packageName: String): PackageInfo? {
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                context.packageManager.getPackageInfo(packageName, flags)
            }
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun signatureMd5(info: PackageInfo): String? {
        val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
            ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
            ?: info.signatures?.firstOrNull()
        return signer?.let { md5Hex(it.toByteArray()) }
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

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
