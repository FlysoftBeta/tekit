package app.tekit.primary.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.tekit.BuildConfig
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.ipc.DaemonStreams
import app.tekit.primary.PrimaryState
import app.tekit.primary.apps.ApkStream
import app.tekit.primary.apps.MalformedApkException
import app.tekit.primary.apps.StreamedApk
import app.tekit.primary.apps.installRpcTimeout
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdateInstallReceipt
import app.tekit.protocol.describe
import app.tekit.state.UpdatePhase
import app.tekit.state.UpdateState
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The candidate's metadata and the fingerprint of its exact bytes. */
internal data class SelfApk(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val productVersion: String,
    val signature: String,
    val md5: String,
    val size: Long,
)

/** The installed `app.tekit` facts an installation-update candidate must match. */
internal data class InstalledSelf(
    val versionCode: Long,
    val productVersion: String,
    val signature: String,
)

/** Checks the package, Android version code, product version and signer against Primary. */
internal object SelfUpdatePolicy {
    fun isValidProductVersion(value: String): Boolean = STABLE_PRODUCT_VERSION.matches(value)

    fun validate(candidate: SelfApk, installed: InstalledSelf) {
        if (candidate.packageName != Endpoints.APP_PACKAGE) {
            throw IllegalArgumentException(
                "update must be ${Endpoints.APP_PACKAGE}, got ${candidate.packageName}",
            )
        }
        if (candidate.versionCode < installed.versionCode) {
            throw IllegalArgumentException(
                "update Android version code ${candidate.versionCode} is lower than the installed " +
                    "${installed.versionCode}",
            )
        }
        require(candidate.versionCode == BuildConfig.VERSION_CODE && candidate.versionName == BuildConfig.VERSION_NAME) {
            "update requires Android versionCode ${BuildConfig.VERSION_CODE} and versionName ${BuildConfig.VERSION_NAME}"
        }
        if (!candidate.signature.equals(installed.signature, ignoreCase = true)) {
            throw IllegalArgumentException(
                "update signature ${candidate.signature} does not match the installed " +
                    "${installed.signature}",
            )
        }
        val candidateVersion = parseProductVersion(candidate.productVersion)
        val installedVersion = parseProductVersion(installed.productVersion)
        if (candidateVersion < installedVersion) {
            throw IllegalArgumentException(
                "update product version ${candidate.productVersion} is lower than the installed " +
                    "${installed.productVersion}",
            )
        }
    }

    private fun parseProductVersion(value: String): ProductVersion {
        val match = requireNotNull(STABLE_PRODUCT_VERSION.matchEntire(value)) {
            "invalid Tekit product version $value; expected major.minor.patch"
        }
        val (major, minor, patch) = match.destructured
        return ProductVersion(major.toBigInteger(), minor.toBigInteger(), patch.toBigInteger())
    }

    private data class ProductVersion(val major: BigInteger, val minor: BigInteger, val patch: BigInteger) :
        Comparable<ProductVersion> {
        override fun compareTo(other: ProductVersion): Int =
            compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
    }

    private val STABLE_PRODUCT_VERSION = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
}

internal fun UpdateInstallReceipt.requireInstalledTarget(targetVersionCode: Int, targetMd5: String) {
    if (versionCode != targetVersionCode || !md5.equals(targetMd5, ignoreCase = true)) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "更新回执无效。守护进程返回 Android 版本代码 $versionCode、APK 校验值 $md5，" +
                "预期 Android 版本代码 $targetVersionCode、APK 校验值 $targetMd5",
        )
    }
}

/** An invalid response may arrive after installation takes effect. */
private val ErrorCode.updateInstallUnconfirmed: Boolean
    get() = mayHaveExecuted || this == ErrorCode.PROTOCOL

internal sealed interface SelfUpdateCompletion {
    data object Completed : SelfUpdateCompletion

    data class Failed(val failure: Exception) : SelfUpdateCompletion {
        val unconfirmed = failure is RpcException && failure.code.updateInstallUnconfirmed
    }
}

