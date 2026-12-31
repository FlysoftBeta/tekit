package app.tekit.install

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The App's rebuildable cache of installed base APK digests, per Android user. */
internal object InstalledApkDigests {
    private const val CACHE = "installed-apk-digests"

    fun read(context: Context, info: PackageInfo, source: File): InstalledApkDigest {
        val preferences = context.createDeviceProtectedStorageContext()
            .getSharedPreferences(CACHE, Context.MODE_PRIVATE)
        val cached = try {
            preferences.getString(info.packageName, null)
        } catch (_: ClassCastException) {
            null
        }
        return readInstalledApkDigest(source, info.longVersionCode, info.lastUpdateTime, cached) { record ->
            preferences.edit().putString(info.packageName, record).apply()
        }
    }

    /** Warms the cache from PackageManager after a confirmed package replacement. */
    fun refresh(context: Context, packageName: String) {
        try {
            val info = installedApkInfo(context, packageName, includeHidden = true)
            val source = info.applicationInfo?.sourceDir ?: return
            read(context, info, File(source))
        } catch (failure: Exception) {
            Log.w("InstalledApkDigests", "could not cache the installed APK for $packageName", failure)
        }
    }
}

internal data class InstalledApkDigest(val size: Long, val md5: String)

internal fun readInstalledApkDigest(
    source: File,
    versionCode: Long,
    lastUpdateTime: Long,
    cached: String?,
    save: (String) -> Unit,
): InstalledApkDigest {
    fun key(): InstalledApkKey {
        if (!source.isFile) throw IOException("the installed APK is missing at $source")
        return InstalledApkKey(source.path, versionCode, lastUpdateTime, source.length(), source.lastModified())
    }

    val identity = key()
    val record = try {
        cached?.let { Json.decodeFromString<CachedApkDigest>(it) }
    } catch (_: IllegalArgumentException) {
        null
    }
    if (record?.key == identity && record.md5.matches(MD5_HEX)) {
        return InstalledApkDigest(identity.size, record.md5)
    }

    val md5 = apkMd5(source)
    if (key() != identity) throw IOException("the installed APK changed while reading $source")
    save(Json.encodeToString(CachedApkDigest.serializer(), CachedApkDigest(identity, md5)))
    return InstalledApkDigest(identity.size, md5)
}

private val MD5_HEX = Regex("[0-9a-f]{32}")

@Serializable
private data class CachedApkDigest(val key: InstalledApkKey, val md5: String)

@Serializable
private data class InstalledApkKey(
    val sourceDir: String,
    val versionCode: Long,
    val lastUpdateTime: Long,
    val size: Long,
    val lastModified: Long,
)

// Android 9 reads archive signatures through GET_SIGNATURES. Supported versions also expose signingInfo.
@Suppress("DEPRECATION")
private const val SIGNING_FLAGS = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES

@Suppress("DEPRECATION")
internal fun apkArchiveInfo(packageManager: PackageManager, file: File): PackageInfo? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(SIGNING_FLAGS.toLong()))
    } else {
        packageManager.getPackageArchiveInfo(file.path, SIGNING_FLAGS)
    }

@Suppress("DEPRECATION")
internal fun installedApkInfo(context: Context, packageName: String, includeHidden: Boolean = false): PackageInfo {
    val packageManager = context.packageManager
    val flags = if (includeHidden) SIGNING_FLAGS or PackageManager.MATCH_UNINSTALLED_PACKAGES else SIGNING_FLAGS
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
        packageManager.getPackageInfo(packageName, flags)
    }
}

@Suppress("DEPRECATION")
internal fun signingCertificateMd5(info: PackageInfo): String? {
    val signer = info.signingInfo?.apkContentsSigners?.firstOrNull()
        ?: info.signingInfo?.signingCertificateHistory?.firstOrNull()
        ?: info.signatures?.firstOrNull()
    return signer?.let { MessageDigest.getInstance("MD5").digest(it.toByteArray()).toHex() }
}

internal fun apkMd5(file: File): String {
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

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
