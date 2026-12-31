package app.tekit.daemon.mdm

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import app.tekit.daemon.AppSession
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow
import java.io.File
import java.security.MessageDigest

/**
 * Builds tekit's self `APP_INFO` row from the installed APK, the same row the bootstrap writes
 * before installing the App. Hydration creates it before Main is unhidden; the App's hydration
 * handshake then rewrites it to the disguised owned row.
 */
internal object SelfRow {
    private const val NAME = "tekit"
    private const val RATING = 5.0f
    private const val TYPE = 0
    private const val BUFFER_SIZE = 64 * 1024
    private const val HEX = "0123456789abcdef"

    fun fromApk(
        versionCode: Int,
        versionName: String,
        signature: String,
        md5: String,
        size: Long,
    ): MdmRow = MdmRow(
        appId = Endpoints.SELF_APP_ID,
        name = NAME,
        iconUrl = null,
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = Endpoints.SELF_DOWNLOAD_PREFIX + md5 + ".apk",
        type = TYPE,
        size = size,
        versionCode = versionCode,
        versionName = versionName,
        signature = signature,
        md5 = md5,
        rating = RATING,
    )

    /** The self row built from the APK metadata an attached App session reported. */
    fun fromSession(session: AppSession): MdmRow =
        fromApk(
            versionCode = session.versionCode,
            versionName = session.versionName.ifBlank { session.versionCode.toString() },
            signature = session.signature,
            md5 = session.md5,
            size = session.size,
        )

    /**
     * Reads the installed package and hashes its APK when no App session carries the metadata.
     * Returns null when the package, its signer or its APK cannot be read.
     */
    fun fromInstalled(packages: Packages): MdmRow? = try {
        val info = packages.getPackageInfo(
            Endpoints.APP_PACKAGE,
            PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val signer = signerOf(info)
        val apk = info.applicationInfo?.sourceDir?.let(::File)
        val digest = apk?.takeIf { it.isFile }?.let(::digestOf)
        if (signer == null || digest == null) {
            null
        } else {
            val versionName = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString()
            fromApk(
                versionCode = info.longVersionCode.toInt(),
                versionName = versionName,
                signature = md5Hex(signer.toByteArray()),
                md5 = digest.first,
                size = digest.second,
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun signerOf(info: PackageInfo): Signature? {
        val signingInfo = info.signingInfo
        if (signingInfo != null) {
            return signingInfo.apkContentsSigners.firstOrNull()
                ?: signingInfo.signingCertificateHistory.firstOrNull()
        }
        @Suppress("DEPRECATION")
        return info.signatures?.firstOrNull()
    }

    private fun digestOf(apk: File): Pair<String, Long>? = try {
        val digest = MessageDigest.getInstance("MD5")
        var size = 0L
        apk.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                size += read
            }
        }
        md5Hex(digest.digest()) to size
    } catch (_: Exception) {
        null
    }

    private fun md5Hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(HEX[value ushr 4])
            append(HEX[value and 0x0f])
        }
    }
}
