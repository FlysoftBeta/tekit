package app.tekit.daemon

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.ServiceManager
import android.util.Log
import app.tekit.daemon.mdm.InstallWhitelist
import app.tekit.daemon.mdm.SelfRow
import app.tekit.daemon.system.NetworkKillLoop
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The single owner of the daemon's hydration state.
 *
 * Main's attach reply decides: `notHydrated=false` is `HYDRATED`, `notHydrated=true` is
 * `APP_READY`. Before Main attaches, Companion's probe of Main's visibility decides:
 * hidden is `NOT_HYDRATED`, visible is `APP_READY`. Until either answer arrives the daemon is
 * probing internally; it reports `APP_READY` provisionally and both answers may replace it. Main's
 * declaration wins over Companion probes once it has arrived.
 *
 * A hydrate request converts `NOT_HYDRATED` to `APP_READY`: under the exclusive gate it restores
 * tekit's registration, unhides Main and reconciles the VPN gates, then publishes `APP_READY` and
 * asks the bridge to attach Main again. The App's `system.hydrateComplete` (or `system.hydrateApply`)
 * moves `APP_READY` to `HYDRATED`. `system.dehydrate` starts from `HYDRATED`: its cleanup runs
 * with the state at `APP_READY`, and finishes in `NOT_HYDRATED` when Main was hidden, otherwise
 * `APP_READY`.
 */
internal class Hydration(private val runtime: DaemonRuntime) {
    private val guard = Any()

    private enum class Phase {
        PROBING,
        HYDRATED,
        APP_READY,
        NOT_HYDRATED,
    }

    @Volatile
    private var phase = Phase.PROBING

    /** The state other components see; an unresolved probe is reported as `APP_READY`. */
    val state: HydrationState
        get() = when (val current = phase) {
            Phase.HYDRATED -> HydrationState.HYDRATED
            Phase.NOT_HYDRATED -> HydrationState.NOT_HYDRATED
            Phase.PROBING, Phase.APP_READY -> HydrationState.APP_READY
        }

    @Volatile
    var lastError: String? = null
        private set

    private var mainDeclared = false
    private var pendingHydrate = false
    private var dehydrating = false
    private var job: Job? = null
    private var closed = false

    /** Applies Main's attach reply; the App holds the authoritative hydration state. */
    fun onMainAttached(notHydrated: Boolean) {
        synchronized(guard) {
            if (closed) return
            mainDeclared = true
            // Dehydrate cleanup owns the state until finishDehydrate reports Main's visibility.
            if (dehydrating) return
            pendingHydrate = false
            if (notHydrated) {
                phase = Phase.APP_READY
            } else {
                enterHydratedLocked()
            }
        }
    }

    /**
     * Applies Companion's probe of Main's visibility. Main's declaration wins once it has arrived,
     * and a running conversion owns the transition until it finishes.
     */
    fun onCompanionAttached(mainHidden: Boolean) {
        synchronized(guard) {
            if (closed || mainDeclared || dehydrating || job?.isActive == true) return
            settleMainVisibilityLocked(mainHidden)
        }
    }

    /** Records a request from the daemon instance lock and schedules work. */
    fun requestHydrate(): HydrateAck = synchronized(guard) {
        val lifecycleState = runtime.lifecycle.state
        if (closed ||
            lifecycleState == DaemonState.STARTING ||
            lifecycleState == DaemonState.STOPPING
        ) {
            return HydrateAck.UNAVAILABLE
        }
        scheduleHydrateLocked()
    }

    fun requestHydrateFromActionKey() {
        val ack = synchronized(guard) {
            if (closed || runtime.lifecycle.state != DaemonState.SERVING ||
                phase != Phase.NOT_HYDRATED
            ) {
                return
            }
            scheduleHydrateLocked()
        }
        if (ack == HydrateAck.SCHEDULED) runtime.toast.show("复水")
    }

    /**
     * Schedules hydration from a handler that already holds the lifecycle's exclusive gate. The
     * job itself waits for that gate after this handler returns; the public request's `SERVING`
     * precondition must not be applied to the already-exclusive caller.
     */
    fun requestHydrateFromExclusive(): HydrateAck = synchronized(guard) {
        if (closed) return HydrateAck.UNAVAILABLE
        scheduleHydrateLocked()
    }

    private fun scheduleHydrateLocked(): HydrateAck = when (phase) {
        Phase.HYDRATED -> HydrateAck.ALREADY
        Phase.NOT_HYDRATED ->
            if (job?.isActive == true) {
                HydrateAck.ALREADY
            } else {
                startJobLocked()
                HydrateAck.SCHEDULED
            }
        Phase.PROBING -> {
            // The probe has not decided whether a conversion is needed; keep the request until it does.
            pendingHydrate = true
            HydrateAck.ALREADY
        }
        Phase.APP_READY -> {
            if (dehydrating) pendingHydrate = true
            HydrateAck.ALREADY
        }
    }

