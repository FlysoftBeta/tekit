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
import app.tekit.vpn.AppStateStore
import java.io.File
import java.io.IOException

internal data class LocalApk(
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

/** The user-imported APK catalog under device-protected `files/local-catalog`; file names are the APK MD5. */
internal class LocalCatalog(private val context: Context) {
    private val storage = context.createDeviceProtectedStorageContext()
    private val directory: File get() = storage.filesDir.resolve(DIRECTORY)

    /** Blocking; call on an IO dispatcher. Files that no longer parse are skipped. */
    fun list(): List<LocalApk> {
        val files = try {
            directory.listFiles { file -> file.isFile && file.name.endsWith(".apk", ignoreCase = true) }
        } catch (failure: SecurityException) {
            Log.w(TAG, "Could not list the local APK catalog", failure)
            null
        } ?: return emptyList()
        return files.mapNotNull { file ->
            try {
                read(file, file.nameWithoutExtension.lowercase())
            } catch (failure: Exception) {
                Log.w(TAG, "Skipping ${file.name}: ${failure.message}")
                null
            }
        }.sortedBy { it.name.lowercase() }
    }

    /** Blocking; copies [file] into the catalog and returns its parsed metadata. */
    fun import(file: File): LocalApk {
        directory.mkdirs()
        val md5 = md5Hex(file)
        val target = directory.resolve("$md5.apk")
        if (!target.isFile) {
            val temp = File.createTempFile("import", ".tmp", directory)
            try {
                file.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
                if (!temp.renameTo(target)) {
                    target.delete()
                    if (!temp.renameTo(target)) {
                        throw RpcException(ErrorCode.IO_ERROR, "cannot store the APK")
                    }
                }
            } finally {
                temp.delete()
            }
        }
        return read(target, md5)
    }

    /** Blocking; copies a content URI into the catalog through a cache file. */
    fun import(uri: Uri): LocalApk {
        directory.mkdirs()
        val temp = File.createTempFile("import", ".tmp", directory)
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw RpcException(ErrorCode.IO_ERROR, "cannot open the APK URI")
            input.use { source -> temp.outputStream().use { sink -> source.copyTo(sink) } }
            return import(temp)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "cannot copy the APK: ${failure.message}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "cannot read the APK: ${failure.message}", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "cannot parse the APK: ${failure.message}", failure)
        } finally {
            temp.delete()
        }
    }

    /** Blocking; makes the APK available to the VPN at `files/apps/<md5>.apk`. */
    fun copyToApkDir(md5: String): File {
        val source = directory.resolve("$md5.apk")
        if (!source.isFile) throw RpcException(ErrorCode.NOT_FOUND, "local APK $md5 is missing")
        val targetDirectory = AppStateStore.apkDir(context)
        targetDirectory.mkdirs()
        val target = targetDirectory.resolve("$md5.apk")
        if (target.isFile && target.length() == source.length()) return target
        val temp = targetDirectory.resolve("$md5.apk.tmp")
        try {
            source.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            if (md5Hex(temp) != md5) throw RpcException(ErrorCode.IO_ERROR, "local APK $md5 changed on disk")
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) throw RpcException(ErrorCode.IO_ERROR, "cannot store the APK")
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "cannot copy the APK: ${failure.message}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "cannot copy the APK: ${failure.message}", failure)
        } finally {
            temp.delete()
        }
        return target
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
                packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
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
        const val TAG = "LocalCatalog"
        const val DIRECTORY = "local-catalog"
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
