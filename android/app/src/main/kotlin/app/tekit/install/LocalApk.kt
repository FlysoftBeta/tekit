package app.tekit.install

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
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** One split APK of a bundle; [recommended] is the default selection for this device. */
internal data class LocalSplit(
    val file: File,
    val name: String,
    val kind: SplitKind,
    val size: Long,
    val recommended: Boolean,
)

/**
 * A user-picked APK or APK bundle (xapk, apks, apkm, …) staged in the cache for one install;
 * [LocalApkStager.discard] deletes [directory]. [base] and its metadata describe the base APK.
 */
internal data class LocalApk(
    val directory: File,
    val base: File,
    val packageName: String,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    /** Hex MD5 of the base APK. */
    val md5: String,
    /** Hex MD5 of the signing certificate DER, or null when the APK has no readable signature. */
    val signature: String?,
    val icon: ImageBitmap?,
    /** Empty for a plain APK. */
    val splits: List<LocalSplit>,
)

/**
 * Copies a picked file into `cache/local-apk/<id>/`, unpacks it when it is a bundle and reads the
 * base APK. A bundle is any zip of APKs: exactly one of them must be a base APK, every other one a
 * split of the same package. bundletool's `standalones/` variants are skipped.
 */
internal class LocalApkStager(private val context: Context) {
    private val root: File get() = context.cacheDir.resolve(DIRECTORY)

    /** Blocking; stages a copy of [file]. */
    fun stage(file: File): LocalApk = stage { file.inputStream() }

    /** Blocking; stages a copy of a content URI. */
    fun stage(uri: Uri): LocalApk = stage {
        context.contentResolver.openInputStream(uri)
            ?: throw RpcException(ErrorCode.IO_ERROR, "cannot open the APK URI")
    }

    /** Deletes the staged files; the single release point of a [LocalApk]. */
    fun discard(apk: LocalApk) {
        if (!apk.directory.deleteRecursively()) {
            Log.w(TAG, "could not remove ${apk.directory.absolutePath}")
        }
    }

    private fun stage(open: () -> InputStream): LocalApk {
        root.mkdirs()
        val directory = File.createTempFile("stage", "", root).also { it.delete() }
        if (!directory.mkdirs()) throw RpcException(ErrorCode.IO_ERROR, "cannot create $directory")
        try {
            val source = directory.resolve(SOURCE)
            open().use { input -> source.outputStream().use { output -> input.copyTo(output) } }
            return if (isPlainApk(source)) {
                val base = directory.resolve("base.apk")
                if (!source.renameTo(base)) throw RpcException(ErrorCode.IO_ERROR, "cannot stage the APK")
                read(directory, base, emptyList())
            } else {
                unpackBundle(directory, source)
            }
        } catch (failure: Exception) {
            directory.deleteRecursively()
            throw when (failure) {
                is RpcException -> failure
                is IOException -> RpcException(ErrorCode.IO_ERROR, "cannot copy the APK: ${failure.describe()}", failure)
                is SecurityException ->
                    RpcException(ErrorCode.PERMISSION_DENIED, "cannot read the APK: ${failure.describe()}", failure)
                else -> RpcException(ErrorCode.INTERNAL, "cannot parse the APK: ${failure.describe()}", failure)
            }
        }
    }

    private fun isPlainApk(file: File): Boolean = try {
        ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
    } catch (failure: ZipException) {
        throw RpcException(ErrorCode.BAD_REQUEST, "not an APK or APK bundle", failure)
    }

    private fun unpackBundle(directory: File, source: File): LocalApk {
        val apks = mutableListOf<Pair<File, ApkIdentity>>()
        ZipFile(source).use { zip ->
            val entries = zip.entries().toList().filter { entry ->
                !entry.isDirectory &&
                    entry.name.endsWith(".apk", ignoreCase = true) &&
                    entry.name.split('/').none { it.equals("standalones", ignoreCase = true) }
            }
            if (entries.isEmpty()) throw RpcException(ErrorCode.BAD_REQUEST, "the bundle contains no APK")
            for ((index, entry) in entries.withIndex()) {
                val file = directory.resolve("part$index.apk")
                zip.getInputStream(entry).use { input -> file.outputStream().use { input.copyTo(it) } }
                val identity = ApkManifest.read(file)
                    ?: throw RpcException(ErrorCode.BAD_REQUEST, "${entry.name} is not a readable APK")
                apks += file to identity
            }
        }
        source.delete()
        val bases = apks.filter { it.second.split == null }
        val base = bases.singleOrNull()
            ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                if (bases.isEmpty()) "the bundle has no base APK" else "the bundle has ${bases.size} base APKs",
            )
        val packageName = base.second.packageName
        val parts = apks.filter { it !== base }.map { (file, identity) ->
            if (identity.packageName != packageName) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "split ${identity.split} belongs to ${identity.packageName}, not $packageName",
                )
            }
            file to identity.split!!
        }
        return read(directory, base.first, SplitDefaults.classify(context, parts))
    }

    private fun read(directory: File, file: File, splits: List<LocalSplit>): LocalApk {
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
            directory = directory,
            base = file,
            packageName = info.packageName,
            name = name,
            versionCode = info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            versionName = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString(),
            md5 = md5Hex(file),
            signature = signingCertificateMd5(info),
            icon = icon,
            splits = splits,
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

    internal companion object {
        private const val TAG = "LocalApk"
        private const val DIRECTORY = "local-apk"
        private const val SOURCE = "source"

        /** What the file picker offers; the content decides how a file is installed. */
        fun isInstallable(name: String): Boolean =
            EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

        private val EXTENSIONS = listOf(".apk", ".apks", ".xapk", ".apkm")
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
