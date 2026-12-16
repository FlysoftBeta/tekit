package app.tekit.daemon

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.companion.CompanionRemoveHandlers
import app.tekit.daemon.ensure.EnsureEngine
import app.tekit.daemon.ensure.EnsureHandlers
import app.tekit.daemon.ensure.PolicyScope
import app.tekit.daemon.ensure.mainScopeAppUid
import app.tekit.daemon.ensure.stopEnsureEngines
import app.tekit.daemon.install.InstallHandlers
import app.tekit.daemon.install.UninstallHandlers
import app.tekit.daemon.mdm.AppListHandlers
import app.tekit.daemon.mdm.BootCoordinator
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.mdm.MdmAppHandlers
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.MdmHandlers
import app.tekit.daemon.profile.ManagedProfileDeleteHandlers
import app.tekit.daemon.profile.ProfileHandlers
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.IflyLogin
import app.tekit.daemon.system.Installer
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.SystemContext
import app.tekit.daemon.system.VpnRestoreHandlers
import app.tekit.daemon.update.UpdateHandlers
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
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
}

/**
 * Everything the daemon instance owns: the instance lock, the system Context, the provider and
 * package services, the lifecycle, the RPC surface and the App bridge.
 *
 * The runtime publishes at most one [session] for [targetUserId]. [onAppAttached] replaces it and
 * builds the package wrappers for that user and for the main-user OEM calls; [onAppDetached]
 * withdraws it, so [DaemonServer] refuses calls from a dead App process. [lastError] is the most
 * recent unexpected handler failure and is reported by `system.status`.
 */
internal class DaemonRuntime {
    @Volatile
    var session: AppSession? = null
        private set

    /** The main-user companion App; present only while the daemon targets another user. */
    @Volatile
    var companionSession: AppSession? = null
        private set

    /** The user the Primary App runs as. Set before the instance lock is claimed. */
    @Volatile
    var targetUserId: Int = Endpoints.USER_ID
        private set

    @Volatile
    var packages: Packages? = null
        private set

    @Volatile
    var installer: Installer? = null
        private set

    /** Package services for main-user-only OEM calls such as the MDM catalogue and its installs. */
    @Volatile
    var mainPackages: Packages? = null
        private set

    @Volatile
    var mainInstaller: Installer? = null
        private set

    /** The target user's ensure engine; created on the first App attach and stopped on exit. */
    @Volatile
    var ensureEngine: EnsureEngine? = null
        private set

    /**
     * The main user's ensure engine; created on the first primary App attach of an instance
     * targeting another user and stopped on exit.
     */
    @Volatile
    var mainEnsureEngine: EnsureEngine? = null
        private set

    @Volatile
    var cgroupDetached: Boolean = false
        private set

    /** True once the startup path has asserted tekit's own MDM row for the attached App build. */
    @Volatile
    var selfRegistered: Boolean = false
        private set

    /**
     * The main-user display density measured once, at startup or on the first measurement request;
     * null until it is measured.
     */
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

    lateinit var mainSettings: SettingsStore
        private set

    lateinit var mdmCatalog: MdmCatalog
        private set

    lateinit var helperPolicy: HelperPolicyStore
        private set

    lateinit var appOps: AppOps
        private set

    /** The display density owner for the target user. */
    lateinit var display: DisplayDensity
        private set

    /** The display density owner for the main user, driven when the target is another user. */
    lateinit var mainDisplay: DisplayDensity
        private set

    lateinit var tasks: SystemTasks
        private set

    lateinit var iflyLogin: IflyLogin
        private set

    lateinit var handlers: Handlers
        private set

    lateinit var fileHandlers: FileHandlers
        private set

    /** The single main-user TUN descriptor offered by the companion and taken by the primary. */
    private lateinit var companionTun: CompanionTun<ParcelFileDescriptor>

    lateinit var server: DaemonServer
        private set

    lateinit var bridge: AppBridge
        private set

    /** The bridge for the main-user companion; absent when this daemon targets the main user. */
    private var companionBridge: AppBridge? = null

    lateinit var scope: CoroutineScope
        private set

    /** Held until the process exits; the exit is what frees the name for the next instance. */
    private var lock: DaemonLock? = null

    private val handoff = Handoff()

    /** Set by [takeOver] when the App process has to be rebuilt after the holder has left. */
    private var rebuildAppProcess = false

    /** Completed when the first [session] is published. */
    private val firstSession = Job()

    private lateinit var bootCoordinator: BootCoordinator

