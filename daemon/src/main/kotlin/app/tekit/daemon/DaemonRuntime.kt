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
import app.tekit.daemon.mdm.MdmAppHandlers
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
import app.tekit.daemon.system.VpnRestoreHandlers
import app.tekit.daemon.teardown.TeardownHandlers
import app.tekit.daemon.update.UpdateHandlers
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.describe
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

    /** True once the startup path has asserted tekit's own MDM row for the attached App build. */
    @Volatile
    var selfRegistered: Boolean = false
        private set

    /** The display density measured at startup, or null when the measurement failed. */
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

    /** Guards against two restarts spawning two children; reset when the current instance keeps serving. */
    private val restarting = AtomicBoolean(false)

    private lateinit var bootCoordinator: BootCoordinator

    /**
     * Acquires the instance and starts serving. Returns false when another instance holds the lock;
     * the caller exits 0 in that case. A real bind failure is thrown to the caller, which exits 1.
     */
    fun start(mode: StartMode): Boolean {
        val acquired = when (val acquisition = DaemonLock.acquire { session?.appUid }) {
            is LockAcquisition.Acquired -> acquisition.lock
            LockAcquisition.InUse -> {
                Log.i(TAG, "another tekit-daemon instance holds ${Endpoints.INSTANCE_LOCK_NAME}")
                return false
            }
            is LockAcquisition.Failed -> throw IllegalStateException(
                "could not take the instance lock ${Endpoints.INSTANCE_LOCK_NAME}: " +
                    acquisition.cause.describe(),
                acquisition.cause,
            )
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
        display = DisplayDensity { session?.windowManager }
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
        server = DaemonServer(scope, handlers, fileHandlers, tasks, logStreams, { session }) { method ->
            lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS)
        }
        MdmHandlers(this).register(handlers)
        MdmAppHandlers(this).register(handlers)
        AppListHandlers(this).register(server)
        InstallHandlers(this).register(server)
        UpdateHandlers(this).register(server)
        UninstallHandlers(this).register(handlers)
        EnsureHandlers(this).register(handlers)
        VpnRestoreHandlers(this).register(handlers)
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
        // Serving starts before the first attach can arrive, so the App's policy push is not
        // refused as "still starting".
        lifecycle.startServing()
        bridge.start()
        Log.i(
            TAG,
            "tekit-daemon ${DaemonVersion.name} (${DaemonVersion.code}, ${mode.name.lowercase()}) " +
                "is serving as uid ${Process.myUid()}",
        )
        return true
    }

    /**
     * Schedules the normal shutdown after the current RPC reply has had time to reach the App.
     *
     * `system.stop` runs under the dispatcher's exclusive gate; this method moves the instance to
     * `STOPPING` immediately, so no further write can start during the reply grace, and exits after
     * it. The gate's close cannot move a stopping instance back to serving.
     */
    fun scheduleShutdown() {
        lifecycle.beginStopping()
        scope.launch {
            delay(REPLY_GRACE_MS)
            shutdown()
        }
    }

    /**
     * Schedules a restart from [sourceDir] after the reply has had time to be sent. Used by
     * `update.install`, whose reply must leave the daemon before the process is replaced. A failed
     * restart keeps the current instance serving and records the reason in `system.status`.
     */
    fun scheduleRestartFrom(sourceDir: String) {
        scope.launch {
            delay(REPLY_GRACE_MS)
            if (restartFrom(sourceDir)) {
                lifecycle.stop()
            }
        }
    }

    /**
     * Moves the instance to `STOPPING` now and exits after the reply had time to leave. Used after
     * `system.restart` succeeded: the new instance already holds the lock, and no write may start on
     * this one during the grace.
     */
    fun scheduleExitAfterReply() {
        lifecycle.beginStopping()
        scope.launch {
            delay(REPLY_GRACE_MS)
            lifecycle.stop()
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

    /**
     * Starts a new daemon process from [sourceDir] and waits until it owns the instance.
     *
     * The lock is released before the new process starts so it can take the instance. The old
     * instance then waits until the child holds the instance lock, not merely until it is alive: a
     * live child that cannot serve leaves no daemon behind. On failure this instance takes the lock
     * back, keeps serving, records the reason in [lastError] and returns false; the caller then
     * reports the failure instead of exiting. On success the caller exits; the lifecycle exit hooks
     * (display trial rollback, Ensure stop, bridge stop) run on that exit, so a restart cannot leave
     * the trial density applied or the ensure loop writing behind the new instance.
     */
    fun restartFrom(sourceDir: String): Boolean {
        if (sourceDir.isBlank()) {
            val message = "there is no App APK to restart from"
            lastError = message
            Log.e(TAG, message)
            return false
        }
        if (!restarting.compareAndSet(false, true)) {
            lastError = "a daemon restart is already in progress"
            Log.w(TAG, lastError!!)
            return false
        }
        if (lifecycle.state == DaemonState.STOPPING) {
            restarting.set(false)
            lastError = "the daemon is stopping and cannot restart"
            Log.i(TAG, lastError!!)
            return false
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
            return keepServingAfterFailedRestart()
        }
        Log.i(TAG, "started the new daemon from $sourceDir")
        if (awaitNewInstance(process)) {
            Log.i(TAG, "the new daemon holds the instance lock")
            return true
        }
        val message = "the new daemon did not take ${Endpoints.INSTANCE_LOCK_NAME} " +
            "within ${RESTART_LOCK_TIMEOUT_MS}ms"
        lastError = message
        Log.e(TAG, message)
        return keepServingAfterFailedRestart()
    }

    /**
     * Waits until the child answers on the instance lock. False when it died or the lock stayed
     * unclaimed for [RESTART_LOCK_TIMEOUT_MS]; the caller then either keeps the instance or, when a
     * late claim shows another instance owns it, exits normally.
     */
    private fun awaitNewInstance(process: java.lang.Process): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RESTART_LOCK_TIMEOUT_MS)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) {
                return false
            }
            if (DaemonLock.probe()) {
                return true
            }
            try {
                Thread.sleep(RESTART_LOCK_POLL_MS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return DaemonLock.probe()
    }

    /** Records that the startup path asserted tekit's own MDM row. */
    fun markSelfRegistered() {
        selfRegistered = true
    }

    /** Records the display density measured at startup as the reference for density trials. */
    fun recordDisplayBaseline(density: Int) {
        displayBaseline = density
    }

    /** Records a startup-step failure so `system.status` reports it like a handler failure. */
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
        // Both entrypoints run the same idempotent startup: the self row and whitelist must be
        // asserted for an instance started by the restart path too, and the baseline is measured
        // once per process (BootCoordinator skips a recorded one).
        bootCoordinator.onAppAttached(session)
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

    /**
     * Settles a failed restart. Returns true when another instance owns the lock after all, so the
     * caller can exit through its normal reply path; false when this instance kept serving; exits 1
     * when the lock can be neither re-taken nor accounted for.
     */
    private fun keepServingAfterFailedRestart(): Boolean =
        when (val acquisition = DaemonLock.acquire { session?.appUid }) {
            is LockAcquisition.Acquired -> {
                lock = acquisition.lock
                restarting.set(false)
                serveLock(acquisition.lock)
                Log.w(TAG, "kept the current daemon after the restart failed; reported as an error")
                false
            }
            LockAcquisition.InUse -> {
                // The new instance bound the lock just after the wait gave up: it is serving, so
                // this instance exits through the caller's normal path and the hooks still run.
                Log.i(TAG, "another daemon owns the instance lock; this instance exits")
                true
            }
            is LockAcquisition.Failed -> {
                Log.e(
                    TAG,
                    "could not take the instance lock back after the restart failed: " +
                        acquisition.cause.describe(),
                )
                exitProcess(1)
            }
        }

    private companion object {
        const val TAG = "tekit-daemon"
        const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
        const val ARG_DAEMON = "daemon"
        const val REPLY_GRACE_MS = 500L
        const val RESTART_LOCK_TIMEOUT_MS = 3_000L
        const val RESTART_LOCK_POLL_MS = 50L
    }
}
