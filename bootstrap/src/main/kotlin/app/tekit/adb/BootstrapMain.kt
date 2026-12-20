package app.tekit.adb

import android.content.ComponentName
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.net.LocalServerSocket
import android.os.Looper
import android.os.Process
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
private const val DAEMON_START_TIMEOUT_MS = 60_000L
private const val DAEMON_POLL_INTERVAL_MS = 500L
private const val BOOTSTRAP_APK_DIR = "/data/local/tmp"
private const val APP_CONFIG_FLAG = "--app-config"
private const val MAX_APP_CONFIG_BYTES = 64 * 1024

/** An expected bootstrap failure; the message is written for the host operator. */
internal class BootstrapFailure(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * `app_process` entrypoint of the shell-side bootstrap (uid 2000).
 *
 * Bootstrap installs Primary in a new Android work profile or a ready tekit-managed profile.
 * It verifies the Profile Owner, records the target, and waits for the Primary startup receipt.
 * It reports daemon assistance after formal deployment.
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
        if (Process.myUid() != Endpoints.SHELL_UID) {
            throw BootstrapFailure("Bootstrap requires the Android ADB shell identity")
        }
        val systemContext = ShellContext.systemContext()
        // The system Context reports `android` (uid 1000); settings and AppOps must be attributed
        // to com.android.shell (uid 2000), so they use its package Context.
        val shellContext = ShellContext.shellContext(systemContext)
        val metadata = ApkMetadata.read(systemContext.packageManager, apkPath)
        if (metadata.packageName != Endpoints.APP_PACKAGE) {
            throw BootstrapFailure(
                "the pushed APK installs ${metadata.packageName}, not ${Endpoints.APP_PACKAGE}",
            )
        }
        Log.i(
            TAG,
            "APK ${metadata.packageName} versionCode=${metadata.versionCode} " +
                "versionName=${metadata.versionName} size=${metadata.size} md5=${metadata.md5} " +
                "signature=${metadata.signature}",
        )

        val deployment = deploymentLock().use {
            holdDeploymentWakeLock(shellContext, warn = ::warnWakeLock) { requireWakeLock ->
                requireMainUserUnlocked(shellContext)
                val profiles = ProvisionedProfile(AndroidProfilePlatform(shellContext))
                val installed = profiles.installPrimary(requireWakeLock) { userId, freshProfile ->
                    if (freshProfile) {
                        ShellInstaller.installForNewProfile(
                            File(apkPath), Endpoints.APP_PACKAGE, userId, shellContext.packageName,
                        )
                    } else {
                        ensureInstallWhitelist()
                        installApk(apkPath, userId)
                    }
                    verifyManagedInstalled(userId, metadata.versionCode)
                }
                requireWakeLock()
                grantStoragePermissions(installed.userId)
                allowVpnAppOp(shellContext, installed.userId)
                requireMainUserUnlocked(shellContext)
                requireWakeLock()
                val startup = PrimaryStartup(installed.userId, metadata.versionCode)
                startManagedPrimary(installed.userId, appConfigBase64, startup.request)
                startup.awaitReceipt()
                installed
            }
        }
        val (managedUserId, managedSourceDir) = deployment
        System.out.println("$TAG: primary-ready user=$managedUserId versionCode=${metadata.versionCode}")
        System.out.flush()
        reportDaemonAssistance { startManagedDaemon(managedSourceDir, managedUserId) }
        removePushedApk(apkPath)
    }

    private fun deploymentLock(): LocalServerSocket = try {
        LocalServerSocket("${Endpoints.APP_PACKAGE}.primary-deployment")
    } catch (failure: IOException) {
        throw BootstrapFailure("Could not reserve the device's Primary deployment lock (${failure.describe()})", failure)
    }

    private fun warnWakeLock(message: String) {
        Log.w(TAG, message)
        System.err.println("$TAG: $message")
    }

    private fun reportDaemonAssistance(start: () -> Unit) {
        val outcome = try {
            start()
            "process-observed"
        } catch (failure: Exception) {
            Log.w(TAG, "optional daemon assistance failed", failure)
            "failed"
        } catch (failure: LinkageError) {
            Log.w(TAG, "optional daemon assistance failed", failure)
            "failed"
        }
        System.out.println("$TAG: daemon-assist $outcome")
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

    /** Runs the page command on the main thread that owns the UiAutomation connection. */
    private fun withEngineeringMode(command: String) {
        openEngineeringMode()
        val source = try {
            UiAutomationSource.connect()
        } catch (failure: IllegalStateException) {
            throw BootstrapFailure("could not start UiAutomation: ${failure.describe()}", failure)
        }
        try {
            driveEngineeringMode(source, command)
        } finally {
            source.close()
        }
    }

    /**
     * Drives the automator until it has entered the command, pressed `start_btn1`, left the
     * engineering-mode screen and reports [Step.DONE]. The automator handles an `END` button by
     * ending the previous command first; completion is never read from the page.
     */
    private fun driveEngineeringMode(source: WindowSource, command: String) {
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
                        (automator.failure ?: "unknown reason"),
                )
                else -> Unit
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw BootstrapFailure(
                    "the engineering mode did not submit \"$command\" within " +
                        "$ENGINEER_MODE_COMMAND_TIMEOUT_MS ms (step ${automator.step})",
                )
            }
            pause(minOf(remaining, ENGINEER_MODE_POLL_INTERVAL_MS), "driving the engineering mode")
        }
    }

    private fun pause(millis: Long, what: String) {
        try {
            Thread.sleep(millis)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BootstrapFailure("interrupted while $what", interrupted)
        }
    }

    /** `install_whitelist` is `;a;b;`; only the missing App entry is appended. */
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
    private fun installApk(apkPath: String, userId: Int) {
        ShellInstaller.install(File(apkPath), Endpoints.APP_PACKAGE, userId)
    }

    /**
     * The App's installed information in [userId] through the hidden package manager. The managed
     * user has its own package view; the bootstrap never installs or verifies the App for the main
     * user.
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

    private fun verifyManagedInstalled(userId: Int, expectedVersionCode: Int): String {
        val info = managedPackageInfo(userId)
        if (info.longVersionCode != expectedVersionCode.toLong()) {
            throw BootstrapFailure(
                "installed APK in user $userId has versionCode ${info.longVersionCode}; expected $expectedVersionCode",
            )
        }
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

    private fun grantStoragePermissions(userId: Int) {
        ShellPermissions.grantStorage(userId)
        Log.i(TAG, "granted the storage permissions to ${Endpoints.APP_PACKAGE} in user $userId")
    }

    /** Sets the App's VPN AppOp in [userId]; the App obtains its own `VpnService.prepare` consent. */
    private fun allowVpnAppOp(shellContext: Context, userId: Int) {
        ShellAppOps.allowVpn(shellContext, Endpoints.APP_PACKAGE, userId)
        Log.i(TAG, "allowed android:activate_vpn for ${Endpoints.APP_PACKAGE} in user $userId")
    }

    /** Starts the managed Primary with the installer extra; its launch is part of the bootstrap. */
    private fun startManagedPrimary(userId: Int, appConfigBase64: String?, startupRequest: String) {
        val component = ComponentName(
            Endpoints.APP_PACKAGE,
            "${Endpoints.APP_PACKAGE}.SettingsActivity",
        ).flattenToShortString()
        val extras = buildList {
            add(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST to startupRequest)
            appConfigBase64?.let { value ->
                Log.i(TAG, "passing the installer appConfig extra (${value.length} base64 chars)")
                add(Endpoints.EXTRA_INSTALLER_APP_CONFIG to value)
            }
        }
        val result = ShellCommands.startApp(component, extras, userId)
        val failure = when {
            result.timedOut || result.output.contains("Status: timeout") -> "am start timed out"
            !result.succeeded -> "am start exited with code ${result.exitCode}"
            result.output.contains("Error:") -> "Android refused the activity start"
            else -> null
        }
        if (failure != null) throw BootstrapFailure("could not start $component as user $userId: $failure")
        Log.i(TAG, "requested start of $component as user $userId")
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
        withEngineeringMode(command)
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

    private fun removePushedApk(apkPath: String) {
        val apk = File(apkPath)
        if (!apk.absolutePath.startsWith("$BOOTSTRAP_APK_DIR/")) {
            Log.i(TAG, "not deleting $apkPath: it is not under $BOOTSTRAP_APK_DIR")
            return
        }
        try {
            if (!apk.delete()) {
                Log.w(TAG, "could not delete the pushed APK $apkPath; the host script removes it")
            }
        } catch (failure: SecurityException) {
            Log.w(TAG, "could not delete the pushed APK $apkPath; the host script removes it", failure)
        }
    }
}
