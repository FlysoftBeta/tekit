package app.tekit

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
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
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The facts of one candidate self-update APK, read from the release package.
 *
 * [md5] and [size] describe exactly the APK's bytes; the daemon writes them into tekit's own
 * catalogue row and installs the streamed APK only when its bytes match them.
 */
data class SelfApk(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val signature: String,
    val md5: String,
    val size: Long,
)

/**
 * The next volume the user must pick: [number] is 1-based (2 is `.01`); [directory] is the folder
 * of the first selected file.
 */
internal data class VolumeRequest(val number: Int, val directory: File?)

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
 * Only the installed version proves a completed install; a lost reply does not. An `INSTALLING`
 * record stays open for [SETTLE_GRACE_MS] because a live daemon may still be installing it (the
 * daemon's own install timeout is [SelfUpdate.DEFAULT_TIMEOUT_MS]); only after that deadline is it
 * recorded as failed. A success that lands later still turns a premature `FAILED` back into
 * `COMPLETE`, so the record never claims a permanently failed update that actually installed.
 */
internal object UpdateRecovery {
    /** The daemon's install timeout plus a reply grace period. */
    const val SETTLE_GRACE_MS: Long = SelfUpdate.DEFAULT_TIMEOUT_MS + 60_000L

    fun settle(
        current: UpdateState,
        installedVersionCode: Int,
        now: Long,
    ): UpdateState? =
        when (current.phase) {
            UpdatePhase.INSTALLING -> when {
                current.targetVersionCode > 0 &&
                    installedVersionCode >= current.targetVersionCode ->
                    current.copy(phase = UpdatePhase.COMPLETE, detail = null)
                current.startedAt > 0 && now - current.startedAt >= SETTLE_GRACE_MS ->
                    current.copy(
                        phase = UpdatePhase.FAILED,
                        detail =
                            "更新超时：已安装版本 $installedVersionCode，" +
                                "低于更新目标 ${current.targetVersionCode}",
                    )
                else -> null
            }
            UpdatePhase.INSTALLED -> current.copy(phase = UpdatePhase.COMPLETE)
            // The daemon may have finished the install after the deadline; never keep a stale failure.
            UpdatePhase.FAILED -> when {
                current.targetVersionCode > 0 &&
                    installedVersionCode >= current.targetVersionCode ->
                    current.copy(phase = UpdatePhase.COMPLETE, detail = null)
                else -> null
            }
            UpdatePhase.IDLE, UpdatePhase.COMPLETE -> null
        }
}

/**
 * Self update is the App replacing its own APK through `update.install`.
 *
 * The App records `INSTALLING` before the binder call, so a process death caused by the package
 * replacement still leaves a recovery point: the next start compares the target version with the
 * installed one. A failure whose request may have executed keeps `INSTALLING` for that recovery;
 * only a definite failure is recorded as `FAILED`.
 *
 * The candidate comes from the composite release package, and no APK is written to a file.
 * [installPackage] reads `tekit/update/tekit.apk` from the whole `tar.zst` or its user-selected
 * volumes twice: the first pass reads the APK's package, version, signer, MD5 and size and checks
 * them against the installed App; the second pass streams the same entry through a pipe to the
 * daemon, which commits only bytes with that MD5 and size.
 */
object SelfUpdate {
    const val DEFAULT_TIMEOUT_MS = 600_000L

    private const val TAG = "SelfUpdate"

    /** Serializes self updates: the persisted phase belongs to one run. */
    private val operationLock = Mutex()

    /** The installed `app.tekit` version code, or 0 when PackageManager cannot read it. */
    fun installedVersionCode(context: Context): Int =
        installedPackageInfo(context, Endpoints.APP_PACKAGE)?.let(::versionCodeOf) ?: 0

    /**
     * Installs the APK of [packageFile] as the new `app.tekit` and returns the daemon's status.
     *
     * [packageFile] is the whole `*.tar.zst` or its first volume (`.00`). When the zstd stream
     * crosses a volume boundary, [nextVolume] is called with the 1-based number of the volume to
     * read next (2 is `.01`) and must return the file the user picked for it; the second pass reads
     * the same picked files again without asking.
     *
     * `INSTALLING` is persisted before the daemon is called; the daemon reply moves it to
     * `INSTALLED`. A request that may have executed keeps `INSTALLING`, and a definite failure
     * records `FAILED` and is rethrown. The persisted record is the recovery point when the package
     * replacement kills this process.
     */
    suspend fun installPackage(
        context: Context,
        runtime: ProductRuntime,
        packageFile: File,
        nextVolume: suspend (number: Int) -> File,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): UpdateStatus =
        operationLock.withLock {
            val volumes = mutableListOf<File>()
            val apk = withContext(Dispatchers.IO) {
                val streamed = UpdatePackage.readApk(
                    packageFile,
                    nextVolume = { number ->
                        runBlocking { nextVolume(number) }.also { volumes += it }
                    },
                ) { input ->
                    try {
                        ApkStream.read(input, maxBytes = UpdatePackage.MAX_APK_BYTES)
                    } catch (failure: MalformedApkException) {
                        throw IllegalArgumentException(
                            "${UpdatePackage.APK_ENTRY} is not a readable APK: ${failure.message}",
                            failure,
                        )
                    }
                }
                candidate(streamed).also { SelfUpdatePolicy.validate(it, installedSelf(context)) }
            }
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
            val status = callInstall(runtime, apk, timeoutMs) { sink ->
                UpdatePackage.readApk(
                    packageFile,
                    nextVolume = { number ->
                        volumes.getOrNull(number - 2)
                            ?: throw IOException("volume $number was not picked in the first pass")
                    },
                ) { input -> input.copyTo(sink) }
            }
            persistInstalled(runtime)
            status
        }

    /** The facts of the APK read from the package; any missing one refuses the candidate. */
    private fun candidate(streamed: StreamedApk): SelfApk {
        val manifest = streamed.manifest
        if (manifest.split != null) {
            throw IllegalArgumentException("${UpdatePackage.APK_ENTRY} is the split ${manifest.split}")
        }
        val code = manifest.versionCode
            ?: throw IllegalArgumentException("${UpdatePackage.APK_ENTRY} has no versionCode")
        val versionCode = code.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return SelfApk(
            packageName = manifest.packageName,
            versionCode = versionCode,
            versionName = manifest.versionName ?: versionCode.toString(),
            signature = streamed.signature
                ?: throw IllegalArgumentException("${UpdatePackage.APK_ENTRY} has no signing certificate"),
            md5 = streamed.md5,
            size = streamed.size,
        )
    }

    private suspend fun callInstall(
        runtime: ProductRuntime,
        apk: SelfApk,
        timeoutMs: Long,
        write: (OutputStream) -> Unit,
    ): UpdateStatus =
        try {
            DaemonStreams.stream(listOf(write)) { descriptors ->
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
                    descriptors.single(),
                    installRpcTimeout(timeoutMs),
                )
            }
        } catch (failure: RpcException) {
            if (!failure.code.mayHaveExecuted) {
                markFailed(runtime, failure.describe())
            }
            throw failure
        } catch (failure: CancellationException) {
            // The daemon may still be installing; INSTALLING is settled from the installed version.
            throw failure
        } catch (failure: Exception) {
            markFailed(runtime, failure.describe())
            throw failure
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

    private fun versionCodeOf(info: PackageInfo): Int =
        info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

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

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
