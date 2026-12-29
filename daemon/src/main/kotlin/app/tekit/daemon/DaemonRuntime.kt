package app.tekit.daemon

import android.content.Context
import android.content.pm.IPackageManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.ensure.EnsureEngine
import app.tekit.daemon.ensure.EnsureHandlers
import app.tekit.daemon.dehydrate.DehydrateHandlers
import app.tekit.daemon.install.InstallHandlers
import app.tekit.daemon.install.UninstallHandlers
import app.tekit.daemon.mdm.AppListHandlers
import app.tekit.daemon.mdm.BootCoordinator
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.mdm.MdmAppHandlers
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.MdmHandlers
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.DaemonToast
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.IflyLogin
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.SystemContext
import app.tekit.daemon.teardown.TeardownHandlers
import app.tekit.daemon.update.UpdateHandlers
import app.tekit.protocol.DaemonState
import app.tekit.protocol.AppRole
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

internal enum class StartMode {
    BOOT,
    DAEMON,
    HYDRATE,
}

/**
 * Everything the daemon instance owns: the instance lock, the system Context, the provider and
 * package services, the lifecycle, the RPC surface and the App bridge.
 *
 * Main owns [session] and [packages]; Companion has an independent [companionSession] attached
 * through its own bridge. The two roles never replace each other. [DaemonServer] routes calls by
 * caller UID, and [lastError] is the most recent unexpected handler failure for `system.status`.
 */
internal class DaemonRuntime {
    @Volatile
    var session: AppSession? = null
        private set

    /** Companion's independent AppSession; it never replaces the Main session. */
    @Volatile
    var companionSession: AppSession? = null
        private set

    @Volatile
    var packages: Packages? = null
        private set

    /**
     * The package service binder the App supplied, kept after detach so a daemon-led hydrate can
     * restore tekit and launch the App again. It is never exposed as an RPC capability.
     */
    @Volatile
    private var retainedPackageManager: IPackageManager? = null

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

    /** True once the App has written tekit's own MDM row for the attached App build. */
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

    /** The single owner of the daemon's hydration state. */
    lateinit var hydration: Hydration
        private set

    lateinit var system: Context
        private set
    lateinit var toast: DaemonToast
        private set

    lateinit var providers: ProviderClient
        private set

    lateinit var settings: SettingsStore
        private set

    lateinit var mdmCatalog: MdmCatalog
        private set

    /** The last self row written by the App; teardown uses it to restore a still-installed tekit. */
    @Volatile
    var selfRow: MdmRow? = null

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

    var companionBridge: AppBridge? = null
        private set

    lateinit var scope: CoroutineScope
        private set

    /** Held until the process exits; the exit is what frees the name for the next instance. */
    private var lock: DaemonLock? = null

    private val handoff = Handoff()

    /** Set by [takeOver] when the App process has to be rebuilt after the holder has left. */
    private var rebuildAppProcess = false

    /** Completed when the first Main or Companion session is published. */
    private val firstSession = Job()

    private lateinit var bootCoordinator: BootCoordinator