    /** Returns false unless the daemon is HYDRATED and no hydrate conversion is running. */
    fun beginDehydrate(): Boolean = synchronized(guard) {
        if (closed || runtime.lifecycle.state == DaemonState.STOPPING) {
            return false
        }
        if (phase != Phase.HYDRATED || job?.isActive == true) return false
        dehydrating = true
        phase = Phase.APP_READY
        true
    }

    /** Ends dehydrate cleanup in the state that matches Main's visibility. */
    fun finishDehydrate(mainHidden: Boolean) {
        synchronized(guard) {
            if (closed) return
            dehydrating = false
            settleMainVisibilityLocked(mainHidden)
        }
    }

    private fun settleMainVisibilityLocked(mainHidden: Boolean) {
        phase = if (mainHidden) Phase.NOT_HYDRATED else Phase.APP_READY
        val pending = pendingHydrate
        pendingHydrate = false
        if (pending && mainHidden) startJobLocked()
    }

    /** Transitions `APP_READY` to `HYDRATED` after the App pushed its policy. */
    fun complete(): Boolean = synchronized(guard) {
        if (closed || phase != Phase.APP_READY || dehydrating) return false
        if (runtime.lifecycle.state == DaemonState.STOPPING) return false
        enterHydratedLocked()
        true
    }

    private fun enterHydratedLocked() {
        phase = Phase.HYDRATED
        job?.cancel()
        job = null
    }

    /** A ready or operational Main may reconnect while its package remains visible. */
    fun allowsMainRecovery(): Boolean = synchronized(guard) {
        !closed && !dehydrating && (phase == Phase.APP_READY || phase == Phase.HYDRATED)
    }

    /** The instance is stopping: no conversion may start and no job may change the state. */
    fun close() {
        val running = synchronized(guard) {
            closed = true
            pendingHydrate = false
            val current = job
            job = null
            current
        }
        runBlocking { running?.cancelAndJoin() }
    }

    private fun startJobLocked() {
        if (job?.isActive == true) return
        lastError = null
        val launched = runtime.scope.launch(start = CoroutineStart.LAZY) { runHydrate() }
        job = launched
        launched.invokeOnCompletion {
            synchronized(guard) { if (job === launched) job = null }
        }
        launched.start()
    }

