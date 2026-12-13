package app.tekit.adb

import android.content.ComponentName
import android.os.Looper
import android.util.Log
import app.tekit.activation.EngineerModeSession
import app.tekit.activation.UiAutomationSource
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import kotlin.system.exitProcess

private const val TAG = "tekbootstrap"
private const val ENGINEER_MODE_START_TIMEOUT_MS = 10_000L
private const val ENGINEER_MODE_COMMAND_TIMEOUT_MS = 60_000L
private const val BOOTSTRAP_APK_DIR = "/data/local/tmp"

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
 * vendor engineering mode, writes the self `APP_INFO` row with `content` as uid 1000, then adds the
 * install whitelist, installs the App, grants its AppOp and accessibility settings and starts it.
 * It never opens the OEM provider itself, never runs `content` through `ProcessBuilder`, writes no
 * file and leaves no state: the pushed APK is the only file it deletes on success.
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
            Bootstrap.run(resolveApkPath(args))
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

    /** The APK is the first argument or, when absent, the APK that `CLASSPATH` loaded. */
    private fun resolveApkPath(args: Array<String>): String {
        val configured = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: System.getProperty("java.class.path")?.takeIf { it.isNotBlank() }
            ?: throw BootstrapFailure(
                "no APK path: pass it as the first argument or set CLASSPATH to the pushed APK",
            )
        val apk = File(configured)
        if (!apk.isFile) {
            throw BootstrapFailure("the bootstrap APK does not exist: ${apk.absolutePath}")
        }
        return apk.absolutePath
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
    fun run(apkPath: String) {
        val metadata = ApkMetadata.read(ShellContext.systemContext().packageManager, apkPath)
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
        allowVpnAppOp()
        enableAccessibility()
        startApp()
        verifyInstalled()
        removePushedApk(apkPath)
    }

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
        val current = ShellCommands.settingsGet("global", Endpoints.INSTALL_WHITELIST_KEY)
        val entries = current.orEmpty().split(';').map(String::trim).filter(String::isNotEmpty)
        if (Endpoints.APP_PACKAGE in entries) {
            Log.i(TAG, "${Endpoints.INSTALL_WHITELIST_KEY} already lists ${Endpoints.APP_PACKAGE}")
            return
        }
        val merged = (entries + Endpoints.APP_PACKAGE)
            .joinToString(";", prefix = ";", postfix = ";")
        ShellCommands.settingsPut("global", Endpoints.INSTALL_WHITELIST_KEY, merged)
        Log.i(TAG, "wrote ${Endpoints.INSTALL_WHITELIST_KEY}=$merged")
    }

    /**
     * Installs the pushed APK as the trusted package installer once; a failure retries once
     * without `-i`. `pm install` can exit 0 without having installed, so the output must also
     * report `Success`.
     */
    private fun installApk(apkPath: String) {
        val withInstaller = listOf(
            "install",
            "-r",
            "-d",
            "-i",
            Endpoints.PACKAGE_INSTALLER_PACKAGE,
            apkPath,
        )
        val first = ShellCommands.pm(withInstaller)
        if (first.succeeded && first.output.contains(SUCCESS)) {
            Log.i(TAG, "pm install succeeded")
            return
        }
        Log.w(
            TAG,
            "pm install as ${Endpoints.PACKAGE_INSTALLER_PACKAGE} failed: ${first.describe()}; " +
                "retrying once without -i",
        )
        val fallback = ShellCommands.pm(listOf("install", "-r", "-d", apkPath))
        if (fallback.succeeded && fallback.output.contains(SUCCESS)) {
            Log.i(TAG, "pm install succeeded without -i")
            return
        }
        throw BootstrapFailure("pm install failed: ${fallback.describe()}")
    }

    private fun allowVpnAppOp() {
        ShellCommands.appops(listOf("set", Endpoints.APP_PACKAGE, "android:activate_vpn", "allow"))
            .requireSuccess("appops set android:activate_vpn allow")
    }

    /** Accessibility services are a colon-separated list; other entries are preserved. */
    private fun enableAccessibility() {
        val current = ShellCommands.settingsGet("secure", ENABLED_ACCESSIBILITY_SERVICES)
        val services = current.orEmpty().split(':').map(String::trim).filter(String::isNotEmpty)
        if (Endpoints.ACCESSIBILITY_COMPONENT !in services) {
            val merged = (services + Endpoints.ACCESSIBILITY_COMPONENT).joinToString(":")
            ShellCommands.settingsPut("secure", ENABLED_ACCESSIBILITY_SERVICES, merged)
            Log.i(TAG, "enabled accessibility services: $merged")
        }
        ShellCommands.settingsPut("secure", ACCESSIBILITY_ENABLED, "1")
    }

    /** The App's main activity may not exist before the App phase; that must not undo the install. */
    private fun startApp() {
        val component = ComponentName(
            Endpoints.APP_PACKAGE,
            "${Endpoints.APP_PACKAGE}.MainActivity",
        ).flattenToShortString()
        val result = ShellCommands.am(listOf("start", "-W", "-n", component))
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

    private fun verifyInstalled() {
        val result = ShellCommands.pm(listOf("path", Endpoints.APP_PACKAGE))
        if (!result.succeeded || !result.stdout.contains("package:")) {
            throw BootstrapFailure(
                "${Endpoints.APP_PACKAGE} is not installed after pm install: ${result.describe()}",
            )
        }
        Log.i(TAG, "installed: ${result.stdout.trim()}")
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

    private const val SUCCESS = "Success"
    private const val ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
    private const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
}
