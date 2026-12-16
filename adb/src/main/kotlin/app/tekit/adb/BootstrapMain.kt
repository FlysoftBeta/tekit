package app.tekit.adb

import android.content.ComponentName
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Looper
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Base64
import android.util.Log
import app.tekit.activation.EngineerModeAutomator
import app.tekit.activation.Step
import app.tekit.activation.UiAutomationSource
import app.tekit.activation.WindowSource
import app.tekit.protocol.DaemonLaunch
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

private const val TAG = "tekit-adb"
private const val ENGINEER_MODE_START_TIMEOUT_MS = 10_000L
private const val ENGINEER_MODE_COMMAND_TIMEOUT_MS = 60_000L
private const val ENGINEER_MODE_POLL_INTERVAL_MS = 200L
private const val SCRIPT_STATUS_POLL_INTERVAL_MS = 200L
private const val DAEMON_START_TIMEOUT_MS = 60_000L
private const val DAEMON_POLL_INTERVAL_MS = 500L
private const val LOG_TAIL_LINES = 40
private const val BOOTSTRAP_APK_DIR = "/data/local/tmp"
private const val APP_CONFIG_FLAG = "--app-config"
private const val MAX_APP_CONFIG_BYTES = 64 * 1024

/** An expected bootstrap failure; the message is written for the host operator. */
internal class BootstrapFailure(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * `app_process` entrypoint of the shell-side bootstrap (uid 2000).
 *
 * One run installs tekit from the pushed APK without root. It reads the APK metadata with the
 * system Context, opens the vendor engineering mode and writes the self MDM row from
 * `/sdcard/tekit/row.sh`. It ensures the install whitelist, installs the Companion into the main
 * user with a shell-owned PackageInstaller session, lists the main user's system packages, runs
 * `app.tekit.daemon.ProfileSetupMain` from the installed APK on the engineering-mode page to
 * create or adopt the managed profile, installs the same APK into that user, grants its storage
 * permissions and VPN AppOp, starts the managed Primary with the installer appConfig and submits
 * the direct daemon command for that user on the page.
 *
 * The Companion's storage permissions, VPN AppOp and accessibility service are configured in the
 * main user after the engineering-mode work. The managed Primary receives its storage permissions
 * and VPN AppOp before launch; accessibility and other services are configured for the main
 * Companion only. The VPN AppOp permits the App's VpnService, while the App obtains its own
 * `VpnService.prepare` consent. The managed profile marker is written by the profile helper, not
 * by the bootstrap.
 *
 * Only the engineering-mode page commands and `am`/`pidof` are CLI calls; everything else goes
 * through the Android APIs. On success it deletes the pushed APK; scripts and their logs stay under
 * `/sdcard/tekit` for diagnostics.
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
        submitSelfRow(row)
        Log.i(TAG, "the self APP_INFO row is in place; installing the App into the main user")

        ensureInstallWhitelist()
        installApk(apkPath)
        val mainSourceDir = installedMainSourceDir(systemContext)
        writeSystemPackages(systemContext)
        val managedUserId = setupManagedProfile(mainSourceDir)
        installApk(apkPath, managedUserId)
        val managedSourceDir = verifyManagedInstalled(managedUserId)
        grantStoragePermissions(managedUserId)
        // The managed Primary runs its own VPN core, so the AppOp is set before it launches.
        allowVpnAppOp(shellContext, managedUserId)
        startManagedPrimary(managedUserId, appConfigBase64)
        startManagedDaemon(managedSourceDir, managedUserId)
        configureMainCompanion(shellContext)
        verifyInstalled(systemContext)
        verifyManagedInstalled(managedUserId)
        removePushedApk(apkPath)
    }

    /**
     * Activity launch is the only step without a shell-usable Android API: a shell `app_process`
     * has no ActivityManager ProcessRecord, so `Context.startActivity` and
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
     * The self-row script: its command is submitted on the engineering-mode page and its files
     * under [BootstrapChannel.DIR] are the completion signal. The page is only a launcher; its
     * text is never read as a result.
     */
    private fun submitSelfRow(row: SelfRow) {
        prepareChannelDirectory()
        writeChannelFile(BootstrapChannel.ROW_SCRIPT, rowScript(row))
        val channel = ScriptChannel(
            command = BootstrapChannel.ROW_COMMAND,
            startedPath = BootstrapChannel.ROW_STARTED,
            statusPath = BootstrapChannel.ROW_STATUS,
            logPath = BootstrapChannel.ROW_LOG,
            timeoutMs = ENGINEER_MODE_COMMAND_TIMEOUT_MS,
        )
        withEngineeringMode(channel.command, channel.logPath) {
            awaitScriptResult(channel) { text ->
                val parsed = parseRowScriptStatus(text)
                if (parsed == null) {
                    throw BootstrapFailure(
                        "${channel.statusPath} does not contain rc= and present=: ${text.trim()}" +
                            failureDetail(channel.logPath),
                    )
                }
                if (parsed.rc != 0 || !parsed.present) {
                    throw BootstrapFailure(
                        "the row command finished with rc=${parsed.rc} " +
                            "present=${if (parsed.present) "yes" else "no"}: ${text.trim()}" +
                            failureDetail(channel.logPath),
                    )
                }
                Log.i(TAG, "row command finished: ${text.trim()}")
            }
        }
    }

    /**
     * Runs the profile helper from the installed APK, waits for the script's status, then reads the
     * managed user id from the result file. The helper owns the marker and the profile lifecycle.
     */
    private fun setupManagedProfile(sourceDir: String): Int {
        writeChannelFile(BootstrapChannel.PROFILE_SCRIPT, profileScript(sourceDir))
        val channel = ScriptChannel(
            command = BootstrapChannel.PROFILE_COMMAND,
            startedPath = BootstrapChannel.PROFILE_STARTED,
            statusPath = BootstrapChannel.PROFILE_STATUS,
            logPath = BootstrapChannel.PROFILE_LOG,
            timeoutMs = PROFILE_RESULT_TIMEOUT_MS,
        )
        withEngineeringMode(channel.command, channel.logPath) {
            awaitScriptResult(channel) { text ->
                val parsed = parseProfileScriptStatus(text)
                if (parsed == null) {
                    throw BootstrapFailure(
                        "${channel.statusPath} does not contain rc= and timeout=: ${text.trim()}" +
                            failureDetail(channel.logPath),
                    )
                }
                if (parsed.timeout || parsed.rc != 0) {
                    throw BootstrapFailure(
                        "the profile setup script finished with rc=${parsed.rc} " +
                            "timeout=${if (parsed.timeout) "yes" else "no"}: ${text.trim()}" +
                            failureDetail(channel.logPath),
                    )
                }
                Log.i(TAG, "profile setup script finished: ${text.trim()}")
            }
        }
        val resultPath = BootstrapChannel.PROFILE_RESULT
        val result = File(resultPath)
        if (!result.isFile) {
            throw BootstrapFailure(
                "the profile setup did not write $resultPath" + failureDetail(BootstrapChannel.PROFILE_LOG),
            )
        }
        val text = readChannelFile(resultPath)
        val userId = parseProfileUserId(text)
            ?: throw BootstrapFailure(
                "$resultPath has no valid userId=: ${text.trim()}" +
                    failureDetail(BootstrapChannel.PROFILE_LOG),
            )
        Log.i(TAG, "the managed profile user is $userId")
        return userId
    }

    /** Writes the main user's system packages, one per line, sorted and deduplicated. */
    private fun writeSystemPackages(context: Context) {
        val packages = try {
            context.packageManager.getInstalledPackages(0)
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "not allowed to list the main user packages: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not list the main user packages: ${failure.describe()}",
                failure,
            )
        } catch (failure: LinkageError) {
            throw BootstrapFailure(
                "could not list the main user packages: ${failure.describe()}",
                failure,
            )
        }
        val names = SystemPackages.names(
            packages.map { packageInfo ->
                InstalledPackage(
                    name = packageInfo.packageName.orEmpty(),
                    flags = packageInfo.applicationInfo?.flags ?: 0,
                )
            },
        )
        if (names.isEmpty()) {
            throw BootstrapFailure("no system packages were found for user ${Endpoints.USER_ID}")
        }
        writeChannelFile(
            BootstrapChannel.SYSTEM_PACKAGES,
            names.joinToString(separator = "\n", postfix = "\n"),
        )
        Log.i(
            TAG,
            "wrote ${names.size} system packages to ${BootstrapChannel.SYSTEM_PACKAGES}",
        )
    }

    /**
     * Runs the page command on the bootstrap's main thread because `UiAutomation` binds its
     * connection to the calling thread. The connection is dropped on every path.
     */
    private fun withEngineeringMode(
        command: String,
        logPath: String?,
        afterSubmission: () -> Unit,
    ) {
        openEngineeringMode()
        val source = try {
            UiAutomationSource.connect()
        } catch (failure: IllegalStateException) {
            throw BootstrapFailure("could not start UiAutomation: ${failure.describe()}", failure)
        }
        try {
            driveEngineeringMode(source, command, logPath)
            afterSubmission()
        } finally {
            source.close()
        }
    }

    /**
     * Drives the automator until it has entered the command, pressed `start_btn1`, left the
     * engineering-mode screen and reports [Step.DONE]. The automator handles an `END` button by
     * ending the previous command first; completion is never read from the page.
     */
    private fun driveEngineeringMode(source: WindowSource, command: String, logPath: String?) {
        val automator = EngineerModeAutomator(source, command)
        val deadline = System.currentTimeMillis() + ENGINEER_MODE_COMMAND_TIMEOUT_MS
        while (true) {
            when (automator.tick()) {
                Step.DONE -> {
                    Log.i(TAG, "submitted \"$command\"")
                    return
                }
                Step.FAILED -> throw BootstrapFailure(
                    "the engineering mode did not submit \"$command\": " +
                        (automator.failure ?: "unknown reason") +
                        failureDetail(logPath),
                )
                else -> Unit
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw BootstrapFailure(
                    "the engineering mode did not submit \"$command\" within " +
                        "$ENGINEER_MODE_COMMAND_TIMEOUT_MS ms (step ${automator.step})" +
                        failureDetail(logPath),
                )
            }
            pause(minOf(remaining, ENGINEER_MODE_POLL_INTERVAL_MS), "driving the engineering mode")
        }
    }

    /** Recreates the channel directory and removes the markers of an earlier run. */
    private fun prepareChannelDirectory() {
        val directory = File(BootstrapChannel.DIR)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw BootstrapFailure("could not create ${BootstrapChannel.DIR}")
        }
        for (path in BootstrapChannel.STALE_OUTPUTS) {
            val stale = File(path)
            if (stale.exists() && !stale.delete()) {
                throw BootstrapFailure("could not delete the stale $path")
            }
        }
    }

    private fun writeChannelFile(path: String, text: String) {
        try {
            File(path).writeText(text)
        } catch (failure: IOException) {
            throw BootstrapFailure("could not write $path: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw BootstrapFailure("not allowed to write $path: ${failure.describe()}", failure)
        }
        Log.i(TAG, "wrote $path")
    }

    private data class ScriptChannel(
        val command: String,
        val startedPath: String,
        val statusPath: String,
        val logPath: String,
        val timeoutMs: Long,
    )

    /**
     * Waits for the script's status. A missing started marker means the page did not run the
     * script at all; a missing status means it started but did not finish. Every failure carries the
     * tail of the script's log.
     */
    private fun awaitScriptResult(channel: ScriptChannel, check: (String) -> Unit) {
        val started = File(channel.startedPath)
        val status = File(channel.statusPath)
        val deadline = System.currentTimeMillis() + channel.timeoutMs
        while (true) {
            if (status.isFile) {
                check(readChannelFile(channel.statusPath))
                return
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                if (!started.isFile) {
                    throw BootstrapFailure(
                        "the Adb shell page did not run \"${channel.command}\": " +
                            "${channel.startedPath} never appeared" +
                            failureDetail(channel.logPath),
                    )
                }
                throw BootstrapFailure(
                    "\"${channel.command}\" started but did not write ${channel.statusPath} " +
                        "within ${channel.timeoutMs} ms" +
                        failureDetail(channel.logPath),
                )
            }
            pause(
                minOf(remaining, SCRIPT_STATUS_POLL_INTERVAL_MS),
                "waiting for ${channel.statusPath}",
            )
        }
    }

    private fun readChannelFile(path: String): String = try {
        File(path).readText()
    } catch (failure: IOException) {
        throw BootstrapFailure("could not read $path: ${failure.describe()}", failure)
    } catch (failure: SecurityException) {
        throw BootstrapFailure("not allowed to read $path: ${failure.describe()}", failure)
    }

    private fun failureDetail(logPath: String?): String {
        if (logPath == null) return ""
        return "\n$logPath tail:\n${logTail(logPath)}"
    }

    private fun logTail(path: String): String {
        val log = File(path)
        if (!log.isFile) return "(no $path)"
        val lines = try {
            log.readLines()
        } catch (failure: IOException) {
            return "(cannot read $path: ${failure.describe()})"
        } catch (failure: SecurityException) {
            return "(cannot read $path: ${failure.describe()})"
        }
        if (lines.isEmpty()) return "(empty)"
        return lines.takeLast(LOG_TAIL_LINES).joinToString("\n")
    }

    private fun pause(millis: Long, what: String) {
        try {
            Thread.sleep(millis)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BootstrapFailure("interrupted while $what", interrupted)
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

    /** Installs the pushed APK with a shell-owned PackageInstaller session for [userId]. */
    private fun installApk(apkPath: String, userId: Int = Endpoints.USER_ID) {
        ShellInstaller.install(File(apkPath), Endpoints.APP_PACKAGE, userId)
    }

    /** The main user's installed App source directory, read from the shell package manager. */
    private fun installedMainSourceDir(context: Context): String {
        val info = try {
            context.packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            throw BootstrapFailure(
                "${Endpoints.APP_PACKAGE} is not installed for user ${Endpoints.USER_ID} after " +
                    "the install session: ${failure.describe()}",
                failure,
            )
        }
        return sourceDirOf(info, Endpoints.USER_ID)
    }

    /**
     * The App's installed information in [userId] through the hidden package manager. The target
     * user has its own package view, so this is never derived from the main user's install.
     */
    private fun managedPackageInfo(userId: Int): PackageInfo {
        requireValidUserId(userId)
        val packageManager = try {
            IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not get the package service: ${failure.describe()}",
                failure,
            )
        } ?: throw BootstrapFailure("the package service is unavailable")
        val info: PackageInfo? = try {
            packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0, userId)
        } catch (failure: RemoteException) {
            throw BootstrapFailure(
                "the package service failed while looking up ${Endpoints.APP_PACKAGE} in " +
                    "user $userId: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw BootstrapFailure(
                "the shell uid is not allowed to look up ${Endpoints.APP_PACKAGE} in user " +
                    "$userId: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw BootstrapFailure(
                "could not look up ${Endpoints.APP_PACKAGE} in user $userId: ${failure.describe()}",
                failure,
            )
        }
        return info ?: throw BootstrapFailure(
            "${Endpoints.APP_PACKAGE} is not installed for user $userId",
        )
    }

    private fun verifyManagedInstalled(userId: Int): String {
        val info = managedPackageInfo(userId)
        val sourceDir = sourceDirOf(info, userId)
        Log.i(
            TAG,
            "installed ${Endpoints.APP_PACKAGE} in user $userId " +
                "versionCode=${info.longVersionCode} at $sourceDir",
        )
        return sourceDir
    }

    private fun sourceDirOf(info: PackageInfo, userId: Int): String {
        val sourceDir = info.applicationInfo?.sourceDir
        if (sourceDir.isNullOrBlank()) {
            throw BootstrapFailure(
                "${Endpoints.APP_PACKAGE} in user $userId has no APK source directory",
            )
        }
        return sourceDir
    }

    private fun grantStoragePermissions(userId: Int = Endpoints.USER_ID) {
        ShellPermissions.grantStorage(userId)
        Log.i(TAG, "granted the storage permissions to ${Endpoints.APP_PACKAGE} in user $userId")
    }

    private fun configureMainCompanion(shellContext: Context) {
        grantStoragePermissions()
        allowVpnAppOp(shellContext)
        enableAccessibility()
    }

    /** Sets the App's VPN AppOp in [userId]; the App obtains its own `VpnService.prepare` consent. */
    private fun allowVpnAppOp(shellContext: Context, userId: Int = Endpoints.USER_ID) {
        ShellAppOps.allowVpn(shellContext, Endpoints.APP_PACKAGE, userId)
        Log.i(TAG, "allowed android:activate_vpn for ${Endpoints.APP_PACKAGE} in user $userId")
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

    /** Starts the managed Primary with the installer extra; its launch is part of the bootstrap. */
    private fun startManagedPrimary(userId: Int, appConfigBase64: String?) {
        val component = ComponentName(
            Endpoints.APP_PACKAGE,
            "${Endpoints.APP_PACKAGE}.SettingsActivity",
        ).flattenToShortString()
        val extra = appConfigBase64?.let { value ->
            Log.i(TAG, "passing the installer appConfig extra (${value.length} base64 chars)")
            Endpoints.EXTRA_INSTALLER_APP_CONFIG to value
        }
        val result = ShellCommands.startApp(component, extra, userId)
        if (result.succeeded && !result.output.contains("Error:")) {
            Log.i(TAG, "started $component as user $userId")
            return
        }
        throw BootstrapFailure(
            "could not start $component as user $userId: ${result.describe()}",
        )
    }

    /**
     * Submits the protocol's direct daemon command on the engineering-mode page for [userId] and
     * waits until the daemon process is visible. The command is never staged under `/sdcard`.
     */
    private fun startManagedDaemon(sourceDir: String, userId: Int) {
        val command = try {
            DaemonLaunch.command(sourceDir, userId)
        } catch (failure: IllegalArgumentException) {
            throw BootstrapFailure(
                "could not build the daemon command for user $userId: ${failure.describe()}",
                failure,
            )
        }
        withEngineeringMode(command, null) {}
        awaitDaemonVisible(userId)
    }

    private fun awaitDaemonVisible(userId: Int) {
        val deadline = System.currentTimeMillis() + DAEMON_START_TIMEOUT_MS
        while (true) {
            val result = ShellCommands.pidof(Endpoints.DAEMON_NICE_NAME)
            if (result.succeeded && parsePids(result.stdout).isNotEmpty()) {
                Log.i(
                    TAG,
                    "${Endpoints.DAEMON_NICE_NAME} for user $userId is running: " +
                        result.stdout.trim(),
                )
                return
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw BootstrapFailure(
                    "${Endpoints.DAEMON_NICE_NAME} for user $userId was not visible within " +
                        "$DAEMON_START_TIMEOUT_MS ms: ${result.output.ifEmpty { result.describe() }}",
                )
            }
            pause(minOf(remaining, DAEMON_POLL_INTERVAL_MS), "waiting for ${Endpoints.DAEMON_NICE_NAME}")
        }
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
        val sourceDir = sourceDirOf(info, Endpoints.USER_ID)
        Log.i(
            TAG,
            "installed ${Endpoints.APP_PACKAGE} versionCode=${info.longVersionCode} at $sourceDir",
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
