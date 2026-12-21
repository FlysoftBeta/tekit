package app.tekit.primary.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ProfileApp(
    val packageName: String,
    val label: String,
    val version: String,
    val launch: Intent?,
)

internal class ProfileAppInventory(
    val apps: List<ProfileApp>,
    private val installedPackages: Set<String>,
) {
    fun isInstalled(packageName: String): Boolean = packageName in installedPackages
}

internal object ProfileApps {
    suspend fun read(context: Context): Result<ProfileAppInventory> = withContext(Dispatchers.IO) {
        try {
            Result.success(inventory(context))
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    private fun inventory(context: Context): ProfileAppInventory = with(context.packageManager) {
        val packages = getInstalledPackages(0)
        val apps = packages.mapNotNull { info ->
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
        ProfileAppInventory(apps, packages.mapTo(mutableSetOf()) { it.packageName })
    }

    @Suppress("DEPRECATION")
    fun uninstallIntent(packageName: String): Intent =
        Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", packageName, null))
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
}
