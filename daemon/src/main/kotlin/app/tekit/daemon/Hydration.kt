package app.tekit.daemon

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.ServiceManager
import android.util.Log
import app.tekit.daemon.dehydrate.DehydrateHandlers
import app.tekit.daemon.system.NetworkKillLoop
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The single owner of the daemon's hydration state.
 *
 * A normal daemon starts `HYDRATED`; `system.dehydrate` moves it
 * through `DEHYDRATING` to `DEHYDRATED`, and a hydrate request moves it to `HYDRATING`. The App's
 * `system.hydrateComplete` moves it back to `HYDRATED`. Requests are serialized by [guard] so only
 * one hydrate job runs; a request during dehydrate waits for cleanup to finish.
 */
internal class Hydration(private val runtime: DaemonRuntime) {
    private val guard = Any()

    @Volatile
    var state: HydrationState = HydrationState.HYDRATED
        private set

    @Volatile
    var lastError: String? = null
        private set

    private var pendingHydrate = false
    private var job: Job? = null
    private var closed = false
    private var companionEntryPending = false
    @Volatile
    private var mainAttachedDuringHydration = false

    /** Records the attachment before Main can write its owned rows through the bridge. */
    fun onMainAttaching() = synchronized(guard) {
        if (state == HydrationState.HYDRATING) mainAttachedDuringHydration = true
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
            if (closed || runtime.lifecycle.state != DaemonState.SERVING || state != HydrationState.DEHYDRATED) return
            scheduleHydrateLocked()
        }
        if (ack == HydrateAck.SCHEDULED) runtime.toast.show("复水")
    }

    /**
     * Schedules the same hydrate job from a handler that already holds the lifecycle's exclusive
     * gate. The job itself waits for that gate after this handler returns; the public request's
     * `SERVING` precondition must not be applied to the already-exclusive caller.
     */
    fun requestHydrateFromExclusive(onlyDehydrated: Boolean = true): HydrateAck = synchronized(guard) {
        if (closed || (onlyDehydrated && state != HydrationState.DEHYDRATED)) {
            return HydrateAck.UNAVAILABLE
        }
        scheduleHydrateLocked()
    }

    private fun scheduleHydrateLocked(): HydrateAck =
        when (state) {
            HydrationState.HYDRATED -> HydrateAck.ALREADY
            HydrationState.HYDRATING -> {
                if (runtime.session == null && job?.isActive != true) {
                    // Retry registration and visibility if Main has yet to attach.
                    startJobLocked()
                    HydrateAck.SCHEDULED
                } else {
                    HydrateAck.ALREADY
                }
            }
            HydrationState.DEHYDRATING -> {
                pendingHydrate = true
                HydrateAck.SCHEDULED
            }
            HydrationState.DEHYDRATED -> {
                state = HydrationState.HYDRATING
                startJobLocked()
                HydrateAck.SCHEDULED
            }
        }

    /** A manual `DaemonMain hydrate` process waits for Companion to supply its AppSession. */
    fun awaitCompanionHydration() {
        synchronized(guard) {
            if (closed) return
            companionEntryPending = true
        }
    }

    /** A cold daemon classifies the actual Main visibility when Companion first attaches. */
    fun reconcileCompanionEntry(mainHidden: Boolean?) {
        synchronized(guard) {
            if (closed || !companionEntryPending) return
            companionEntryPending = false
            if (state == HydrationState.HYDRATED) {
                state = if (mainHidden == false) HydrationState.HYDRATED else HydrationState.DEHYDRATED
            }
        }
    }

    /** Returns false when dehydrate is not allowed from the current state. */
    fun beginDehydrate(onlyHydrated: Boolean = false): Boolean = synchronized(guard) {
        if (closed || runtime.lifecycle.state == DaemonState.STOPPING) {
            return false
        }
        if (onlyHydrated && state != HydrationState.HYDRATED) return false
        when (state) {
            HydrationState.HYDRATED, HydrationState.DEHYDRATED -> {
                state = HydrationState.DEHYDRATING
                true
            }
            HydrationState.HYDRATING, HydrationState.DEHYDRATING -> false
        }
    }

    /** Always ends in `DEHYDRATED`; a hydrate requested during cleanup starts next. */
    fun finishDehydrate() {
        synchronized(guard) {
            if (closed) return
            if (pendingHydrate) {
                pendingHydrate = false
                state = HydrationState.HYDRATING
                startJobLocked()
            } else {
                state = HydrationState.DEHYDRATED
            }
        }
    }

    /** Transitions `HYDRATING` to `HYDRATED` after the App pushed its policy. */
    fun complete(): Boolean = synchronized(guard) {
        if (closed || state != HydrationState.HYDRATING) return false
        if (runtime.lifecycle.state == DaemonState.STOPPING) return false
        state = HydrationState.HYDRATED
        job?.cancel()
        job = null
        true
    }

    /** The instance is stopping: no conversion may start and no job may change the state. */
    fun close() {
        val running = synchronized(guard) {
            closed = true
            pendingHydrate = false
            companionEntryPending = false
            val current = job
            job = null
            current
        }
        runBlocking { running?.cancelAndJoin() }
    }

    private fun startJobLocked() {
        if (job?.isActive == true) return
        lastError = null
        mainAttachedDuringHydration = runtime.session != null
        job = runtime.scope.launch { runHydrate() }
    }

    private suspend fun runHydrate() {
        val gate = try {
            runtime.lifecycle.exclusive(HYDRATE_OPERATION, HYDRATE_EXCLUSIVE_TIMEOUT_MS)
        } catch (failure: RpcException) {
            failed("could not start hydrate: ${failure.describe()}")
            return
        }
        var aborted = false
        val restoreFailure = try {
            // The App may have completed hydration while this job waited for the gate, and a stop
            // may own the instance now.
            if (closing() || state != HydrationState.HYDRATING) {
                aborted = true
                null
            } else {
                val hasBinder = runtime.hydrationPackages() != null
                when {
                    hasBinder -> restoreTekit()
                    else -> "there is no retained package service binder to hydrate tekit"
                }
            }
        } finally {
            gate.close()
        }
        if (aborted) return
        if (restoreFailure != null) {
            failed(restoreFailure)
            return
        }
        if (closing() || state != HydrationState.HYDRATING) return
        runtime.bridge.reattach()
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P && waitingForMain()) {
            val launchAccepted = retryMainLaunch(launchAlreadyAccepted = false, promptOnFirstFailure = true)
            if (waitingForMain() && openCompanionTouchPrompt()) {
                retryMainLaunch(launchAccepted)
            }
            if (waitingForMain()) rollbackLaunchTimeout()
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
        !closing() && state == HydrationState.HYDRATING &&
            !mainAttachedDuringHydration && runtime.session == null

    private fun rollbackLaunchTimeout() {
        try {
            val gate = runtime.lifecycle.exclusive("hydrate rollback", HYDRATE_EXCLUSIVE_TIMEOUT_MS)
            try {
                synchronized(guard) {
                    if (!waitingForMain()) return
                    state = HydrationState.DEHYDRATING
                }
                val launchError = lastError
                recordFailure("Main did not attach within the launch window" +
                    if (launchError == null) "" else ": $launchError")
                val packages = runtime.hydrationPackages() ?: error("the package service is unavailable")
                val report = LifecycleReport()
                val mainHidden = DehydrateHandlers(runtime).rollbackBeforeMainAttach(packages, report)
                check(mainHidden && report.succeeded) {
                    report.failures.joinToString { it.error.message }.ifBlank { "Main is not hidden" }
                }
                synchronized(guard) {
                    job = null
                    finishDehydrate()
                }
            } finally {
                gate.close()
            }
        } catch (failure: Exception) {
            if (closing()) return
            recordFailure("could not roll back hydration: ${failure.describe()}")
            runtime.scheduleShutdown()
            return
        }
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
        val selfRow = runtime.selfRow
            ?: runtime.mdmCatalog.queryByPackage(Endpoints.APP_PACKAGE)?.also { runtime.selfRow = it }
            ?: return "tekit's self MDM row is not known"
        try {
            runtime.mdmCatalog.upsert(selfRow)
            runtime.settings.addInstallWhitelist(Endpoints.APP_PACKAGE)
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
                if (packages.isApplicationHidden(Endpoints.APP_PACKAGE)) {
                    packages.setApplicationHidden(Endpoints.APP_PACKAGE, false)
                }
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

    private fun failed(message: String) {
        recordFailure(message)
        synchronized(guard) {
            if (!closed && state == HydrationState.HYDRATING) {
                state = HydrationState.DEHYDRATED
                // Let a retry start a new job while this one is unwinding.
                job = null
            }
        }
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
