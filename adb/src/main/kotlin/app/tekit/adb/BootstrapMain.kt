package app.tekit.adb

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.util.Base64
import android.util.Log
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.Step
import app.tekit.activation.UiAutomationSource
import app.tekit.activation.WindowSource
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

private const val TAG = "tekit-adb"
private const val ENGINEER_MODE_START_TIMEOUT_MS = 10_000L
private const val ENGINEER_MODE_COMMAND_TIMEOUT_MS = 60_000L
private const val ENGINEER_MODE_POLL_INTERVAL_MS = 200L
private const val BOOTSTRAP_APK_DIR = "/data/local/tmp"
private const val APP_CONFIG_FLAG = "--app-config"
private const val MAX_APP_CONFIG_BYTES = 64 * 1024

/**
 * The row script and its markers live on `/sdcard`, the only storage the engineering-mode `Adb
 * shell` (uid 1000) and the bootstrap (uid 2000) both reach. The APK and appConfig stay in
 * [BOOTSTRAP_APK_DIR].
 */
private const val ROW_DIR = "/sdcard/tekit"
private const val ROW_SCRIPT_PATH = "$ROW_DIR/row.sh"
private const val ROW_STATUS_PATH = "$ROW_DIR/row.status"
private const val ROW_LOG_PATH = "$ROW_DIR/row.log"
private const val ROW_STARTED_PATH = "$ROW_DIR/row.started"
private const val ROW_CHECK_PATH = "$ROW_DIR/row-check.log"

