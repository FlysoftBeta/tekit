package app.tekit.primary.apps

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.security.MessageDigest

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

/** The checks of a managed install on facts read elsewhere; every refusal is a BAD_REQUEST. */
internal fun validateForInstall(local: LocalApk): LocalApk = local.also(::validate)

/** [inspectApk] plus the checks of a managed install; every refusal is a BAD_REQUEST. */
internal fun inspectForInstall(context: Context, file: File): LocalApk =
    try {
        inspectApk(context, file).also(::validate)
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

private fun inspectApk(context: Context, file: File): LocalApk {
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

internal fun md5Hex(file: File): String {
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