/**
 * Updates the existing Primary through one `update.install` call.
 * A successful update schedules a daemon restart from Primary's installed APK.
 * Primary records `INSTALLING` before the binder call, so the replacement of its own process still
 * leaves a recovery point. Primary confirms the running product version, installed Android version
 * code and base APK digest against the target.
 * A request that may have executed keeps `INSTALLING` for that recovery.
 *
 * The candidate comes from the composite release package, and no APK is written to a file.
 * [installPackage] reads `tekit/update/tekit.apk` from the whole `tar.zst` or its user-selected
 * volumes twice. The first pass checks the APK's package, versions and signer against Primary.
 * The second pass streams the same entry to the daemon, which checks its MD5 and size.
 */
internal class SelfUpdate(
    private val context: Context,
    private val record: PrimaryState,
    scope: CoroutineScope,
    private val readyDaemonClient: () -> DaemonClient,
    reportError: (String) -> Unit,
) {
    /** Serializes updates: the persisted phase belongs to one run. */
    private val operationLock = Mutex()
    private val recovery = UpdateRecovery(
        record,
        scope,
        BuildConfig.PRODUCT_VERSION,
        ::installedApk,
        reportError,
    )

    fun recover() {
        recovery.recover()
    }

    /**
     * Installs from [file], the composite update package or its first volume.
     * [nextVolume] supplies each additional volume when requested.
     * The current update phase is published through Primary's product record.
     */
    suspend fun applyPackage(
        file: File,
        nextVolume: suspend (number: Int) -> File,
    ): SelfUpdateCompletion = operationLock.withLock {
        try {
            val daemon = readyDaemonClient()
            installPackage(file, nextVolume, daemon)
            SelfUpdateCompletion.Completed
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val result = SelfUpdateCompletion.Failed(failure)
            if (result.unconfirmed) recover()
            result
        }
    }

    /**
     * Installs the APK of [packageFile] for Primary.
     *
     * [packageFile] is the whole `*.tar.zst` or its first volume (`.00`). When the zstd stream
     * crosses a volume boundary, [nextVolume] is called with the 1-based number of the volume to
     * read next (2 is `.01`) and must return the file the user picked for it; the second pass reads
     * the same picked files again without asking.
     *
     * [timeoutMs] is the daemon's single install timeout. The record is saved before dispatch.
     * A successful receipt moves it from `INSTALLING` to `INSTALLED` until readback confirms it.
     */
    private suspend fun installPackage(
        packageFile: File,
        nextVolume: suspend (number: Int) -> File,
        daemon: DaemonClient,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ) {
        val volumes = mutableListOf<File>()
        val apk = withContext(Dispatchers.IO) {
            val streamed = UpdatePackage.readApk(
                packageFile,
                nextVolume = { number ->
                    runBlocking { nextVolume(number) }.also { volumes += it }
                },
            ) { input ->
                try {
                    ApkStream.read(input, maxBytes = UpdatePackage.MAX_APK_BYTES, readTekitVersion = true)
                } catch (failure: MalformedApkException) {
                    throw IllegalArgumentException(
                        "${UpdatePackage.APK_ENTRY} is not a readable APK: ${failure.message}",
                        failure,
                    )
                }
            }
            candidate(streamed).also { SelfUpdatePolicy.validate(it, installedSelf(context)) }
        }
        val pending = UpdateState(
            phase = UpdatePhase.INSTALLING,
            targetVersionCode = apk.versionCode,
            targetMd5 = apk.md5,
            startedAt = System.currentTimeMillis(),
            targetProductVersion = apk.productVersion,
        )
        record.persist { it.copy(update = pending) }
        val receipt = callInstall(daemon, apk, pending, timeoutMs) { sink ->
            UpdatePackage.readApk(
                packageFile,
                nextVolume = { number ->
                    volumes.getOrNull(number - 2)
                        ?: throw IOException("volume $number was not picked in the first pass")
                },
            ) { input -> input.copyTo(sink) }
        }
        receipt.requireInstalledTarget(pending.targetVersionCode, pending.targetMd5)
        record.withStateLock {
            if (record.state.update == pending) {
                saveOutcome(pending.copy(phase = UpdatePhase.INSTALLED))
            }
        }
        recover()
    }

    /** The facts of the APK read from the package; any missing one refuses the candidate. */
    private fun candidate(streamed: StreamedApk): SelfApk {
        val manifest = streamed.manifest
        if (manifest.split != null) {
            throw IllegalArgumentException("${UpdatePackage.APK_ENTRY} is the split ${manifest.split}")
        }
        val code = manifest.versionCode
        require(code != null && code in 1L..Int.MAX_VALUE.toLong()) {
            "${UpdatePackage.APK_ENTRY} has no valid Android versionCode"
        }
        return SelfApk(
            packageName = manifest.packageName,
            versionCode = code.toInt(),
            versionName = manifest.versionName ?: code.toString(),
            productVersion = requireNotNull(streamed.productVersion) {
                "${UpdatePackage.APK_ENTRY} has no Tekit product version"
            },
            signature = streamed.signature
                ?: throw IllegalArgumentException("${UpdatePackage.APK_ENTRY} has no signing certificate"),
            md5 = streamed.md5,
            size = streamed.size,
        )
    }

    private suspend fun callInstall(
        daemon: DaemonClient,
        apk: SelfApk,
        pending: UpdateState,
        timeoutMs: Long,
        write: (OutputStream) -> Unit,
    ): UpdateInstallReceipt =
        try {
            DaemonStreams.stream(listOf(write)) { descriptors ->
                daemon.callWithFile(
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
        } catch (failure: CancellationException) {
            // The daemon may still be installing; recovery checks the installed APK.
            recover()
            throw failure
        } catch (failure: Exception) {
            val rpcFailure = when (failure) {
                is RpcException -> failure
                is DaemonStreamWriteException ->
                    if (failure.inputRejected) null else failure.callFailure as? RpcException
                else -> null
            }
            if (rpcFailure != null && rpcFailure.code.updateInstallUnconfirmed) {
                if (rpcFailure === failure) throw failure
                throw RpcException(rpcFailure.code, rpcFailure.describe(), failure)
            }
            markFailed(pending, failure.describe())
            throw failure
        }

    private fun markFailed(pending: UpdateState, detail: String) {
        record.withStateLock {
            if (record.state.update == pending) {
                saveOutcome(pending.copy(phase = UpdatePhase.FAILED, detail = detail))
            }
        }
    }

    private fun saveOutcome(update: UpdateState) {
        try {
            record.persist { it.copy(update = update) }
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not persist update phase ${update.phase}: ${failure.describe()}", failure)
        }
    }

    /** Reads the version and base APK path from the current package manager record. */
    private fun installedApk(): UpdateRecovery.InstalledApk? =
        installedPackageInfo(context, flags = 0)?.let { info ->
            val base = info.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let(::File)
            UpdateRecovery.InstalledApk(info.longVersionCode, base)
        }

    @Suppress("DEPRECATION")
    private fun installedSelf(context: Context): InstalledSelf {
        val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
        val info = installedPackageInfo(context, flags)
            ?: throw IllegalStateException("cannot read the installed ${Endpoints.APP_PACKAGE}")
        return InstalledSelf(
            versionCode = info.longVersionCode,
            productVersion = BuildConfig.PRODUCT_VERSION,
            signature =
                signatureMd5(info)
                    ?: throw IllegalStateException(
                        "the installed ${Endpoints.APP_PACKAGE} has no signing certificate",
                    ),
        )
    }

    @Suppress("DEPRECATION")
    private fun installedPackageInfo(context: Context, flags: Int): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    Endpoints.APP_PACKAGE,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                context.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, flags)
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

    companion object {
        /** The daemon's install budget for the Primary APK. */
        const val DEFAULT_TIMEOUT_MS = 600_000L

        private const val TAG = "SelfUpdate"
    }
}
