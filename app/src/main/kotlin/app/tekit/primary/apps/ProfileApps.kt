package app.tekit.primary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri

internal data class ProfileApp(
    val packageName: String,
    val label: String,
    val version: String,
    val launch: Intent?,
)

internal object ProfileApps {
    fun list(context: Context): List<ProfileApp> = with(context.packageManager) {
        getInstalledPackages(0).mapNotNull { info ->
            val app = info.applicationInfo ?: return@mapNotNull null
            if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0 || info.packageName == context.packageName) {
                return@mapNotNull null
            }
            ProfileApp(
                packageName = info.packageName,
                label = getApplicationLabel(app).toString(),
                version = info.versionName ?: info.longVersionCode.toString(),
                launch = getLaunchIntentForPackage(info.packageName),
            )
        }.sortedWith(compareBy<ProfileApp> { it.label.lowercase() }.thenBy { it.packageName })
    }

    @Suppress("DEPRECATION")
    fun uninstallIntent(packageName: String): Intent =
        Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", packageName, null))
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
}
