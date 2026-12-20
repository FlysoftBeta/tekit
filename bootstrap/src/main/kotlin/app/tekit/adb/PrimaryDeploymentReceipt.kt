package app.tekit.adb

import java.io.File

internal data class InstalledPrimaryApk(
    val sourceDir: String,
    val versionName: String?,
    val hasSplitApks: Boolean,
) {
    fun deploymentReceipt(primary: InstalledPrimary, versionCode: Int, expectedSha256: String): String {
        val userId = primary.userId
        if (sourceDir != primary.sourceDir) {
            throw BootstrapFailure("The installed APK source directory changed for work profile user $userId")
        }
        if (hasSplitApks) {
            throw BootstrapFailure("Primary in work profile user $userId must be installed as a single base APK")
        }
        val sha256 = apkSha256(File(sourceDir))
        if (sha256 != expectedSha256) {
            throw BootstrapFailure("The installed APK for work profile user $userId does not match the staged APK")
        }
        val name = versionName?.takeIf(RECEIPT_VERSION_NAME::matches)
        return buildString {
            append("tekit-adb: primary-ready user=$userId versionCode=$versionCode sha256=$sha256")
            if (name != null) append(" versionName=$name")
            append(" productVersion=${BuildConfig.PRODUCT_VERSION}")
        }
    }
}

private val RECEIPT_VERSION_NAME = Regex("[A-Za-z0-9._+-]{1,128}")