    /**
     * Takes the instance and starts serving. Returns false when a running instance stays in charge;
     * the caller exits 0 in that case. A lock that can be neither bound nor taken over is thrown to
     * the caller, which exits 1.
     */
    fun start(mode: StartMode, targetUserId: Int = Endpoints.USER_ID): Boolean {
        this.targetUserId = targetUserId
        val claim = claimInstance(mode)
        if (claim == InstanceClaim.Leave) {
            return false
        }
        this.mode = mode
        cgroupDetached = CgroupDetach.detach(Endpoints.DAEMON_NICE_NAME)
        if (!cgroupDetached) {
            Log.w(TAG, "the process did not leave its launcher cgroup")
        }
        system = SystemContext.create()
        providers = ProviderClient()
        settings = SettingsStore(providers, targetUserId)
        mainSettings = SettingsStore(providers, Endpoints.USER_ID)
        mdmCatalog = MdmCatalog(providers)
        helperPolicy = HelperPolicyStore(providers)
        appOps = AppOps(system)
        display = DisplayDensity({ session?.windowManager }, targetUserId)
        mainDisplay = DisplayDensity({ session?.windowManager }, Endpoints.USER_ID)
        tasks = SystemTasks(this)
        iflyLogin = IflyLogin(providers)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lifecycle = Lifecycle()
        handlers = Handlers { method, failure ->
            lastError = "$method: ${failure.describe()}"
            Log.e(TAG, "unexpected failure in $method", failure)
        }
        fileHandlers = FileHandlers()
        companionTun = androidCompanionTun()
        val logStreams = LogStreams()
        val companionOwners = CompanionOwnerLookup.over(providers) { failure ->
            Log.i(
                TAG,
                "the main-user App could not resolve a connection owner: ${failure.describe()}",
            )
        }
        server = DaemonServer(
            scope = scope,
            handlers = handlers,
            fileHandlers = fileHandlers,
            tasks = tasks,
            logs = logStreams,
            companionTun = companionTun,
            companionOwners = companionOwners,
            session = { session },
            companionSession = { companionSession },
            firstSession = firstSession,
        ) { method ->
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
        CompanionRemoveHandlers(this).register(handlers)
        ManagedProfileDeleteHandlers(this).register(handlers)
        DisplayHandlers(this).register(handlers)
        TaskHandlers(this).register(handlers)
        ProfileHandlers(this).register(handlers)
        bootCoordinator = BootCoordinator(this)
        val bridgeTargets = daemonBridgeTargets(targetUserId)
        bridge = AppBridge(
            providers = providers,
            daemon = server.asBinder(),
            scope = scope,
            providerUserId = bridgeTargets.primary.providerUserId,
            expectedUserId = bridgeTargets.primary.expectedUserId,
            onAttached = ::onAppAttached,
            onDetached = ::onAppDetached,
        )
        companionBridge = bridgeTargets.companion?.let { target ->
            AppBridge(
                providers = providers,
                daemon = server.asBinder(),
                scope = scope,
                providerUserId = target.providerUserId,
                expectedUserId = target.expectedUserId,
                onAttached = ::onCompanionAttached,
                onDetached = ::onCompanionDetached,
            )
        }
        CoreHandlers(this).register(handlers)
        SystemHandlers(this).register(handlers)
        lifecycle.onExit("App bridge") { bridge.stop() }
        companionBridge?.let { companion ->
            lifecycle.onExit("Companion App bridge") { companion.stop() }
        }
        lifecycle.onExit("Companion TUN") { companionTun.close() }
        lifecycle.onExit("ensure engine") { stopEnsureEngines(ensureEngine, mainEnsureEngine) }
        lifecycle.onExit("display density") { display.close() }
        lifecycle.onExit("main display density") { mainDisplay.close() }
        val acquired = when (claim) {
            is InstanceClaim.Held -> claim.lock
            else -> takeOver()
        }
        lock = acquired
        serveLock(acquired)
        // Serving starts before the first attach can arrive, so the App's policy push is not
        // refused as "still starting".
        lifecycle.startServing()
        if (rebuildAppProcess) {
            rebuildAppProcess()
        }
        bridge.start()
        Log.i(
            TAG,
            "tekit-daemon ${DaemonVersion.name} (${DaemonVersion.code}, ${mode.name.lowercase()}) " +
                "is serving as uid ${Process.myUid()} for user $targetUserId",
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
     * The removal handlers call this from the daemon scope after their reply; [Lifecycle.stop] moves
     * the instance to `STOPPING` without waiting for a held exclusive, so neither side blocks the
     * other.
     */
    fun shutdown() {
        Log.i(TAG, "shutting down")
        if (this::bridge.isInitialized) {
            bridge.stop()
        }
        companionBridge?.stop()
        if (this::companionTun.isInitialized) {
            companionTun.close()
        }
        stopEnsureEngines(ensureEngine, mainEnsureEngine)
        if (this::display.isInitialized) {
            closeDisplay("target display density", display)
        }
        if (this::mainDisplay.isInitialized) {
            closeDisplay("main display density", mainDisplay)
        }
        if (this::lifecycle.isInitialized) {
            lifecycle.stop()
        }
        exitProcess(0)
    }

    /** Closes one display density owner, recording a failed trial restore without stopping the exit. */
    private fun closeDisplay(label: String, owner: DisplayDensity) {
        try {
            owner.close()
        } catch (failure: Throwable) {
            Log.e(TAG, "could not close the $label: ${failure.describe()}", failure)
        }
    }

    /**
     * Starts a new daemon process from [sourceDir] and waits until it asks for the instance.
     *
     * The replacement runs `DaemonMain daemon <targetUserId>` with the target user as the last
     * argument. [targetUserId] defaults to this instance's target, so `update.install` and
     * `system.restart` keep replacing the same target. A caller starting the replacement for
     * another user opens the bridge provider in that user and attaches to that user's App itself.
     * The replacement is a `daemon` start, so the target-aware lock lets it take over instead of
     * leaving the holder in charge.
     *
     * This instance keeps the lock and keeps serving during the whole wait, because the first start
     * from a freshly installed APK can take many seconds before `main` runs. The new process asks
     * the lock holder to yield; that ends the wait with true and the caller exits, which frees the
     * lock for the new process. The lifecycle exit hooks (display trial rollback, Ensure stop,
     * bridge stop) run on that exit. When the process dies or never asks, the reason is recorded in
     * [lastError] and false is returned. A call during a running handoff returns its outcome.
     */
    fun restartFrom(sourceDir: String, targetUserId: Int = this.targetUserId): Boolean {
        if (sourceDir.isBlank()) {
            return restartFailed("there is no App APK to restart from")
        }
        if (lifecycle.state == DaemonState.STOPPING) {
            return restartFailed("the daemon is stopping and cannot restart")
        }
        val builder = ProcessBuilder(daemonProcessArguments(targetUserId))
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

    /** Records that the startup path asserted tekit's own MDM row. */
    fun markSelfRegistered() {
        selfRegistered = true
    }

    /** Records the main-user display density as the reference for density trials. */
    fun recordDisplayBaseline(density: Int) {
        displayBaseline = density
    }

    /** Records a startup-step failure so `system.status` reports it like a handler failure. */
    fun recordError(message: String) {
        lastError = message
    }

    /**
     * Starts the main-user ensure loop on a daemon targeting another user. Called after the Primary
     * sends its first policy; a main-target daemon already started its own target engine.
     */
    fun startMainEnsureEngine() {
        if (targetUserId == Endpoints.USER_ID) return
        mainEnsureEngine?.start(scope)
    }

    /**
     * Refuses [operation] unless this daemon instance targets the main user.
     *
     * The main-scope methods in [MainScopedMethods] are served by a main-targeted instance. The
     * main Companion session is read-only and does not carry this scope.
     */
    fun requireMainTarget(operation: String, detail: String? = null) {
        MainScopedMethods.refusal(operation, targetUserId, detail)?.let { throw it }
    }

    private fun onAppAttached(session: AppSession) {
        val packageStore = Packages(session.packageManager, targetUserId)
        val mainStore = Packages(session.packageManager, Endpoints.USER_ID)
        val ensure = if (targetUserId == Endpoints.USER_ID) {
            ensureEngine ?: EnsureEngine(targetPolicyScope()).also { ensureEngine = it }
        } else {
            mainEnsureEngine ?: EnsureEngine(mainPolicyScope(), includeAssistant = false)
                .also { mainEnsureEngine = it }
        }
        packages = packageStore
        installer = Installer(packageStore, session.packageInstaller, targetUserId)
        mainPackages = mainStore
        mainInstaller = Installer(mainStore, session.packageInstaller, Endpoints.USER_ID)
        this.session = session
        firstSession.complete()
        // The companion is offered only after the target App attached, so a companion session
        // proves the daemon serves a live Primary rather than merely running for its target.
        companionBridge?.start()
        if (targetUserId == Endpoints.USER_ID) {
            ensure.start(scope)
        }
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

    /** The target user's policy scope. */
    private fun targetPolicyScope(): PolicyScope = PolicyScope(
        settings = settings,
        packages = { packages },
        appUid = { session?.appUid },
        appOps = appOps,
        helperPolicy = helperPolicy,
    )

    /** The main user's policy scope, served by a daemon targeting another user. */
    private fun mainPolicyScope(): PolicyScope = PolicyScope(
        settings = mainSettings,
        packages = { mainPackages },
        appUid = {
            mainScopeAppUid(companionSession?.appUid) {
                mainPackages?.getPackageUid(Endpoints.APP_PACKAGE)
            }
        },
        appOps = appOps,
        helperPolicy = helperPolicy,
    )

    private fun onAppDetached() {
        if (session != null) {
            Log.i(TAG, "the App session is gone")
        }
        session = null
        packages = null
        installer = null
        mainPackages = null
        mainInstaller = null
    }

    /**
     * Publishes the main-user companion session. The companion neither replaces the primary
     * session nor publishes packages, the installer, Ensure or the first-session completion.
     */
    private fun onCompanionAttached(session: AppSession) {
        companionSession = session
        Log.i(
            TAG,
            "main-user companion App ${session.packageName} ${session.versionName} " +
                "(${session.versionCode}) attached as uid ${session.appUid}",
        )
    }

    private fun onCompanionDetached() {
        if (companionSession != null) {
            Log.i(TAG, "the main-user companion App session is gone")
        }
        companionSession = null
    }

    private fun serveLock(lock: DaemonLock) {
        lock.onAttachRequested = { bridge.reattach() }
        lock.onYieldRequested = {
            if (!handoff.onYieldRequested()) {
                lifecycle.stop()
            }
        }
        lock.serve()
    }

    /** Binds the instance lock, or decides what to do about the instance that holds it. */
    private fun claimInstance(mode: StartMode): InstanceClaim {
        val acquisition = DaemonLock.acquire(
            appUid = { session?.appUid },
            targetUserId = { targetUserId },
        )
        when (acquisition) {
            is LockAcquisition.Acquired -> return InstanceClaim.Held(acquisition.lock)
            is LockAcquisition.Failed -> throw IllegalStateException(
                "could not take the instance lock ${Endpoints.INSTANCE_LOCK_NAME}: " +
                    acquisition.cause.describe(),
                acquisition.cause,
            )
            LockAcquisition.InUse -> Unit
        }
        val holder = DaemonLock.holderVersion()
        val holderTarget = DaemonLock.holderTargetUserId()
        return when (heldLockAction(mode, holder, DaemonVersion.code, holderTarget, targetUserId)) {
            HeldLockAction.REATTACH -> {
                Log.i(TAG, "tekit-daemon $holder is already running; asking it to attach again")
                DaemonLock.requestAttach()
                InstanceClaim.Leave
            }
            HeldLockAction.TAKE_OVER -> {
                Log.i(TAG, "taking the instance over from tekit-daemon ${holder ?: "(no version)"}")
                InstanceClaim.TakeOver
            }
        }
    }

    /**
     * Connects this instance to the App first and only then asks the holder to leave, so the App
     * has a daemon during the whole handoff. An App that cannot be reached does not block it.
     */
    private fun takeOver(): DaemonLock {
        when (bridge.announce(ANNOUNCE_TIMEOUT_MS)) {
            Announcement.ANSWERED -> Unit
            Announcement.PERSISTENT -> rebuildAppProcess = true
            Announcement.NO_ANSWER ->
                Log.w(TAG, "the App did not answer within ${ANNOUNCE_TIMEOUT_MS}ms; taking over anyway")
        }
        return DaemonLock.takeOver(
            TAKE_OVER_TIMEOUT_MS,
            appUid = { session?.appUid },
            targetUserId = { targetUserId },
        )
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
        const val REPLY_GRACE_MS = 500L

        /** Covers an App restart and the hash of the whole APK in its first reply. */
        const val ANNOUNCE_TIMEOUT_MS = 30_000L

        /** Covers the slow first `app_process` start from a new APK and the announce to the App. */
        const val HANDOFF_TIMEOUT_MS = Methods.RESTART_TIMEOUT_MS

        /** Lets the system see the changed persistent-app list before it creates a process record. */
        const val PERSISTENT_LIST_GRACE_MS = 1_000L

        /** Covers the holder's reply grace and its three exit hooks of at most 10 s each. */
        const val TAKE_OVER_TIMEOUT_MS = 35_000L
    }
}

/**
 * The argv of the replacement daemon process for [userId]. The target user is the last argument of
 * `DaemonMain daemon <userId>`, which [app.tekit.daemon.DaemonMain.parseEntrypoint] reads back.
 */
internal fun daemonProcessArguments(userId: Int): List<String> = listOf(
    "/system/bin/app_process",
    "/system/bin",
    "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
    "app.tekit.daemon.DaemonMain",
    "daemon",
    userId.toString(),
)
