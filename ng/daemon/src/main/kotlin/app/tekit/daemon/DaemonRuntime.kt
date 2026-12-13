package app.tekit.daemon

import android.content.Context
import android.os.Process
import android.util.Log
import app.tekit.daemon.ensure.EnsureEngine
import app.tekit.daemon.ensure.EnsureHandlers
import app.tekit.daemon.install.InstallHandlers
import app.tekit.daemon.install.UninstallHandlers
import app.tekit.daemon.mdm.AppListHandlers
import app.tekit.daemon.mdm.BootCoordinator
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.MdmHandlers
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.IflyLogin
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.SystemContext
import app.tekit.daemon.teardown.TeardownHandlers
import app.tekit.daemon.update.UpdateHandlers
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.describe
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

internal enum class StartMode {
    BOOT,
    DAEMON,
}

/**
 * Everything the daemon instance owns: the instance lock, the system Context, the provider and
 * package services, the lifecycle, the RPC surface and the App bridge.
 *
 * The runtime publishes at most one [session]. [onAppAttached] replaces it and builds the package
 * wrappers; [onAppDetached] withdraws it, so [DaemonServer] refuses calls from a dead App process.
 * [lastError] is the most recent unexpected handler failure and is reported by `system.status`.
 */
internal class DaemonRuntime {
    @Volatile
    var session: AppSession? = null
        private set

    @Volatile
    var packages: Packages? = null
        private set

    @Volatile
    var installer: Installer? = null
        private set

    /** Created on the first App attach; it outlives the attachment and is stopped on exit. */
    @Volatile
    var ensureEngine: EnsureEngine? = null
        private set

    @Volatile
    var cgroupDetached: Boolean = false
        private set

    /** True once the boot path has asserted tekit's own MDM row for the attached App build. */
    @Volatile
    var selfRegistered: Boolean = false
        private set

    /** The display density measured at boot, or null when the measurement failed. */
    @Volatile
    var displayBaseline: Int? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    var mode: StartMode = StartMode.DAEMON
        private set

    lateinit var lifecycle: Lifecycle
        private set

    lateinit var system: Context
        private set

    lateinit var providers: ProviderClient
        private set

    lateinit var settings: SettingsStore
        private set

    lateinit var mdmCatalog: MdmCatalog
        private set

    lateinit var helperPolicy: HelperPolicyStore
        private set

    lateinit var appOps: AppOps
        private set

    lateinit var display: DisplayDensity
        private set

    lateinit var tasks: SystemTasks
        private set

    lateinit var iflyLogin: IflyLogin
        private set

    lateinit var handlers: Handlers
        private set

    lateinit var fileHandlers: FileHandlers
        private set

    lateinit var server: DaemonServer
        private set

    lateinit var bridge: AppBridge
        private set

    lateinit var scope: CoroutineScope
        private set

    private var lock: DaemonLock? = null

    private lateinit var bootCoordinator: BootCoordinator

    /**
     * Acquires the instance and starts serving. Returns false when another instance holds the lock;
     * the caller exits 0 in that case. A startup failure is thrown to the caller, which exits 1.
     */
    fun start(mode: StartMode): Boolean {
        val acquired = DaemonLock.acquire { session?.appUid } ?: run {
            Log.i(TAG, "another tekit-daemon instance holds ${Endpoints.INSTANCE_LOCK_NAME}")
            return false
        }
        lock = acquired
        this.mode = mode
        cgroupDetached = CgroupDetach.detach(Endpoints.DAEMON_NICE_NAME)
        if (!cgroupDetached) {
            Log.w(TAG, "the process did not leave its launcher cgroup")
        }
        system = SystemContext.create()
        providers = ProviderClient()
        settings = SettingsStore(providers)
        mdmCatalog = MdmCatalog(providers)
        helperPolicy = HelperPolicyStore(providers)
        appOps = AppOps(system)
        display = DisplayDensity()
        tasks = SystemTasks(this)
        iflyLogin = IflyLogin(providers)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lifecycle = Lifecycle()
        handlers = Handlers { method, failure ->
            lastError = "$method: ${failure.describe()}"
            Log.e(TAG, "unexpected failure in $method", failure)
        }
        fileHandlers = FileHandlers()
        val logStreams = LogStreams()
        server = DaemonServer(scope, handlers, fileHandlers, tasks, logStreams) { session }
        MdmHandlers(this).register(handlers)
        AppListHandlers(this).register(server)
        InstallHandlers(this).register(server)
        UpdateHandlers(this).register(server)
        UninstallHandlers(this).register(handlers)
        EnsureHandlers(this).register(handlers)
        TeardownHandlers(this).register(handlers)
        DisplayHandlers(this).register(handlers)
        TaskHandlers(this).register(handlers)
        bootCoordinator = BootCoordinator(this)
        bridge = AppBridge(providers, server.asBinder(), scope, ::onAppAttached, ::onAppDetached)
        CoreHandlers(this).register(handlers)
        SystemHandlers(this).register(handlers)
        lifecycle.onExit("App bridge") { bridge.stop() }
        lifecycle.onExit("ensure engine") { ensureEngine?.stop() }
        lifecycle.onExit("display density") { display.close() }
        serveLock(acquired)
        bridge.start()
        lifecycle.startServing()
        Log.i(TAG, "tekit-daemon (${mode.name.lowercase()}) is serving as uid ${Process.myUid()}")
        return true
    }

