package app.tekit.daemon

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.companion.CompanionRemoveHandlers
import app.tekit.daemon.companion.CompanionSetupHandlers
import app.tekit.daemon.ensure.EnsureHandlers
import app.tekit.daemon.ensure.stopEnsureEngines
import app.tekit.daemon.install.InstallHandlers
import app.tekit.daemon.install.ProfileInstallHandlers
import app.tekit.daemon.install.UninstallHandlers
import app.tekit.daemon.mdm.AppListHandlers
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.mdm.MdmAppHandlers
import app.tekit.daemon.mdm.MdmCatalog
import app.tekit.daemon.mdm.MdmHandlers
import app.tekit.daemon.profile.ManagedProfileDeleteHandlers
import app.tekit.daemon.system.DisplayDensity
import app.tekit.daemon.system.IflyLogin
import app.tekit.daemon.system.PackageVersionHandlers
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.VpnPolicyHandlers
import app.tekit.daemon.system.SystemContext
import app.tekit.daemon.update.UpdateHandlers
import app.tekit.daemon.update.UpdateHandoff
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Owns the instance lock, lifecycle, system Context, provider access and RPC surface. App
 * attachments and their package services are published by [DaemonAppSessions].
 *
 * [lastError] is the most recent unexpected handler failure and is reported by `system.status`.
 */
internal class DaemonRuntime {
    @Volatile
    private var appSessions: DaemonAppSessions? = null

    /** The Managed Profile attachment and the package services obtained through it. */
    val primaryBinding: PrimaryBinding?
        get() = appSessions?.primaryBinding

    val primarySession: AppSession?
        get() = primaryBinding?.session

    /** The independently published Main User attachment. */
    val companionSession: AppSession?
        get() = appSessions?.companionSession

    /** The selected Managed Profile. Set before the instance lock is claimed. */
    @Volatile
    var targetUserId: Int = -1
        private set