    /**
     * Takes the instance and starts serving. Returns false when a running instance stays in charge;
     * the caller exits 0 in that case. A lock that can be neither bound nor taken over is thrown to
     * the caller, which exits 1.
     */
    fun start(
        mode: StartMode,
        companionUserId: Int? = null,
        replace: Boolean = false,
    ): Boolean {
        val claim = claimInstance(mode, replace)
        if (claim == InstanceClaim.Leave) {
            return false
        }
        this.mode = mode
        cgroupDetached = CgroupDetach.detach()
        if (!cgroupDetached) {
            Log.w(TAG, "the process did not leave its launcher cgroup")
        }
        system = SystemContext.create()
        toast = DaemonToast(system)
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
        hydration = Hydration(this)
        handlers = Handlers(
            onUnexpected = { method, failure ->
                lastError = "$method: ${failure.describe()}"
                logRpcFailure(method, ErrorCode.INTERNAL, failure)
            },
            onRpcFailure = { method, failure ->
                if (failure.code.mayHaveExecuted) logRpcFailure(method, failure.code, failure)
            },
        )
        fileHandlers = FileHandlers()
        val logStreams = LogStreams()
        server = DaemonServer(
            scope,
            handlers,
            fileHandlers,
            tasks,
            logStreams,
            { session },
            { companionSession },
            firstSession,
            exclusive = { method ->
                lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS)
            },
            hydration = { hydration.state },
        )
        MdmHandlers(this).register(handlers)
        MdmAppHandlers(this).register(handlers)
        AppListHandlers(this).register(server)
        InstallHandlers(this).register(server)
        UpdateHandlers(this).register(server)
        UninstallHandlers(this).register(handlers)
        EnsureHandlers(this).register(handlers)
        TeardownHandlers(this).register(handlers)
        DehydrateHandlers(this).register(handlers)
        HydrationHandlers(this).register(handlers)
        DisplayHandlers(this).register(handlers)
        TaskHandlers(this).register(handlers)
        bootCoordinator = BootCoordinator(this)
        bridge = AppBridge(
            providers,
            server.asBinder(),
            scope,
            Endpoints.USER_ID,
            ::onAppAttached,
            ::onAppDetached,
        )
        val companionUser = companionUserId ?: CompanionProfile.ownedUserId(system)
        if (companionUser != null && companionUser != Endpoints.USER_ID) {
            companionBridge = AppBridge(
                providers,
                server.asBinder(),
                scope,
                companionUser,
                ::onCompanionAttached,
                ::onCompanionDetached,
            )
        }
        CoreHandlers(this).register(handlers)
        SystemHandlers(this).register(handlers)
        val actionKey = ActionKey(this)
        lifecycle.onExit("Action Key") { actionKey.close() }
        lifecycle.onExit("App bridge") { bridge.stop() }
        lifecycle.onExit("Companion bridge") { companionBridge?.stop() }
        lifecycle.onExit("ensure engine") { ensureEngine?.stop() }
        lifecycle.onExit("display density") { display.close() }
        lifecycle.onExit("hydration") { hydration.close() }
        val acquired = when (claim) {
            is InstanceClaim.Held -> claim.lock
            else -> takeOver()
        }
        lock = acquired
        hydration.restoreInterruptedAttempt()
        serveLock(acquired)
        // Serving starts before the first attach can arrive, so the App's policy push is not
        // refused as "still starting".
        lifecycle.startServing()
        if (mode == StartMode.HYDRATE) {
            hydration.awaitCompanionHydration()
        }
        if (rebuildAppProcess) {
            rebuildAppProcess()
        }
        bridge.start()
        companionBridge?.start()
        actionKey.start()
        Log.i(
            TAG,
            "tekit-daemon (${mode.name.lowercase()}, replace=$replace) is serving as uid ${Process.myUid()}",
        )
        return true
    }

    private fun logRpcFailure(method: String, code: ErrorCode, failure: Throwable) {
        val message = buildString {
            append("$method failed ($code)")
            // Provider and I/O exception messages can contain caller data.
            for (cause in generateSequence<Throwable>(failure) { it.cause }.take(4)) {
                append('\n').append(cause.javaClass.name)
                for (frame in cause.stackTrace.take(8)) {
                    append("\n  at ").append(frame)
                }
            }
        }
        Log.println(if (code == ErrorCode.INTERNAL) Log.ERROR else Log.WARN, TAG, message)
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
     * restart keeps the current instance serving and records the reason in `system.status`. A
     * `system.restart` that joined the same handoff still gets its reply before the exit.
     */
    fun scheduleRestartFrom(sourceDir: String) {
        scope.launch {
            delay(REPLY_GRACE_MS)
            if (restartFrom(sourceDir)) {
                scheduleExitAfterReply()
            }
        }
    }

    /**
     * Moves the instance to `STOPPING` now and exits after the reply had time to leave. Used after
     * a handoff succeeded: the new instance waits for this exit to free the lock, and no write may
     * start on this one during the grace.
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
        companionBridge?.stop()
        ensureEngine?.stop()
        if (this::lifecycle.isInitialized) {
            lifecycle.stop()
        }
        exitProcess(0)
    }

    /**
     * Starts a new daemon process from [sourceDir] and waits until it asks for the instance.
     *
     * This instance keeps the lock and keeps serving during the whole wait, because the first start
     * from a freshly installed APK can take many seconds before `main` runs. The new process asks
     * the lock holder to yield; that ends the wait with true and the caller exits, which frees the
     * lock for the new process. The lifecycle exit hooks (display trial rollback, Ensure stop,
     * bridge stop) run on that exit. When the process dies or never asks, the reason is recorded in
     * [lastError] and false is returned. A call during a running handoff returns its outcome.
     */
    fun restartFrom(sourceDir: String): Boolean {
        if (sourceDir.isBlank()) {
            return restartFailed("there is no App APK to restart from")
        }
        if (lifecycle.state == DaemonState.STOPPING) {
            return restartFailed("the daemon is stopping and cannot restart")
        }
        val builder = ProcessBuilder(
            "/system/bin/app_process",
            "/system/bin",
            "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
            MAIN_CLASS,
            ARG_DAEMON,
            ARG_REPLACE,
        )
        builder.environment()["CLASSPATH"] = sourceDir
        builder.redirectErrorStream(true)
        builder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
        val yielded = try {
            handoff.run(
                HANDOFF_TIMEOUT_MS,
                start = {
                    builder.start().also { Log.i(TAG, "started the new daemon from $sourceDir") }
                },
                isAlive = { process -> process.isAlive },
            )
        } catch (failure: IOException) {
            return restartFailed(
                "could not start the new daemon from $sourceDir: ${failure.describe()}",
            )
        }
        if (!yielded) {
            return restartFailed(
                "the new daemon from $sourceDir exited or did not ask for the instance " +
                    "within ${HANDOFF_TIMEOUT_MS}ms",
            )
        }
        Log.i(TAG, "the new daemon asked for the instance")
        return true
    }

    private fun restartFailed(message: String): Boolean {
        lastError = message
        Log.e(TAG, message)
        return false
    }

    /** Records that the App wrote tekit's own MDM row. */
    fun markSelfRegistered() {
        selfRegistered = true
    }

    /** Records that tekit's own MDM row is no longer present. */
    fun markSelfUnregistered() {
        selfRegistered = false
    }

    /** The package service kept for daemon-led hydration; null before the first App attach. */
    internal fun retainedPackages(): Packages? = retainedPackageManager?.let(::Packages)

    internal fun ensureVpnAfterUnhide(packages: Packages) {
        val engine = ensureEngine ?: EnsureEngine(this).also { ensureEngine = it }
        engine.ensureVpnAfterUnhide(packages)
    }

    /**
     * Starts Ensure with the policy the App pushed during hydration. Only [HydrationState.HYDRATED]
     * with an actual policy may start; the default policy is never used to resume hydration.
     */
    internal fun resumeEnsureAfterHydration() {
        val current = session ?: return
        if (hydration.state != HydrationState.HYDRATED) return
        val engine = ensureEngine ?: EnsureEngine(this).also { ensureEngine = it }
        if (engine.currentPolicy() == null) {
            recordError("hydrateComplete: the App did not push a policy during hydration")
            return
        }
        engine.restart(scope)
        bootCoordinator.onAppAttached(current)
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
        retainedPackageManager = session.packageManager
        val engine = ensureEngine ?: EnsureEngine(this).also { ensureEngine = it }
        packages = packageStore
        installer = Installer(packageStore, session.packageInstaller)
        this.session = session
        firstSession.complete()
        if (hydration.state == HydrationState.HYDRATED && session.role == AppRole.MAIN) {
            engine.start(scope)
            Log.i(
                TAG,
                "App ${session.packageName} ${session.versionName} (${session.versionCode}) " +
                    "attached as uid ${session.appUid}",
            )
            // Measure the baseline once per process (BootCoordinator skips a recorded one); the App
            // writes the self row and install whitelist through the owned-row path.
            bootCoordinator.onAppAttached(session)
        } else {
            Log.i(
                TAG,
                "App ${session.packageName} ${session.versionName} (${session.versionCode}) " +
                    "attached as uid ${session.appUid} role ${session.role} user ${session.userId} " +
                    "while ${hydration.state}; Ensure stays stopped",
            )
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

    private fun onCompanionAttached(session: AppSession) {
        companionSession = session
        firstSession.complete()
        val mainHidden = try {
            Packages(session.packageManager).isApplicationHidden(Endpoints.APP_PACKAGE)
        } catch (failure: Exception) {
            Log.w(TAG, "could not read Main visibility for hydration state: ${failure.describe()}", failure)
            null
        }
        hydration.reconcileCompanionEntry(mainHidden)
        Log.i(
            TAG,
            "Companion ${session.packageName} ${session.versionName} attached " +
                "as uid ${session.appUid} user ${session.userId}; Main hidden=$mainHidden",
        )
    }

    private fun onCompanionDetached() {
        if (companionSession != null) {
            Log.i(TAG, "the Companion session is gone")
        }
        companionSession = null
    }

    /**
     * Package service for the hydrate job: Companion supplies it while Main is dehydrated; once
     * Main is attached it supplies the normal operations. The retained binder is used when no live
     * session exists.
     */
    fun hydrationPackages(): Packages? {
        val manager = companionSession?.packageManager
            ?: session?.packageManager
            ?: retainedPackageManager
        return manager?.let(::Packages)
    }

    private fun serveLock(lock: DaemonLock) {
        lock.onAttachRequested = { bridge.reattach() }
        lock.onHydrateRequested = { hydration.requestHydrate() }
        lock.onYieldRequested = {
            if (!handoff.onYieldRequested()) {
                lifecycle.stop()
            }
        }
        lock.serve()
    }

    /** Binds the instance lock, or decides what to do about the instance that holds it. */
    private fun claimInstance(mode: StartMode, replace: Boolean): InstanceClaim {
        val deadline = System.nanoTime() + HYDRATE_CLAIM_TIMEOUT_MS
        while (true) {
            when (val acquisition = DaemonLock.acquire { session?.appUid }) {
                is LockAcquisition.Acquired -> return InstanceClaim.Held(acquisition.lock)
                is LockAcquisition.Failed -> throw IllegalStateException(
                    "could not take the instance lock ${Endpoints.INSTANCE_LOCK_NAME}: " +
                        acquisition.cause.describe(),
                    acquisition.cause,
                )
                LockAcquisition.InUse -> Unit
            }
            when (heldLockAction(mode, replace)) {
                HeldLockAction.REATTACH -> {
                    Log.i(TAG, "tekit-daemon is already running; asking it to attach again")
                    DaemonLock.requestAttach()
                    return InstanceClaim.Leave
                }
                HeldLockAction.TAKE_OVER -> {
                    Log.i(TAG, "taking the instance over from tekit-daemon")
                    return InstanceClaim.TakeOver
                }
                HeldLockAction.HYDRATE_HOLDER -> {
                    when (DaemonLock.requestHydrate()) {
                        HydrateAck.SCHEDULED, HydrateAck.ALREADY -> {
                            Log.i(TAG, "handed the hydrate request to tekit-daemon")
                            return InstanceClaim.Leave
                        }
                        HydrateAck.UNAVAILABLE, null -> {
                            if (System.nanoTime() >= deadline) {
                                throw IllegalStateException(
                                    "tekit-daemon did not accept the hydrate request " +
                                        "within ${HYDRATE_CLAIM_TIMEOUT_MS}ms",
                                )
                            }
                            Log.i(TAG, "tekit-daemon did not accept hydrate yet; retrying")
                            Thread.sleep(HYDRATE_CLAIM_POLL_MS)
                        }
                    }
                }
            }
        }
    }

    /**
     * Connects this instance to the App first and only then asks the holder to leave, so the App
     * has a daemon during the whole handoff. An App that cannot be reached does not block it.
     */
    private fun takeOver(): DaemonLock {
        if (mode != StartMode.HYDRATE) {
            when (bridge.announce(ANNOUNCE_TIMEOUT_MS)) {
                Announcement.ANSWERED -> Unit
                Announcement.PERSISTENT -> rebuildAppProcess = true
                Announcement.NO_ANSWER ->
                    Log.w(TAG, "the App did not answer within ${ANNOUNCE_TIMEOUT_MS}ms; taking over anyway")
            }
        }
        return DaemonLock.takeOver(TAKE_OVER_TIMEOUT_MS) { session?.appUid }
            ?: throw IllegalStateException(
                "the running tekit-daemon did not yield within ${TAKE_OVER_TIMEOUT_MS}ms",
            )
    }

    /**
     * Ends a persistent App process that runs a replaced APK. tekit leaves the OEM list first, so the
     * record the system creates next is an ordinary one. That record still has the replaced APK path:
     * its process crashes on start, and as an ordinary process it is then given up and started from
     * the installed APK. While tekit cannot be removed from the list the process is left alone,
     * because it would crash in a loop until the device restarts.
     */
    private fun rebuildAppProcess() {
        try {
            settings.removePersistentApps(listOf(Endpoints.APP_PACKAGE))
            SystemClock.sleep(PERSISTENT_LIST_GRACE_MS)
            if (settings.removePersistentApps(listOf(Endpoints.APP_PACKAGE)) != null) {
                throw RpcException(ErrorCode.INTERNAL, "tekit was still in the persistent-app list")
            }
            val dropped = providers.dropProcessRecords(Endpoints.APP_PACKAGE)
            Log.i(TAG, "rebuilding the persistent App process that runs a replaced APK: $dropped")
        } catch (failure: RpcException) {
            recordError(
                "the App still runs a replaced APK; restart the device: ${failure.describe()}",
            )
            Log.e(TAG, "could not rebuild the App process: ${failure.describe()}", failure)
        }
    }

    private sealed interface InstanceClaim {
        class Held(val lock: DaemonLock) : InstanceClaim

        /** Another instance holds the lock and has to hand it over. */
        data object TakeOver : InstanceClaim

        /** Another instance holds the lock and stays in charge. */
        data object Leave : InstanceClaim
    }

    private companion object {
        const val TAG = "tekit-daemon"
        const val MAIN_CLASS = "app.tekit.daemon.DaemonMain"
        const val ARG_DAEMON = "daemon"
        const val REPLY_GRACE_MS = 500L

        /** Covers an App restart and the hash of the whole APK in its first reply. */
        const val ANNOUNCE_TIMEOUT_MS = 30_000L

        /** Covers the slow first `app_process` start from a new APK and the announce to the App. */
        const val HANDOFF_TIMEOUT_MS = Methods.RESTART_TIMEOUT_MS

        /** Lets the system see the changed persistent-app list before it creates a process record. */
        const val PERSISTENT_LIST_GRACE_MS = 1_000L

        /** Bounds the wait for the holder's reply grace and exit hooks. */
        const val TAKE_OVER_TIMEOUT_MS = 35_000L
        const val HYDRATE_CLAIM_TIMEOUT_MS = 10_000L
        const val HYDRATE_CLAIM_POLL_MS = 100L
        const val ARG_REPLACE = "--replace"

        /** How long a hydrate entry waits for an equal/newer holder to accept the request. */
    }
}