    private suspend fun runHydrate() {
        val gate = try {
            runtime.lifecycle.exclusive(HYDRATE_OPERATION, HYDRATE_EXCLUSIVE_TIMEOUT_MS)
        } catch (failure: RpcException) {
            recordFailure("could not start hydrate: ${failure.describe()}")
            return
        }
        var failure: String? = null
        var ready = false
        try {
            // The App may have completed hydration while this job waited for the gate, and a stop
            // may own the instance now.
            if (closing() || phase != Phase.NOT_HYDRATED) return
            failure = if (runtime.hydrationPackages() == null) {
                "there is no retained package service binder to hydrate tekit"
            } else {
                restoreTekit()
            }
            if (failure == null) {
                synchronized(guard) {
                    if (!closed) {
                        if (phase == Phase.NOT_HYDRATED) phase = Phase.APP_READY
                        ready = phase == Phase.APP_READY
                    }
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            failure = "could not hydrate tekit: ${error.describe()}"
        } finally {
            gate.close()
        }
        val restoreFailure = failure
        if (restoreFailure != null) {
            recordFailure(restoreFailure)
            return
        }
        if (!ready || closing()) return
        runtime.bridge.reattach()
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P && waitingForMain()) {
            val launchAccepted = retryMainLaunch(launchAlreadyAccepted = false, promptOnFirstFailure = true)
            if (waitingForMain() && openCompanionTouchPrompt()) {
                retryMainLaunch(launchAccepted)
            }
        }
    }

    /** Offers one window for a user touch while Main is still cold. */
    private suspend fun retryMainLaunch(
        launchAlreadyAccepted: Boolean,
        promptOnFirstFailure: Boolean = false,
    ): Boolean {
        var launchAccepted = launchAlreadyAccepted
        var firstAttempt = true
        withTimeoutOrNull(MAIN_LAUNCH_WINDOW_MS) {
            while (waitingForMain()) {
                try {
                    val am = activityManager()
                    val mainRunning = launchAccepted && am.runningAppProcesses.orEmpty().any {
                        isMainHydrationProcess(it.processName, it.uid)
                    }
                    if (!mainRunning) {
                        if (!waitingForMain()) return@withTimeoutOrNull
                        startActivityForUser(am, MAIN_HYDRATION_ACTIVITY, Endpoints.USER_ID)
                        launchAccepted = true
                        lastError = null
                        runtime.bridge.reattach()
                    }
                } catch (failure: Exception) {
                    lastError = failure.describe()
                    if (firstAttempt && promptOnFirstFailure && !launchAccepted && waitingForMain()) {
                        runtime.toast.show("请触摸屏幕")
                    }
                }
                firstAttempt = false
                delay(MAIN_LAUNCH_RETRY_MS)
            }
        }
        return launchAccepted
    }

    private fun waitingForMain(): Boolean =
        !closing() && phase == Phase.APP_READY && runtime.session == null

    fun launchMainAnchor() {
        startActivityForUser(activityManager(), MAIN_HYDRATION_ACTIVITY, Endpoints.USER_ID)
    }

    private fun openCompanionTouchPrompt(): Boolean {
        if (!waitingForMain()) return false
        return try {
            val userId = runtime.companionSession?.userId ?: CompanionProfile.ownedUserId(runtime.system)
                ?: error("the Companion profile is unavailable")
            if (!waitingForMain()) return false
            startActivityForUser(activityManager(), COMPANION_ACTIVITY, userId, showTouchPrompt = true)
            true
        } catch (failure: Exception) {
            Log.w(TAG, "could not reopen Companion: ${failure.describe()}", failure)
            lastError = "could not open Companion: ${failure.describe()}"
            false
        }
    }

    private fun activityManager(): IActivityManager =
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: error("the activity manager is unavailable")

    private fun startActivityForUser(
        am: IActivityManager,
        activity: String,
        userId: Int,
        showTouchPrompt: Boolean = false,
    ) {
        val start = IActivityManager::class.java.methods.single {
            it.name == "startActivityAsUser" && it.parameterTypes.size == 11
        }
        val intent = Intent().setComponent(ComponentName(Endpoints.APP_PACKAGE, activity))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (showTouchPrompt) intent.putExtra(Endpoints.EXTRA_COMPANION_TOUCH_PROMPT, true)
        val result = try {
            start.invoke(am, null, "android", intent, null, null, null, 0, 0, null, null, userId) as Int
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
        check(result >= 0) { "startActivityAsUser returned $result for $activity" }
    }

    /** True while the instance is stopping or this hydration owner is closed. */
    private fun closing(): Boolean =
        runtime.lifecycle.state == DaemonState.STOPPING || synchronized(guard) { closed }

    /**
     * Restores tekit's registration and visibility, then reconciles the VPN gates while the
     * exclusive hydration gate is held. [NetworkKillLoop] runs from just before the unhide until
     * that VPN ensure pass returns; the bridge reattaches Main after the gate is released.
     */
    private suspend fun restoreTekit(): String? {
        val packages = runtime.hydrationPackages()
            ?: return "there is no retained package service binder to hydrate tekit"
        // The row is built from the installed APK again on every hydration, like the bootstrap's
        // self row, instead of relying on a row the dehydrate removed or the daemon remembered.
        val selfRow = (runtime.session ?: runtime.companionSession)?.let(SelfRow::fromSession)
            ?: SelfRow.fromInstalled(packages)
            ?: return "the installed APK metadata for tekit's self MDM row is unavailable"
        try {
            runtime.mdmCatalog.upsert(selfRow)
            runtime.selfRow = selfRow
            runtime.markSelfRegistered()
            InstallWhitelist.add(runtime.settings, Endpoints.APP_PACKAGE)
        } catch (failure: Exception) {
            return "could not restore tekit: ${failure.describe()}"
        }
        // The helper/full restore registered the row; mdmservice must be notified before unhide.
        val refreshFailure = refreshMdm()
        if (refreshFailure != null) {
            return refreshFailure
        }
        val networkKill = NetworkKillLoop(runtime.settings, packages)
        val networkKillJob = networkKill.start(runtime.scope)
        try {
            try {
                packages.setApplicationHiddenIfNeeded(Endpoints.APP_PACKAGE, hidden = false)
            } catch (failure: Exception) {
                return "could not unhide tekit: ${failure.describe()}"
            }
            runtime.ensureVpnAfterUnhide(packages)
            Log.i(TAG, "completed the VPN ensure pass after Main became visible")
        } finally {
            networkKill.stop(networkKillJob)
        }
        runtime.markSelfRegistered()
        return null
    }

    private fun refreshMdm(): String? = try {
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        null
    } catch (failure: Exception) {
        "could not refresh the MDM catalogue: ${failure.describe()}"
    }

    private fun recordFailure(message: String) {
        lastError = message
        runtime.recordError("hydrate: $message")
        Log.e(TAG, message)
    }

    private companion object {
        const val TAG = "tekit-daemon-hydration"
        const val HYDRATE_OPERATION = "hydrate"
        const val HYDRATE_EXCLUSIVE_TIMEOUT_MS = 10_000L
        const val MAIN_LAUNCH_WINDOW_MS = 5_000L
        const val MAIN_LAUNCH_RETRY_MS = 200L
        const val MAIN_HYDRATION_ACTIVITY = "app.tekit.HydrationActivity"
        const val COMPANION_ACTIVITY = "app.tekit.CompanionActivity"
    }
}

internal fun isMainHydrationProcess(processName: String, uid: Int): Boolean =
    processName == Endpoints.APP_PACKAGE && uid >= 0 && uid / ANDROID_UID_USER_RANGE == Endpoints.USER_ID

private const val ANDROID_UID_USER_RANGE = 100_000
