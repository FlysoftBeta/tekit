package app.tekit.adb

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.util.Base64
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

private const val TAG = "tekit-adb"
private const val BOOTSTRAP_APK_DIR = "/data/local/tmp"
private const val APP_CONFIG_FLAG = "--app-config"
private const val MAX_APP_CONFIG_BYTES = 64 * 1024

/** An expected bootstrap failure; the message is written for the host operator. */
internal class BootstrapFailure(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * `app_process` entrypoint of the shell-side bootstrap (uid 2000).
 *
 * One run installs tekit from the pushed APK without root: it reads the APK metadata with the
 * system Context, opens the vendor engineering mode, writes `/sdcard/tekit/row.sh` and submits
 * `/system/bin/sh /sdcard/tekit/row.sh` on the `Adb shell` page, then waits for the status the
 * script writes. It then writes the install whitelist and accessibility settings through the
 * settings provider as `com.android.shell`, installs the App with a PackageInstaller session
 * owned by the shell uid, grants its storage permissions through the package service and its VPN
 * AppOp through the same package Context, and starts it.
 *
 * Only the engineering-mode row command (uid 1000) and `am start` are CLI calls; everything else
 * goes through the Android APIs. It never opens the OEM provider itself. On success it deletes the
 * pushed APK; the row script and its logs stay under `/sdcard/tekit` for diagnostics.
 */
object BootstrapMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        setProcessName(Endpoints.BOOTSTRAP_NICE_NAME)
        try {
            val options = parseOptions(args)
            Bootstrap.run(options.apkPath, readAppConfig(options.appConfigPath))
        } catch (failure: BootstrapFailure) {
            fail(failure.message ?: "bootstrap failed", failure)
        } catch (failure: Throwable) {
            fail(failure.describe(), failure)
        }
        Log.i(TAG, "bootstrap finished")
        exitProcess(0)
    }

    private fun fail(message: String, failure: Throwable): Nothing {
        Log.e(TAG, "bootstrap failed: $message", failure)
        System.err.println("$TAG: bootstrap failed: $message")
        exitProcess(1)
    }

    private data class BootstrapOptions(val apkPath: String, val appConfigPath: String?)

    /**
     * `BootstrapMain <apk> [--app-config <path>]`. The APK falls back to the `CLASSPATH` entry;
     * an unknown option or a second APK argument is a clear failure.
     */
    private fun parseOptions(args: Array<String>): BootstrapOptions {
        var apkArgument: String? = null
        var appConfigPath: String? = null
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (argument == APP_CONFIG_FLAG) {
                if (appConfigPath != null) {
                    throw BootstrapFailure("$APP_CONFIG_FLAG is given more than once")
                }
                val value = args.getOrNull(index + 1)
                if (value.isNullOrBlank()) {
                    throw BootstrapFailure("$APP_CONFIG_FLAG needs a file path")
                }
                appConfigPath = value
                index += 2
                continue
            }
            if (argument.startsWith("--")) {
                throw BootstrapFailure("unknown bootstrap option: $argument")
            }
            if (apkArgument != null) {
                throw BootstrapFailure("unexpected bootstrap argument: $argument")
            }
            apkArgument = argument
            index += 1
        }
        return BootstrapOptions(resolveApkPath(apkArgument), appConfigPath)
    }

    /** The APK is the first argument or, when absent, the APK that `CLASSPATH` loaded. */
    private fun resolveApkPath(configured: String?): String {
        val value = configured?.takeIf { it.isNotBlank() }
            ?: System.getProperty("java.class.path")?.takeIf { it.isNotBlank() }
            ?: throw BootstrapFailure(
                "no APK path: pass it as the first argument or set CLASSPATH to the pushed APK",
            )
        val apk = File(value)
        if (!apk.isFile) {
            throw BootstrapFailure("the bootstrap APK does not exist: ${apk.absolutePath}")
        }
        return apk.absolutePath
    }

    /**
     * Reads the installer appConfig file as raw bytes and Base64-encodes it for the `am` extra.
     * The bootstrap does not decode the JSON; the App is the only validator. A missing, oversized
     * or unreadable file fails the bootstrap instead of silently dropping the config.
     */
    private fun readAppConfig(path: String?): String? {
        if (path == null) {
            return null
        }
        val file = File(path)
        if (!file.isFile) {
            throw BootstrapFailure("the --app-config file does not exist: ${file.absolutePath}")
        }
        if (file.length() > MAX_APP_CONFIG_BYTES) {
            throw BootstrapFailure(
                "the --app-config file ${file.absolutePath} is ${file.length()} bytes; " +
                    "the maximum is $MAX_APP_CONFIG_BYTES",
            )
        }
        val bytes = try {
            file.readBytes()
        } catch (failure: IOException) {
            throw BootstrapFailure(
                "cannot read the --app-config file ${file.absolutePath}: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "not allowed to read the --app-config file ${file.absolutePath}: " +
                    failure.describe(),
                failure,
            )
        }
        if (bytes.size > MAX_APP_CONFIG_BYTES) {
            throw BootstrapFailure(
                "the --app-config file ${file.absolutePath} is ${bytes.size} bytes; " +
                    "the maximum is $MAX_APP_CONFIG_BYTES",
            )
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun setProcessName(name: String) {
        try {
            Class.forName("android.os.Process")
                .getMethod("setArgV0", String::class.java)
                .invoke(null, name)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not set the process name to $name: ${failure.describe()}")
        } catch (failure: LinkageError) {
            Log.w(TAG, "could not set the process name to $name: ${failure.describe()}")
        }
    }
}

/** The ordered bootstrap steps; each one either finishes or throws [BootstrapFailure]. */
private object Bootstrap {
    fun run(apkPath: String, appConfigBase64: String?) {
        val systemContext = ShellContext.systemContext()
        // The system Context reports `android` (uid 1000); settings and AppOps must be attributed
        // to com.android.shell (uid 2000), so they use its package Context.
        val shellContext = ShellContext.shellContext(systemContext)
        val metadata = ApkMetadata.read(systemContext.packageManager, apkPath)
        if (metadata.packageName != Endpoints.APP_PACKAGE) {
            throw BootstrapFailure(
                "the pushed APK installs ${metadata.packageName}, not ${Endpoints.APP_PACKAGE}; " +
                    "the self row would describe the wrong package",
            )
        }
        Log.i(
            TAG,
            "APK ${metadata.packageName} versionCode=${metadata.versionCode} " +
                "versionName=${metadata.versionName} size=${metadata.size} md5=${metadata.md5} " +
                "signature=${metadata.signature}",
        )

        SelfRowChannel.register(metadata)
        Log.i(TAG, "the self APP_INFO row is in place; installing the App")

        InstallWhitelist.ensure()
        installApk(apkPath)
        grantStoragePermissions()
        provisionCompanionProfile(systemContext)
        replaceDaemon(systemContext)
        allowVpnAppOp(shellContext)
        enableAccessibility()
        startApp(appConfigBase64)
        verifyInstalled(systemContext)
        removePushedApk(apkPath)
    }

    /** The pushed APK is installed by a shell-owned PackageInstaller session. */
    private fun installApk(apkPath: String) {
        ShellInstaller.install(File(apkPath), Endpoints.APP_PACKAGE)
    }

    /**
     * The App writes `/sdcard/tekit/daemon.sh` as its own uid, and the fresh install leaves the
     * storage permissions ungranted. A refused grant fails the bootstrap: without it the App cannot
     * write the daemon command.
     */
    private fun grantStoragePermissions() {
        ShellPermissions.grantStorage()
        Log.i(TAG, "granted the storage permissions to ${Endpoints.APP_PACKAGE}")
    }

    private fun allowVpnAppOp(shellContext: Context) {
        ShellAppOps.allowVpn(shellContext, Endpoints.APP_PACKAGE)
        Log.i(TAG, "allowed android:activate_vpn for ${Endpoints.APP_PACKAGE}")
    }

    /** The newly installed APK explicitly replaces any old daemon process. */
    private fun replaceDaemon(systemContext: Context) {
        DaemonReplaceChannel.replace(systemContext)
        Log.i(TAG, "the new daemon replaced the previous instance")
    }

    /**
     * Profile creation and installExistingPackageAsUser need uid 1000, so bootstrap hands them to an
     * engineering-mode script after the Main APK is installed. Repeated runs adopt the named
     * profile and repeat only the idempotent install.
     */
    private fun provisionCompanionProfile(systemContext: Context) {
        ProfileProvisionChannel.provision(systemContext)
        Log.i(TAG, "Companion profile provisioned and ${Endpoints.APP_PACKAGE} installed there")
    }

    /** Accessibility services are a colon-separated list; other entries are preserved. */
    private fun enableAccessibility() {
        val current = ShellSettings.getSecure(ENABLED_ACCESSIBILITY_SERVICES)
        val services = current.orEmpty().split(':').map(String::trim).filter(String::isNotEmpty)
        val kept = services.filter { it !in Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS }
        val merged = (kept + Endpoints.ACCESSIBILITY_COMPONENT).distinct().joinToString(":")
        if (merged != current.orEmpty()) {
            ShellSettings.putSecure(ENABLED_ACCESSIBILITY_SERVICES, merged)
            Log.i(TAG, "enabled accessibility services: $merged")
        }
        ShellSettings.putSecure(ACCESSIBILITY_ENABLED, "1")
    }

    /** The App's console activity may not exist before the App phase; that must not undo the install. */
    private fun startApp(appConfigBase64: String?) {
        val component = ComponentName(
            Endpoints.APP_PACKAGE,
            "${Endpoints.APP_PACKAGE}.SettingsActivity",
        ).flattenToShortString()
        val extra = appConfigBase64?.let { value ->
            Log.i(TAG, "passing the installer appConfig extra (${value.length} base64 chars)")
            Endpoints.EXTRA_INSTALLER_APP_CONFIG to value
        }
        val result = ShellCommands.startApp(component, extra)
        if (result.succeeded && !result.output.contains("Error:")) {
            Log.i(TAG, "started $component")
            return
        }
        Log.w(
            TAG,
            "could not start $component; the install and the self row are kept: " +
                result.describe(),
        )
    }

    private fun verifyInstalled(context: Context) {
        val info = try {
            context.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            throw BootstrapFailure(
                "${Endpoints.APP_PACKAGE} is not installed after the install session: " +
                    failure.describe(),
                failure,
            )
        }
        Log.i(
            TAG,
            "installed ${Endpoints.APP_PACKAGE} versionCode=${info.longVersionCode} at " +
                "${info.applicationInfo?.sourceDir}",
        )
    }

    private fun removePushedApk(apkPath: String) {
        val apk = File(apkPath)
        if (!apk.absolutePath.startsWith("$BOOTSTRAP_APK_DIR/")) {
            Log.i(TAG, "not deleting $apkPath: it is not under $BOOTSTRAP_APK_DIR")
            return
        }
        if (!apk.delete()) {
            Log.w(TAG, "could not delete the pushed APK $apkPath; the host script removes it")
        }
    }

    private const val ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
    private const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
}
