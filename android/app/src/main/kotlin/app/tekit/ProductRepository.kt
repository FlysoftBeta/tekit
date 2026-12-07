package app.tekit

import android.app.Application
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException

/** Daemon calls behind the Apps screen. All failures are [RpcException]. */
internal class ProductRepository(application: Application) {
    private val installer = MdmInstaller(application)

    /**
     * Installs [apk] through teksystemd, which writes the MDM row to both databases and installs the
     * package in one call. The caller claims the package in the App's MDM scope before this, so a
     * failure leaves the row for the next startup reconcile to clean up — there is no row cleanup
     * here, because a timed-out install can still complete and removing the row would also drop the
     * whitelist entry.
     */
    suspend fun install(apk: LocalApk, splits: List<LocalSplit>, displayName: String?) {
        val files = listOf(apk.base) + splits.map { it.file }
        installer.install(files, apk.toMdmApp(displayName, files.sumOf { it.length() }), apk.md5)
    }

    /** Removes the MDM row from both databases and uninstalls the package; teksystemd refreshes the whitelist. */
    suspend fun remove(packageName: String) {
        SystemdConnection.call(Methods.SystemdMdmRemove, PackageParams(packageName))
        SystemdConnection.call(Methods.SystemdUninstall, PackageParams(packageName))
    }

    /** The row teksystemd writes for a local APK; [displayName] keeps an installed app's label on update. */
    private fun LocalApk.toMdmApp(displayName: String?, size: Long): MdmApp {
        val signature = signature
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "APK $packageName has no readable signature")
        return MdmApp(
            appId = 0,
            name = displayName?.takeIf { it.isNotBlank() } ?: name,
            packageName = packageName,
            downloadUrl = Endpoints.downloadUrl(md5),
            versionCode = versionCode,
            versionName = versionName,
            size = size,
            rating = 0,
            signature = signature,
            md5 = md5,
        )
    }
}
