package app.tekit.daemon.mdm

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.core.SettingsStore
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Derives tekit's own APP_INFO row from the installed companion APK, writes it, and keeps the
 * package in the OEM install whitelist. This is the bootstrap-side half of the install ordering
 * rule; the installer path uses the same row shape for other packages.
 */
internal object SelfRegistration {
    const val APP_PACKAGE = "app.tekit"
    private const val TAG = "tekit-daemon-mdm"
    private const val APP_ID = 1922656L
    private const val RATING = 5.0f
    private const val DOWNLOAD_PREFIX = "https://api.changyan.com/tekit/apk/"

    fun ensure(context: Context): MdmStore.Row {
        val row = row(context)
        MdmStore.ensure(row)
        SettingsStore.ensureInstallWhitelisted(APP_PACKAGE)
        Log.i(TAG, "self row ensured for ${row.packageName} ${row.versionCode}")
        return row
    }

    fun ensureForApk(context: Context, apk: File): MdmStore.Row {
        val row = rowForApk(context, apk)
        MdmStore.ensure(row)
        SettingsStore.ensureInstallWhitelisted(APP_PACKAGE)
        Log.i(TAG, "self row prepared for ${row.versionCode} from ${apk.path}")
        return row
    }

    fun ensureMetadata(metadata: JSONObject): MdmStore.Row {
        val md5 = metadata.optString("md5")
        val row = MdmStore.Row(
            appId = APP_ID,
            name = "tekit",
            packageName = APP_PACKAGE,
            downloadUrl = DOWNLOAD_PREFIX + md5 + ".apk",
            type = 0,
            size = metadata.optLong("size", 0L),
            versionCode = metadata.getInt("versionCode"),
            versionName = metadata.optString("versionName").ifBlank {
                metadata.getInt("versionCode").toString()
            },
            signature = metadata.optString("signature"),
            md5 = md5,
            rating = RATING,
        )
        MdmStore.ensure(row)
        SettingsStore.ensureInstallWhitelisted(APP_PACKAGE)
        Log.i(TAG, "self row prepared for ${row.versionCode} from update metadata")
        return row
    }

    fun row(context: Context): MdmStore.Row {
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val info = manager.getPackageInfo(APP_PACKAGE, PackageManager.GET_SIGNATURES)
        val source = info.applicationInfo?.sourceDir
            ?: throw IllegalStateException("installed APK path is unavailable")
        return rowForInfo(File(source), info)
    }

    fun rowForApk(context: Context, apk: File): MdmStore.Row {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
            ?: throw IllegalStateException("cannot parse APK ${apk.path}")
        info.applicationInfo?.apply {
            sourceDir = apk.path
            publicSourceDir = apk.path
        }
        return rowForInfo(apk, info)
    }

    @Suppress("DEPRECATION")
    private fun rowForInfo(apk: File, info: android.content.pm.PackageInfo): MdmStore.Row {
        val md5 = apk.md5Hex()
        val signature = info.signatures?.firstOrNull()?.toByteArray()?.md5Hex().orEmpty()
        return MdmStore.Row(
            appId = APP_ID,
            name = "tekit",
            packageName = APP_PACKAGE,
            downloadUrl = DOWNLOAD_PREFIX + md5 + ".apk",
            type = 0,
            size = apk.length(),
            versionCode = info.versionCode,
            versionName = info.versionName ?: info.versionCode.toString(),
            signature = signature,
            md5 = md5,
            rating = RATING,
        )
    }

    private fun File.md5Hex(): String = MessageDigest.getInstance("MD5").run {
        inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                update(buffer, 0, read)
            }
        }
        digest().toHex()
    }

    private fun ByteArray.md5Hex(): String =
        MessageDigest.getInstance("MD5").digest(this).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
