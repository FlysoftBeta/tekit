package app.tekit

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.io.InputStream

/** A user-picked APK staged in the cache for one install; [LocalApkStager.discard] deletes [file]. */
internal data class LocalApk(
    val file: File,
    val packageName: String,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val md5: String,
    /** Hex MD5 of the signing certificate DER, or null when the APK has no readable signature. */
    val signature: String?,
    val icon: ImageBitmap?,
)

/** Copies a picked APK into `cache/local-apk` so it can be parsed and installed, then discarded. */
internal class LocalApkStager(private val context: Context) {
    private val directory: File get() = context.cacheDir.resolve(DIRECTORY)

    /** Blocking; stages a copy of [file]. */
    fun stage(file: File): LocalApk = stage { file.inputStream() }

    /** Blocking; stages a copy of a content URI. */
    fun stage(uri: Uri): LocalApk = stage {
        context.contentResolver.openInputStream(uri)
            ?: throw RpcException(ErrorCode.IO_ERROR, "cannot open the APK URI")
    }

    /** Deletes the staged copy; the single release point of a [LocalApk]. */
    fun discard(apk: LocalApk) {
        if (!apk.file.delete() && apk.file.exists()) {
            Log.w(TAG, "could not remove ${apk.file.absolutePath}")
        }
    }

    private fun stage(open: () -> InputStream): LocalApk {
        directory.mkdirs()
        val temp = File.createTempFile("stage", ".apk", directory)
        try {
            open().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            return read(temp, md5Hex(temp))
        } catch (failure: Exception) {
            temp.delete()
            throw when (failure) {
                is RpcException -> failure
                is IOException -> RpcException(ErrorCode.IO_ERROR, "cannot copy the APK: ${failure.describe()}", failure)
                is SecurityException ->
                    RpcException(ErrorCode.PERMISSION_DENIED, "cannot read the APK: ${failure.describe()}", failure)
                else -> RpcException(ErrorCode.INTERNAL, "cannot parse the APK: ${failure.describe()}", failure)
            }
        }
    }

    private fun read(file: File, md5: String): LocalApk {
        if (!file.isFile) throw RpcException(ErrorCode.NOT_FOUND, "APK $md5 is missing")
        val packageManager = context.packageManager
        val info = archiveInfo(packageManager, file)
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "not an APK: ${file.name}")
        val application = info.applicationInfo
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "APK ${file.name} has no application")
        application.sourceDir = file.absolutePath
        application.publicSourceDir = file.absolutePath
        val name = try {
            packageManager.getApplicationLabel(application).toString().takeIf { it.isNotBlank() }
        } catch (failure: Exception) {
            Log.w(TAG, "Could not read the label of ${file.name}", failure)
            null
        } ?: info.packageName
        val icon = try {
            packageManager.getApplicationIcon(application).toImageBitmap()
        } catch (failure: Exception) {
            Log.w(TAG, "Could not read the icon of ${file.name}", failure)
            null
        }
        return LocalApk(
            file = file,
            packageName = info.packageName,
            name = name,
            versionCode = info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            versionName = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString(),
            size = file.length(),
            md5 = md5,
            signature = signingCertificateMd5(info),
            icon = icon,
        )
    }

    @Suppress("DEPRECATION")
    private fun archiveInfo(packageManager: PackageManager, file: File): PackageInfo? {
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(
                    file.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } else {
                // Android 9 only collects archive certificates for GET_SIGNATURES; signingInfo stays null without it.
                packageManager.getPackageArchiveInfo(
                    file.absolutePath,
                    PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES,
                )
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not parse ${file.name}", failure)
            null
        }
        return info
    }

    private fun signingCertificateMd5(info: PackageInfo): String? {
        return try {
            val signing = info.signingInfo ?: return null
            val certificate = signing.apkContentsSigners?.firstOrNull()
                ?: signing.signingCertificateHistory?.firstOrNull()
                ?: return null
            md5Hex(certificate.toByteArray())
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not read the signing certificate of ${info.packageName}", failure)
            null
        }
    }

    private companion object {
        const val TAG = "LocalApk"
        const val DIRECTORY = "local-apk"
    }
}

/** Renders any drawable into a Compose bitmap so installed and packaged icons look the same. */
internal fun Drawable.toImageBitmap(): ImageBitmap {
    if (this is BitmapDrawable) return bitmap.asImageBitmap()
    val width = intrinsicWidth.takeIf { it > 0 } ?: 96
    val height = intrinsicHeight.takeIf { it > 0 } ?: 96
    val bitmap = createBitmap(width, height)
    setBounds(0, 0, width, height)
    draw(Canvas(bitmap))
    return bitmap.asImageBitmap()
}
