package app.tekit.adb

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.util.Base64
import android.util.Log
import app.tekit.activation.EngineerModeSession
import app.tekit.activation.UiAutomationSource
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

private const val TAG = "tekit-adb"
private const val ENGINEER_MODE_START_TIMEOUT_MS = 10_000L
private const val ENGINEER_MODE_COMMAND_TIMEOUT_MS = 60_000L
private const val BOOTSTRAP_APK_DIR = "/data/local/tmp"
private const val APP_CONFIG_FLAG = "--app-config"
private const val MAX_APP_CONFIG_BYTES = 64 * 1024

/** The engineering-mode page echoes these when the command was refused or failed. */
private val COMMAND_ERROR_MARKERS = listOf(
    "Error",
    "Exception",
    "SecurityException",
    "Permission Denial",
)

/** An expected bootstrap failure; the message is written for the host operator. */
internal class BootstrapFailure(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * `app_process` entrypoint of the shell-side bootstrap (uid 2000).
 *
 * One run installs tekit from the pushed APK without root: it reads the APK metadata, opens the
 * vendor engineering mode, writes the self `APP_INFO` row with `content` as uid 1000, then writes
 * the install whitelist and accessibility settings through the settings provider, installs the
 * App with a PackageInstaller session owned by the shell uid, grants its VPN AppOp and starts it.
 *
 * Only the engineering-mode row command (uid 1000) and `am start` are CLI calls; everything else
 * goes through the Android APIs. It never opens the OEM provider itself, writes no file and leaves
 * no state: the pushed APK is the only file it deletes on success.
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
        val context = ShellContext.systemContext()
        val metadata = ApkMetadata.read(context.packageManager, apkPath)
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

        val row = SelfRowCommand.fromApk(metadata)
        val rowCommand = SelfRowCommand.full(row)
        openEngineeringMode()
        writeSelfRow(rowCommand)
        Log.i(TAG, "the self APP_INFO row is in place; installing the App")

        ensureInstallWhitelist()
        installApk(apkPath)
        allowVpnAppOp(context)
        enableAccessibility()
        startApp(appConfigBase64)
        verifyInstalled(context)
        removePushedApk(apkPath)
    }

    /**
     * Activity launch is the only CLI left in the bootstrap: a shell `app_process` has no
     * ActivityManager ProcessRecord, so `Context.startActivity` and
     * `IActivityManager.startActivity` are unusable.
     */
    private fun openEngineeringMode() {
        val component = ComponentName(
            Endpoints.ENGINEER_MODE_PACKAGE,
            Endpoints.ENGINEER_MODE_ACTIVITY,
        ).flattenToShortString()
        val result = ShellCommands.am(
            listOf("start", "-W", "-n", component),
            ENGINEER_MODE_START_TIMEOUT_MS,
        )
        if (!result.succeeded) {
            throw BootstrapFailure("could not open the engineering mode: ${result.describe()}")
        }
        if (result.output.contains("Error:")) {
            throw BootstrapFailure("am start did not open the engineering mode: ${result.output}")
        }
        Log.i(TAG, "engineering mode started")
    }

    /**
     * Drives the engineering-mode UI to its `Adb shell` page and runs the one row command there.
     *
     * `UiAutomation` binds its connection to the calling thread, so the whole automation runs on
     * the bootstrap's main thread. Home is pressed and the connection dropped on every path.
     */
    private fun writeSelfRow(command: String) {
        val source = try {
            UiAutomationSource.connect()
        } catch (failure: IllegalStateException) {
            throw BootstrapFailure("could not start UiAutomation: ${failure.describe()}", failure)
        }
        try {
            val session = EngineerModeSession(source, ENGINEER_MODE_COMMAND_TIMEOUT_MS)
            try {
                if (!session.open()) {
                    throw BootstrapFailure(
                        "the engineering mode did not reach the Adb shell command page",
                    )
                }
                val result = session.run(command)
                if (!result.completed) {
                    throw BootstrapFailure(
                        "the Adb shell row command did not finish: ${result.failure ?: "unknown"}",
                    )
                }
                val marker = COMMAND_ERROR_MARKERS.firstOrNull { result.output.contains(it) }
                if (marker != null) {
                    throw BootstrapFailure(
                        "the Adb shell row command reported \"$marker\":\n${result.output}",
                    )
                }
                Log.i(TAG, "row command output: ${result.output}")
            } finally {
                session.pressHome()
                session.close()
            }
        } finally {
            source.close()
        }
    }

    /** `install_whitelist` is `;a;b;`; only the missing self entry is appended. */
    private fun ensureInstallWhitelist() {
        val current = ShellSettings.getGlobal(Endpoints.INSTALL_WHITELIST_KEY)
        val entries = current.orEmpty().split(';').map(String::trim).filter(String::isNotEmpty)
        if (Endpoints.APP_PACKAGE in entries) {
            Log.i(TAG, "${Endpoints.INSTALL_WHITELIST_KEY} already lists ${Endpoints.APP_PACKAGE}")
            return
        }
        val merged = (entries + Endpoints.APP_PACKAGE)
            .joinToString(";", prefix = ";", postfix = ";")
        ShellSettings.putGlobal(Endpoints.INSTALL_WHITELIST_KEY, merged)
        Log.i(TAG, "wrote ${Endpoints.INSTALL_WHITELIST_KEY}=$merged")
    }

    /** The pushed APK is installed by a shell-owned PackageInstaller session. */
    private fun installApk(apkPath: String) {
        ShellInstaller.install(File(apkPath), Endpoints.APP_PACKAGE)
    }

    private fun allowVpnAppOp(context: Context) {
        ShellAppOps.allowVpn(context, Endpoints.APP_PACKAGE)
        Log.i(TAG, "allowed android:activate_vpn for ${Endpoints.APP_PACKAGE}")
    }

    /** Accessibility services are a colon-separated list; other entries are preserved. */
    private fun enableAccessibility() {
        val current = ShellSettings.getSecure(ENABLED_ACCESSIBILITY_SERVICES)
        val services = current.orEmpty().split(':').map(String::trim).filter(String::isNotEmpty)
        if (Endpoints.ACCESSIBILITY_COMPONENT !in services) {
            val merged = (services + Endpoints.ACCESSIBILITY_COMPONENT).joinToString(":")
            ShellSettings.putSecure(ENABLED_ACCESSIBILITY_SERVICES, merged)
            Log.i(TAG, "enabled accessibility services: $merged")
        }
        ShellSettings.putSecure(ACCESSIBILITY_ENABLED, "1")
    }

    /** The App's main activity may not exist before the App phase; that must not undo the install. */
    private fun startApp(appConfigBase64: String?) {
        val component = ComponentName(
            Endpoints.APP_PACKAGE,
            "${Endpoints.APP_PACKAGE}.MainActivity",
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