    /**
     * Schedules the normal shutdown after the current RPC reply has had time to reach the App.
     *
     * `system.stop` is exclusive like teardown: the instance stays held through the grace period, so
     * a teardown that starts meanwhile waits and then gets UNAVAILABLE, and this shutdown wins.
     */
    fun scheduleShutdown() {
        val exclusive = lifecycle.exclusive(SHUTDOWN_OPERATION, EXCLUSIVE_TIMEOUT_MS)
        scope.launch {
            try {
                delay(REPLY_GRACE_MS)
                shutdown()
            } finally {
                exclusive.close()
            }
        }
    }

    /** Schedules a restart from the attached App's APK after the reply has had time to be sent. */
    fun scheduleRestartFromCurrentApk() {
        scope.launch {
            delay(REPLY_GRACE_MS)
            restartFromCurrentApk()
        }
    }

    /**
     * Schedules a restart from [sourceDir] after the reply has had time to be sent. Used by
     * `update.install`, whose reply must leave the daemon before the process is replaced.
     */
    fun scheduleRestartFrom(sourceDir: String) {
        scope.launch {
            delay(REPLY_GRACE_MS)
            restartFrom(sourceDir)
        }
    }

    /**
     * Stops the bridge, then the lifecycle; the lifecycle runs the exit hooks and exits the process.
     * The teardown handler calls this from the daemon scope after its reply; [Lifecycle.stop] moves
     * the instance to `STOPPING` without waiting for a held exclusive, so neither side blocks the
     * other.
     */
    fun shutdown() {
        Log.i(TAG, "shutting down")
        if (this::bridge.isInitialized) {
            bridge.stop()
        }
        ensureEngine?.stop()
        if (this::lifecycle.isInitialized) {
            lifecycle.stop()
        }
        exitProcess(0)
    }

    /** Restarts from the attached App's APK; the update path passes the new APK directly. */
    fun restartFromCurrentApk() {
        val sourceDir = session?.sourceDir
        if (sourceDir.isNullOrBlank()) {
            val message = "there is no attached App APK to restart from"
            lastError = message
            Log.e(TAG, message)
            return
        }
        restartFrom(sourceDir)
    }

    /**
     * Starts a new daemon process from [sourceDir] and exits this one.
     *
     * The lock is released before the new process starts so it can take the instance; if starting
     * fails or the new process dies during the settle delay, this instance takes the lock back and
     * keeps serving. The process then exits directly, not through [Lifecycle.stop]: the exit hooks
     * would tear down state that the new instance now owns.
     */
    fun restartFrom(sourceDir: String) {
        if (sourceDir.isBlank()) {
            val message = "there is no App APK to restart from"
            lastError = message
            Log.e(TAG, message)
            return
        }
        val builder = ProcessBuilder(
            "/system/bin/app_process",
            "/system/bin",
            "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
            MAIN_CLASS,
            ARG_DAEMON,
        )
        builder.environment()["CLASSPATH"] = sourceDir
        builder.redirectErrorStream(true)
        builder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
        lock?.close()
        lock = null
        val process = try {
            builder.start()
        } catch (failure: IOException) {
            val message = "could not start the new daemon from $sourceDir: ${failure.describe()}"
            lastError = message
            Log.e(TAG, message, failure)
            reacquireLock()
            return
        }
        Log.i(TAG, "started the new daemon from $sourceDir")
        try {
            Thread.sleep(RESTART_SETTLE_MS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!process.isAlive) {
            val message = "the new daemon exited during its startup"
            lastError = message
            Log.e(TAG, message)
            reacquireLock()
            return
        }
        exitProcess(0)
    }

    /** Records that the boot path asserted tekit's own MDM row. */
    fun markSelfRegistered() {
        selfRegistered = true
    }

    /** Records the display density measured at boot as the reference for density trials. */
    fun recordDisplayBaseline(density: Int) {
        displayBaseline = density
    }

    /** Records a boot-step failure so `system.status` reports it like a handler failure. */
    fun recordError(message: String) {
        lastError = message
    }

    private fun onAppAttached(session: AppSession) {
        val packageStore = Packages(session.packageManager)
        val engine = ensureEngine ?: EnsureEngine(this).also { ensureEngine = it }
        packages = packageStore
        installer = Installer(packageStore, session.packageInstaller)
        this.session = session
        engine.start(scope)
        Log.i(
            TAG,
            "App ${session.packageName} ${session.versionName} (${session.versionCode}) " +
                "attached as uid ${session.appUid}",
        )
        if (mode == StartMode.BOOT) {
            bootCoordinator.onAppAttached(session)
        }
    }

    private fun onAppDetached() {
        if (session != null) {
            Log.i(TAG, "the App session is gone")
        }
        session = null
        packages = null
        installer = null
    }

    private fun serveLock(lock: DaemonLock) {
        lock.onAttachRequested = { bridge.reattach() }
        lock.onYieldRequested = { lifecycle.stop() }
        lock.serve()
    }

    private fun reacquireLock() {
        val reacquired = DaemonLock.acquire { session?.appUid }
        if (reacquired == null) {
            Log.e(TAG, "could not take the instance lock back after the restart failed")
            exitProcess(1)
        }
        lock = reacquired
        serveLock(reacquired)
        Log.w(TAG, "kept the current daemon after the restart failed")
    }

    private companion object {
        const val TAG = "tekit-daemon"
        const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
        const val ARG_DAEMON = "daemon"
        const val SHUTDOWN_OPERATION = "system.stop"
        const val EXCLUSIVE_TIMEOUT_MS = 5_000L
        const val REPLY_GRACE_MS = 500L
        const val RESTART_SETTLE_MS = 1_000L
    }
}
