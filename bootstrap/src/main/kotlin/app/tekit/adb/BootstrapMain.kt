package app.tekit.adb

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.os.Process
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
private const val ENGINEER_MODE_COMMAND_TIMEOUT_MS = 60_000L
private const val ENGINEER_MODE_POLL_INTERVAL_MS = 200L
private const val DAEMON_WAIT_FLAG = "--daemon-wait-ms"
private const val DEFAULT_DAEMON_WAIT_MS = 120_000
private const val APP_CONFIG_FLAG = "--app-config"
private const val NO_COMPANION_FLAG = "--no-companion"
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
            Bootstrap.run(
                resolveApkPath(options.apkArgument),
                readAppConfig(options.appConfigPath),
                options.daemonWaitMs,
                installCompanion = options.installCompanion,
            )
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

    internal data class BootstrapOptions(
        val apkArgument: String?,
        val appConfigPath: String?,
        val daemonWaitMs: Int,
        val installCompanion: Boolean,
    )

    /**
     * `BootstrapMain [<apk>] [--app-config <path>] [--daemon-wait-ms <milliseconds>] [--no-companion]`.
     * Omitting the APK selects the `CLASSPATH` entry.
     */
    internal fun parseOptions(args: Array<String>): BootstrapOptions {
        var apkArgument: String? = null
        var appConfigPath: String? = null
        var daemonWaitMs: Int? = null
        var installCompanion = true
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (argument == APP_CONFIG_FLAG) {
                if (appConfigPath != null) {
                    throw BootstrapFailure("$APP_CONFIG_FLAG is given more than once")
                }
                val value = args.getOrNull(index + 1)
                if (value.isNullOrBlank() || value == NO_COMPANION_FLAG) {
                    throw BootstrapFailure("$APP_CONFIG_FLAG needs a file path")
                }
                appConfigPath = value
                index += 2
                continue
            }
            if (argument == DAEMON_WAIT_FLAG) {
                if (daemonWaitMs != null) {
                    throw BootstrapFailure("$DAEMON_WAIT_FLAG is given more than once")
                }
                daemonWaitMs = args.getOrNull(index + 1)
                    ?.takeIf { it.all { digit -> digit in '0'..'9' } }
                    ?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?: throw BootstrapFailure("$DAEMON_WAIT_FLAG requires a decimal integer in 1..${Int.MAX_VALUE}")
                index += 2
                continue
            }
            if (argument == NO_COMPANION_FLAG) {
                if (!installCompanion) {
                    throw BootstrapFailure("$NO_COMPANION_FLAG is given more than once")
                }
                installCompanion = false
                index += 1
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
        return BootstrapOptions(
            apkArgument,
            appConfigPath,
            daemonWaitMs ?: DEFAULT_DAEMON_WAIT_MS,
            installCompanion,
        )
    }

    /** The product version on the deployment receipt comes from this APK's Bootstrap code. */
    internal fun resolveApkPath(
        configured: String?,
        classPath: String? = System.getenv("CLASSPATH") ?: System.getProperty("java.class.path"),
    ): String {
        if (classPath.isNullOrBlank() || File.pathSeparatorChar in classPath) {
            throw BootstrapFailure("set CLASSPATH to the single tekit APK to deploy")
        }
        val apk = File(classPath)
        if (!apk.isFile) {
            throw BootstrapFailure("the bootstrap APK does not exist: ${apk.absolutePath}")
        }
        if (configured != null && (configured.isBlank() || File(configured).canonicalFile != apk.canonicalFile)) {
            throw BootstrapFailure("the APK argument must select the tekit APK on CLASSPATH")
        }
        return apk.absolutePath
    }

    /**
     * Reads the installer appConfig file as raw bytes and Base64-encodes it for the Intent extra.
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

/** Runs Primary deployment and reports the separate Daemon assistance outcome. */
private object Bootstrap {
    fun run(apkPath: String, appConfigBase64: String?, daemonWaitMs: Int, installCompanion: Boolean) {
        if (Process.myUid() != Endpoints.SHELL_UID) {
            throw BootstrapFailure("Bootstrap requires the Android ADB shell identity")
        }
        val systemContext = ShellContext.systemContext()
        val shellContext = ShellContext.shellContext(systemContext)
        val deployment = PrimaryDeployment(
            File(apkPath), systemContext, shellContext,
            ensureOemReinstallWhitelist = ::ensureInstallWhitelist,
        )
        val (managedUserId, managedSourceDir) = deployment.deploy(appConfigBase64, installCompanion)
        reportDaemonAssistance(managedUserId, managedSourceDir, daemonWaitMs)
    }

    private fun reportDaemonAssistance(userId: Int, sourceDir: String, timeoutMs: Int) {
        val submitted = runOptionalDaemonStep("optional daemon assistance failed") {
            startManagedDaemon(sourceDir, userId)
            true
        }
        val outcome = when {
            !submitted -> "failed"
            runOptionalDaemonStep("could not verify the Primary Daemon session for user $userId") {
                PrimaryDaemonObservation(userId).awaitReady(timeoutMs)
            } -> "session-ready user=$userId"
            else -> "unverified"
        }
        System.out.println("$TAG: daemon-assist $outcome")
    }

    private inline fun runOptionalDaemonStep(failureMessage: String, action: () -> Boolean): Boolean =
        try {
            action()
        } catch (failure: Exception) {
            Log.w(TAG, failureMessage, failure)
            false
        } catch (failure: LinkageError) {
            Log.w(TAG, failureMessage, failure)
            false
        }

    /** Opens the OEM engineering-mode page in Main User for optional Daemon assistance. */
    @Suppress("DEPRECATION")
    private fun openEngineeringMode() {
        val component = ComponentName(
            Endpoints.ENGINEER_MODE_PACKAGE,
            Endpoints.ENGINEER_MODE_ACTIVITY,
        )
        val intent = Intent().apply {
            setComponent(component)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val activityManager = IActivityManager.Stub.asInterface(
            ServiceManager.getService("activity"),
        ) ?: throw BootstrapFailure("the activity manager is unavailable")
        val result = try {
            activityManager.startActivityAsUser(
                null, null, intent, null, null, null, 0, 0, null, null, Endpoints.USER_ID,
            )
        } catch (failure: Exception) {
            throw BootstrapFailure(
                "could not open the engineering mode: ${failure.describe()}",
                failure,
            )
        }
        requireActivityLaunchAccepted(
            result,
            component.flattenToShortString(),
            Endpoints.USER_ID,
        )
        Log.i(TAG, "engineering mode launch accepted")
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

    /** Submits the protocol's direct daemon command on the engineering-mode page for [userId]. */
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
    }
}
