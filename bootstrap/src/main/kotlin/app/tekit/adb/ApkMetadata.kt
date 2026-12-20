package app.tekit.adb

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException

/** The subset of APK metadata the bootstrap reads from the pushed APK for validation and logging. */
internal data class ApkMetadata(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    /** Lower-case hex MD5 of the signer's DER certificate. */
    val signature: String,
    /** Lower-case hex MD5 of the APK file. */
    val md5: String,
    val size: Long,
) {
    companion object {
        /**
         * Reads the archive metadata with the shell's `PackageManager`.
         *
         * `GET_SIGNATURES` is required on Android 9: without it the archive `signingInfo` stays
         * null. [android.os.Build.VERSION_CODES.TIRAMISU] introduced the typed flags overload.
         */
        fun read(packageManager: PackageManager, apkPath: String): ApkMetadata {
            val apk = File(apkPath)
            if (!apk.isFile) {
                throw BootstrapFailure("the APK does not exist: ${apk.absolutePath}")
            }
            @Suppress("DEPRECATION")
            val flags = PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES
            val info = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageArchiveInfo(
                        apkPath,
                        PackageManager.PackageInfoFlags.of(flags.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageArchiveInfo(apkPath, flags)
                }
            } catch (failure: RuntimeException) {
                throw BootstrapFailure("could not parse $apkPath: ${failure.describe()}", failure)
            } ?: throw BootstrapFailure("the APK metadata of $apkPath is unreadable")

            info.applicationInfo?.apply {
                sourceDir = apkPath
                publicSourceDir = apkPath
            }

            val packageName = info.packageName.orEmpty()
            if (packageName.isBlank()) {
                throw BootstrapFailure("the APK $apkPath has no package name")
            }
            val versionCode = requireApkVersionCode(apkPath, info.longVersionCode)
            val versionName = info.versionName?.takeIf { it.isNotBlank() }
                ?: versionCode.toString()
            val signature = signerOf(info)
                ?: throw BootstrapFailure("the APK $apkPath has no signature")
            val (md5, size) = digestOf(apk)
            return ApkMetadata(
                packageName = packageName,
                versionCode = versionCode,
                versionName = versionName,
                signature = md5Hex(signature.toByteArray()),
                md5 = md5,
                size = size,
            )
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

        /** Streams the APK once, returning both the file MD5 and the number of bytes read. */
        private fun digestOf(apk: File): Pair<String, Long> {
            val digest = try {
                MessageDigest.getInstance("MD5")
            } catch (missing: NoSuchAlgorithmException) {
                throw BootstrapFailure("MD5 is unavailable: ${missing.describe()}", missing)
            }
            var size = 0L
            try {
                apk.inputStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        size += read
                    }
                }
            } catch (failure: IOException) {
                throw BootstrapFailure("could not read $apk: ${failure.describe()}", failure)
            }
            return md5Hex(digest.digest()) to size
        }

        private fun md5Hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }

        private const val BUFFER_SIZE = 64 * 1024
        private const val HEX = "0123456789abcdef"
    }
}

internal fun requireApkVersionCode(apkPath: String, versionCode: Long): Int {
    if (versionCode !in 1L..Int.MAX_VALUE.toLong()) {
        throw BootstrapFailure("the APK $apkPath has an invalid versionCode: $versionCode")
    }
    return versionCode.toInt()
}
