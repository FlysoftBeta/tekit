package app.tekit.adb

import java.io.File

internal data class InstalledPrimaryApk(
    val sourceDir: String,
    val hasSplitApks: Boolean,
) {
    fun requireMatchingStagedApk(userId: Int, expectedSha256: String): String {
        if (hasSplitApks) {
            throw BootstrapFailure("Primary in work profile user $userId must be installed as a single base APK")
        }
        val sha256 = apkSha256(File(sourceDir))
        if (sha256 != expectedSha256) {
            throw BootstrapFailure("The installed APK for work profile user $userId does not match the staged APK")
        }
        return sha256
    }
}

internal fun primaryDeploymentReceipt(
    primary: InstalledPrimary,
    expectedSha256: String,
    readInstalledPrimary: (Int) -> InstalledPrimaryApk,
    verifyDeploymentGrantsAndProfile: () -> Unit,
): String {
    val userId = primary.userId
    val installedApk = readInstalledPrimary(userId)
    if (installedApk.sourceDir != primary.sourceDir) {
        throw BootstrapFailure("The installed APK source directory changed for work profile user $userId")
    }
    val sha256 = installedApk.requireMatchingStagedApk(userId, expectedSha256)
    verifyDeploymentGrantsAndProfile()
    // Android can replace the package while the grants and profile are being checked.
    if (readInstalledPrimary(userId) != installedApk) {
        throw BootstrapFailure("The installed APK changed during deployment verification for work profile user $userId")
    }
    return "tekit-adb: primary-ready user=$userId versionCode=${BuildConfig.VERSION_CODE} sha256=$sha256 " +
        "versionName=${BuildConfig.VERSION_NAME} productVersion=${BuildConfig.PRODUCT_VERSION}"
}