/** The only thing submitted on the page: one absolute executable plus its argument. */
private const val ROW_SCRIPT_COMMAND = "/system/bin/sh $ROW_SCRIPT_PATH"
private const val ROW_POLL_INTERVAL_MS = 200L
private const val ROW_LOG_TAIL_LINES = 40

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

        val row = SelfRowCommand.fromApk(metadata)
        openEngineeringMode()
        writeSelfRow(row)
        Log.i(TAG, "the self APP_INFO row is in place; installing the App")

        ensureInstallWhitelist()
        installApk(apkPath)
        grantStoragePermissions()
        allowVpnAppOp(shellContext)
        enableAccessibility()
        startApp(appConfigBase64)
        verifyInstalled(systemContext)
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
     * Writes the row script to `/sdcard/tekit/row.sh` and submits the one absolute `sh` command on
     * the engineering-mode page.
     *
     * The page cannot run a compound command (it splits on whitespace and treats `;` literally), so
     * the `if`/`then`/`else` row command lives in the script. The engineering mode is only a
     * launcher: its page text is never read as a result, and the script's files under [ROW_DIR] are
     * the completion signal.
     *
     * `UiAutomation` binds its connection to the calling thread, so the automation runs on the
     * bootstrap's main thread. The connection is dropped on every path.
     */
    private fun writeSelfRow(row: SelfRow) {
        prepareRowDirectory()
        writeRowScript(row)
        val source = try {
            UiAutomationSource.connect()
        } catch (failure: IllegalStateException) {
            throw BootstrapFailure("could not start UiAutomation: ${failure.describe()}", failure)
        }
        try {
            driveEngineeringMode(source)
            awaitRowResult()
        } finally {
            source.close()
        }
    }

    /**
     * Drives the automator until it has entered the command, pressed `start_btn1`, left the
     * engineering-mode screen and reports [Step.DONE]. The automator handles an `END` button by
     * ending the previous command first; completion is never read from the page.
     */
    private fun driveEngineeringMode(source: WindowSource) {
        val automator = EngineerModeAutomator(source, ROW_SCRIPT_COMMAND)
        val deadline = System.currentTimeMillis() + ENGINEER_MODE_COMMAND_TIMEOUT_MS
        while (true) {
            when (automator.tick()) {
                Step.DONE -> {
                    Log.i(TAG, "submitted \"$ROW_SCRIPT_COMMAND\"")
                    return
                }
                Step.FAILED -> throw BootstrapFailure(
                    "the engineering mode did not submit \"$ROW_SCRIPT_COMMAND\": " +
                        (automator.failure ?: "unknown reason") +
                        rowFailureDetail(),
                )
                else -> Unit
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw BootstrapFailure(
                    "the engineering mode did not submit \"$ROW_SCRIPT_COMMAND\" within " +
                        "$ENGINEER_MODE_COMMAND_TIMEOUT_MS ms (step ${automator.step})" +
                        rowFailureDetail(),
                )
            }
            try {
                Thread.sleep(minOf(remaining, ENGINEER_MODE_POLL_INTERVAL_MS))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BootstrapFailure(
                    "interrupted while driving the engineering mode",
                    interrupted,
                )
            }
        }
    }

    /** Recreates the row channel directory and removes the markers of an earlier run. */
    private fun prepareRowDirectory() {
        val directory = File(ROW_DIR)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw BootstrapFailure("could not create $ROW_DIR")
        }
        for (path in listOf(ROW_STATUS_PATH, ROW_STARTED_PATH, ROW_LOG_PATH, ROW_CHECK_PATH)) {
            val stale = File(path)
            if (stale.exists() && !stale.delete()) {
                throw BootstrapFailure("could not delete the stale $path")
            }
        }
    }

    /**
     * The script reports its own result. `exec` redirects every line of the row command and the
     * check query to the log; the status line is written last, also when the row command failed.
     * Keep [SelfRowCommand.full] and [SelfRowCommand.query] as they are.
     */
    private fun rowScript(row: SelfRow): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("exec >$ROW_LOG_PATH 2>&1")
        appendLine("echo started > $ROW_STARTED_PATH")
        appendLine(SelfRowCommand.full(row))
        appendLine("rc=$?")
        appendLine("${SelfRowCommand.query()} > $ROW_CHECK_PATH 2>&1")
        appendLine(
            "if grep -q ${Endpoints.APP_PACKAGE} $ROW_CHECK_PATH; " +
                "then present=yes; else present=no; fi",
        )
        appendLine("echo \"rc=\$rc present=\$present\" > $ROW_STATUS_PATH")
    }

    private fun writeRowScript(row: SelfRow) {
        val script = File(ROW_SCRIPT_PATH)
        try {
            script.writeText(rowScript(row))
        } catch (failure: IOException) {
            throw BootstrapFailure(
                "could not write $ROW_SCRIPT_PATH: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "not allowed to write $ROW_SCRIPT_PATH: ${failure.describe()}",
                failure,
            )
        }
        Log.i(TAG, "wrote $ROW_SCRIPT_PATH")
    }

    /**
     * Waits for the script's status. A missing [ROW_STARTED_PATH] means the page did not run the
     * script at all; a missing [ROW_STATUS_PATH] means it started but did not finish. Every failure
     * carries the tail of [ROW_LOG_PATH].
     */
    private fun awaitRowResult() {
        val started = File(ROW_STARTED_PATH)
        val status = File(ROW_STATUS_PATH)
        val deadline = System.currentTimeMillis() + ENGINEER_MODE_COMMAND_TIMEOUT_MS
        while (true) {
            if (status.isFile) {
                val text = readRowFile(status)
                val parsed = parseRowStatus(text)
                if (parsed == null) {
                    throw BootstrapFailure(
                        "$ROW_STATUS_PATH does not contain rc= and present=: ${text.trim()}" +
                            rowFailureDetail(),
                    )
                }
                if (parsed.rc != 0 || !parsed.present) {
                    throw BootstrapFailure(
                        "the row command finished with rc=${parsed.rc} " +
                            "present=${if (parsed.present) "yes" else "no"}: ${text.trim()}" +
                            rowFailureDetail(),
                    )
                }
                Log.i(TAG, "row command finished: ${text.trim()}")
                return
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                if (!started.isFile) {
                    throw BootstrapFailure(
                        "the Adb shell page did not run \"$ROW_SCRIPT_COMMAND\": " +
                            "$ROW_STARTED_PATH never appeared" +
                            rowFailureDetail(),
                    )
                }
                throw BootstrapFailure(
                    "\"$ROW_SCRIPT_COMMAND\" started but did not write $ROW_STATUS_PATH within " +
                        "$ENGINEER_MODE_COMMAND_TIMEOUT_MS ms" +
                        rowFailureDetail(),
                )
            }
            try {
                Thread.sleep(minOf(remaining, ROW_POLL_INTERVAL_MS))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BootstrapFailure(
                    "interrupted while waiting for $ROW_STATUS_PATH",
                    interrupted,
                )
            }
        }
    }

    private data class RowStatus(val rc: Int, val present: Boolean)

    private val ROW_RC = Regex("""\brc=(-?\d+)""")
    private val ROW_PRESENT = Regex("""\bpresent=(yes|no)""")

    private fun parseRowStatus(text: String): RowStatus? {
        val rc = ROW_RC.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        val present = ROW_PRESENT.find(text)?.groupValues?.getOrNull(1) ?: return null
        return RowStatus(rc, present == "yes")
    }

    private fun readRowFile(file: File): String = try {
        file.readText()
    } catch (failure: IOException) {
        throw BootstrapFailure("could not read ${file.path}: ${failure.describe()}", failure)
    }

    private fun rowFailureDetail(): String = "\n$ROW_LOG_PATH tail:\n${logTail()}"

    private fun logTail(): String {
        val log = File(ROW_LOG_PATH)
        if (!log.isFile) return "(no $ROW_LOG_PATH)"
        val lines = try {
            log.readLines()
        } catch (failure: IOException) {
            return "(cannot read $ROW_LOG_PATH: ${failure.describe()})"
        }
        if (lines.isEmpty()) return "(empty)"
        return lines.takeLast(ROW_LOG_TAIL_LINES).joinToString("\n")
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
