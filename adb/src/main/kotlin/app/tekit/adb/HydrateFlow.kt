package app.tekit.adb

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File

/**
 * The shell-side hydrate bring-up (uid 2000) for a device with no daemon.
 *
 * The helper works on the installed `app.tekit` APK only; it never pushes, installs or replaces an
 * APK, and it never grants or revokes a permission. The order is fixed by the lifecycle contract:
 * read the installed metadata, register tekit's MDM self row and install whitelist, unhide and
 * re-enable tekit, check the storage prerequisites, then submit the uid 1000 `DaemonMain hydrate`
 * launcher through the engineering mode. The entry point itself decides whether to become the
 * daemon or hand the request to a running one.
 */
internal object HydrateFlow {
    private const val TAG = "tekit-adb"

    fun run(configuredApk: String?) {
        requireShellUid()
        val systemContext = ShellContext.systemContext()
        val packageManager = systemContext.packageManager
        val apkPath = resolveInstalledApk(packageManager, configuredApk)
        val metadata = ApkMetadata.read(packageManager, apkPath)
        if (metadata.packageName != Endpoints.APP_PACKAGE) {
            throw BootstrapFailure(
                "the installed APK at $apkPath is ${metadata.packageName}, not " +
                    Endpoints.APP_PACKAGE,
            )
        }
        Log.i(
            TAG,
            "hydrate APK ${metadata.packageName} versionCode=${metadata.versionCode} " +
                "versionName=${metadata.versionName} size=${metadata.size} md5=${metadata.md5} " +
                "signature=${metadata.signature}",
        )

        // Registration must precede the unhide: MDM silently uninstalls an installed package without
        // its self row, so the row and the install whitelist are written while tekit is still hidden.
        SelfRowChannel.register(metadata)
        Log.i(TAG, "the self APP_INFO row is in place")
        InstallWhitelist.ensure()

        PackageState.unhideAndEnable()
        ShellPermissions.requireStorageGranted(packageManager)
        HydrateScript.submit(apkPath)
        Log.i(TAG, "submitted the hydrate daemon launcher")
    }

    private fun requireShellUid() {
        val uid = Process.myUid()
        if (uid != Endpoints.SHELL_UID) {
            throw BootstrapFailure(
                "hydrate must run as the shell uid ${Endpoints.SHELL_UID}, but the process is " +
                    "uid $uid; start it through the boot hydrate command",
            )
        }
    }

    /**
     * Resolves the installed base APK. The package manager normally sees `app.tekit` even while it
     * is hidden when `MATCH_UNINSTALLED_PACKAGES` is set; when a release filters it anyway, the
     * host-resolved path is accepted only under `/data/app`, never a staged file.
     */
    private fun resolveInstalledApk(
        packageManager: PackageManager,
        configuredApk: String?,
    ): String {
        val installed = installedSourceDir(packageManager)
        if (installed != null && File(installed).isFile) {
            return installed
        }
        val configured = configuredApk?.takeIf { it.isNotBlank() }
            ?: System.getProperty("java.class.path")?.takeIf { it.isNotBlank() }
        if (configured != null) {
            val file = File(configured)
            if (file.absolutePath.startsWith(INSTALLED_APK_PREFIX) && file.isFile) {
                Log.w(
                    TAG,
                    "the package manager did not expose ${Endpoints.APP_PACKAGE}; using the " +
                        "installed APK path ${file.absolutePath}",
                )
                return file.absolutePath
            }
        }
        throw BootstrapFailure(
            "${Endpoints.APP_PACKAGE} is not installed; hydrate never pushes or installs an APK. " +
                "Run the installer first",
        )
    }

    @Suppress("DEPRECATION")
    private fun installedSourceDir(packageManager: PackageManager): String? {
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
            PackageManager.GET_SIGNATURES or
            PackageManager.GET_SIGNING_CERTIFICATES
        val info: PackageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    Endpoints.APP_PACKAGE,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, flags)
            }
        } catch (failure: PackageManager.NameNotFoundException) {
            return null
        } catch (failure: RuntimeException) {
            Log.w(
                TAG,
                "could not query ${Endpoints.APP_PACKAGE} from the package manager: " +
                    failure.describe(),
            )
            return null
        }
        return info.applicationInfo?.sourceDir
    }

    private const val INSTALLED_APK_PREFIX = "/data/app/"
}