    fun requirePrimaryBinding(): PrimaryBinding = primaryBinding
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "Primary is not attached")

    fun requireCurrentPrimary(binding: PrimaryBinding) {
        if (primaryBinding !== binding) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the Primary attachment changed")
        }
    }

    @Volatile
    var lastError: String? = null
        private set

    private lateinit var lifecycle: Lifecycle

    lateinit var system: Context
        private set

    lateinit var providers: ProviderClient
        private set

    private lateinit var managedSettings: SettingsStore

    /** Resources for operations targeting Main User. */
    lateinit var mainScope: MainScope
        private set

    lateinit var mdmCatalog: MdmCatalog
        private set

    lateinit var helperPolicy: HelperPolicyStore
        private set

    lateinit var tasks: SystemTasks
        private set

    lateinit var iflyLogin: IflyLogin
        private set

    lateinit var scope: CoroutineScope
        private set

    /** Held until the process exits; the exit is what frees the name for the next instance. */
    private lateinit var lock: DaemonLock

    private val handoff = Handoff()
    /** Access is serialized by the exclusive lifecycle gate used by both restart paths. */
    private var unansweredReplacement: java.lang.Process? = null

    /** Verifies the target, claims the instance and starts serving. */
    fun start(targetUserId: Int) {
        val bridgeTargets = daemonBridgeTargets(targetUserId)
        this.targetUserId = bridgeTargets.primaryUserId
        val cgroupDetached = CgroupDetach.detach(Endpoints.DAEMON_NICE_NAME)
        if (!cgroupDetached) {
            Log.w(TAG, "the process did not leave its launcher cgroup")
        }
        system = SystemContext.create()
        providers = ProviderClient()
        val mainSettings = SettingsStore(providers, Endpoints.USER_ID)
        DaemonTarget.requireSelected(targetUserId, system, mainSettings)
        val acquired = DaemonLock.acquire()
        managedSettings = SettingsStore(providers, bridgeTargets.primaryUserId)
        mdmCatalog = MdmCatalog(providers)
        helperPolicy = HelperPolicyStore(providers)
        val display = DisplayDensity(
            windowManager = { companionSession?.windowManager ?: primarySession?.windowManager },
            userId = Endpoints.USER_ID,
        )
        mainScope = MainScope(
            settings = mainSettings,
            display = DisplayRouter(display),
            helperPolicy = helperPolicy,
            companionAttached = { companionSession != null },
            primaryBinding = { primaryBinding },
        )
        tasks = SystemTasks(this)
        iflyLogin = IflyLogin(providers)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lifecycle = Lifecycle()
        val handlers = Handlers { method, failure ->
            lastError = "$method: ${failure.describe()}"
            Log.e(TAG, "unexpected failure in $method", failure)
        }
        val firstPrimary = Job()
        val server = DaemonServer(
            scope = scope,
            handlers = handlers,
            fileHandlers = FileHandlers(),
            openSnapshot = tasks::openSnapshot,
            logs = LogStreams(),
            session = ::primarySession,
            companionSession = ::companionSession,
            firstSession = firstPrimary,
        ) { method ->
            lifecycle.exclusive(method, MutatingMethods.EXCLUSIVE_TIMEOUT_MS)
        }
        PackageVersionHandlers { mainScope.packages }.register(handlers)
        MdmHandlers(this).register(handlers)
        MdmAppHandlers(this).register(handlers)
        AppListHandlers(this).register(server)
        InstallHandlers(this).register(server)
        ProfileInstallHandlers(this).register(server)
        val updates = UpdateHandlers(this).also { it.register(server) }
        UninstallHandlers(this).register(handlers)
        EnsureHandlers(this).register(handlers)
        CompanionSetupHandlers(this).register(handlers)
        CompanionRemoveHandlers(this).register(handlers)
        ManagedProfileDeleteHandlers(this).register(handlers)
        DisplayHandlers(this).register(handlers)
        TaskHandlers(this).register(handlers)
        val sessions = DaemonAppSessions(
            providers = providers,
            daemon = server.asBinder(),
            scope = scope,
            targets = bridgeTargets,
            firstPrimary = firstPrimary,
            initializePrimary = mainScope::initializeEnsure,
            onCompanionAttached = { measureDisplayBaseline() },
        )
        appSessions = sessions
        handlers.registerDaemonQueries(
            state = { lifecycle.state },
            session = ::primarySession,
            cgroupDetached = { cgroupDetached },
            lastError = { lastError },
        )
        CoreHandlers(this).register(handlers)
        SystemHandlers(this).register(handlers)
        VpnPolicyHandlers(this, managedSettings).register(handlers)
        // Restore an open trial while the sessions can still supply a window manager.
        lifecycle.onExit("main display density", display::close)
        lifecycle.onExit("Primary bridge", sessions::stopPrimary)
        lifecycle.onExit("Companion bridge", sessions::stopCompanion)
        lifecycle.onExit("ensure engine") { stopEnsureEngines(mainScope.ensureEngine) }
        // Announce the replacement before asking the holder to leave so Primary can switch to it.
        val announcement = if (acquired == null) sessions.announce(ANNOUNCE_TIMEOUT_MS) else null
        if (announcement == Announcement.NO_ANSWER) {
            Log.w(TAG, "Primary did not answer within ${ANNOUNCE_TIMEOUT_MS}ms")
        }
        lock = acquired ?: run {
            DaemonTarget.requireSelected(targetUserId, system, mainSettings)
            DaemonLock.takeOver(TAKE_OVER_TIMEOUT_MS)
        }
        DaemonTarget.requireSelected(targetUserId, system, mainSettings)
        // Start serving before the first Primary attachment so its policy push can run.
        lifecycle.startServing()
        lock.serve { handoff.onYieldRequested(lifecycle::stop) }
        updates.startRecovery()
        firstPrimary.invokeOnCompletion { failure ->
            if (failure == null) primaryBinding?.let { updates.recover(it.packages) }
        }
        if (announcement == Announcement.PERSISTENT) {
            rebuildAppProcess()
        }
        sessions.start()
        Log.i(
            TAG,
            "tekit-daemon ${DaemonVersion.productVersion} (versionCode ${DaemonVersion.code}) " +
                "is serving as uid ${Process.myUid()} for user $targetUserId",
        )
    }

    /** Closes the exclusive gate now and gives the current RPC reply time to reach the App. */
    fun scheduleShutdown() = lifecycle.stopAfterReply(scope, REPLY_GRACE_MS)

    /** Update recovery shares the exclusive gate with installation and manual restart. */
    fun runUpdateRecoveryPass(pass: () -> Boolean): Boolean {
        val gate = try {
            lifecycle.exclusive("update.recover", timeoutMs = 0)
        } catch (_: RpcException) {
            return lifecycle.state != DaemonState.STOPPING
        }
        return gate.use { pass() }
    }

    fun requireUpdatePrimary(binding: PrimaryBinding) {
        requireCurrentPrimary(binding)
        if (lifecycle.state == DaemonState.STOPPING) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the daemon is stopping and cannot install the update")
        }
    }

    /** Read under the exclusive gate, which serializes both successor launch paths. */
    fun hasLiveReplacement(): Boolean = unansweredReplacement?.isAlive == true

    fun handOffUpdatedApk(sourceDir: String): UpdateHandoff {
        val outcome = handOffFrom(sourceDir)
        if (outcome == UpdateHandoff.YIELDED) scheduleShutdown()
        return outcome
    }

    fun restartFrom(sourceDir: String): Boolean = handOffFrom(sourceDir) == UpdateHandoff.YIELDED

    /**
     * Starts a new daemon process from [sourceDir] and waits until it asks for the instance.
     *
     * The replacement runs `DaemonMain daemon <targetUserId>` for the current target.
     *
     * This instance keeps the lock and keeps serving during the whole wait, because the first start
     * from a freshly installed APK can take many seconds before `main` runs. The new process asks
     * the lock holder to yield; that ends the wait with true and the caller exits, which frees the
     * lock for the new process. The lifecycle exit hooks (display trial rollback, Ensure stop,
     * bridge stop) run on that exit. When the process dies or never asks, [lastError] records why
     * the holder stayed up. A started process that is still alive prevents another launch.
     */
    private fun handOffFrom(sourceDir: String): UpdateHandoff {
        if (sourceDir.isBlank()) {
            return restartFailed("there is no App APK to restart from")
        }
        if (lifecycle.state == DaemonState.STOPPING) {
            return restartFailed("the daemon is stopping and cannot restart")
        }
        if (hasLiveReplacement()) {
            return restartFailed("a previously started daemon is still waiting to request the instance", live = true)
        }
        unansweredReplacement = null
        val builder = ProcessBuilder(daemonProcessArguments(targetUserId))
        builder.environment()["CLASSPATH"] = sourceDir
        builder.redirectErrorStream(true)
        builder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
        val yielded = try {
            handoff.run(
                HANDOFF_TIMEOUT_MS,
                start = {
                    builder.start().also { child ->
                        unansweredReplacement = child
                        Log.i(TAG, "started the new daemon from $sourceDir")
                    }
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
                live = hasLiveReplacement(),
            )
        }
        Log.i(TAG, "the new daemon asked for the instance")
        return UpdateHandoff.YIELDED
    }

    private fun restartFailed(message: String, live: Boolean = false): UpdateHandoff {
        lastError = message
        Log.e(TAG, message)
        return if (live) UpdateHandoff.LIVE_SUCCESSOR else UpdateHandoff.FAILED
    }

    /** Records an operation failure for `system.status`. */
    fun recordError(message: String) {
        lastError = message
    }

    private fun measureDisplayBaseline() {
        scope.launch {
            try {
                mainScope.display.baseline(measure = true)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                val detail = failure.describe()
                recordError("display baseline: $detail")
                Log.e(TAG, "could not measure the display baseline: $detail", failure)
            }
        }
    }

    /**
     * Ends a persistent Primary process that runs a replaced APK. tekit leaves the OEM list first, so the
     * record the system creates next is an ordinary one. That record still has the replaced APK path:
     * its process crashes on start, and as an ordinary process it is then given up and started from
     * the installed APK. While tekit cannot be removed from the list the process is left alone,
     * because it would crash in a loop until the device restarts.
     */
    private fun rebuildAppProcess() {
        try {
            managedSettings.removePersistentApps(listOf(Endpoints.APP_PACKAGE))
            SystemClock.sleep(PERSISTENT_LIST_GRACE_MS)
            if (managedSettings.removePersistentApps(listOf(Endpoints.APP_PACKAGE)) != null) {
                throw RpcException(ErrorCode.INTERNAL, "tekit was still in the persistent-app list")
            }
            val dropped = providers.dropProcessRecords(Endpoints.APP_PACKAGE, targetUserId)
            Log.i(TAG, "rebuilding the persistent Primary process that runs a replaced APK: $dropped")
        } catch (failure: RpcException) {
            recordError(
                "Primary still runs a replaced APK. Restart the device. ${failure.describe()}",
            )
            Log.e(TAG, "could not rebuild the Primary process: ${failure.describe()}", failure)
        }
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

        /** Allows time for the holder's reply grace and exit hooks. */
        const val TAKE_OVER_TIMEOUT_MS = 35_000L
    }
}

/**
 * The argv of the replacement daemon process for the managed target [userId]. The target user is
 * the last argument of `DaemonMain daemon <userId>`, which
 * [app.tekit.daemon.DaemonMain.parseTargetUserId] reads back.
 */
internal fun daemonProcessArguments(userId: Int): List<String> = listOf(
    "/system/bin/app_process",
    "/system/bin",
    "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
    "app.tekit.daemon.DaemonMain",
    "daemon",
    DaemonTarget.requireValid(userId).toString(),
)
