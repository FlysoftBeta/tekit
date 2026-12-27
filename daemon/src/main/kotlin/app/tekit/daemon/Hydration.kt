package app.tekit.daemon

import android.util.Log
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The single owner of the daemon's hydration state.
 *
 * The state is in memory only. A normal daemon starts `HYDRATED`; `system.dehydrate` moves it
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

    /** Records the request and schedules work. The Action Key toggles only from DEHYDRATED. */
    fun requestHydrate(onlyDehydrated: Boolean = false): HydrateAck = synchronized(guard) {
        val lifecycleState = runtime.lifecycle.state
        if (closed ||
            lifecycleState == DaemonState.STARTING ||
            lifecycleState == DaemonState.STOPPING ||
            (onlyDehydrated && (state != HydrationState.DEHYDRATED || lifecycleState != DaemonState.SERVING))
        ) {
            return HydrateAck.UNAVAILABLE
        }
        scheduleHydrateLocked()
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
                    // The App is gone but hydration never completed; re-run the current branch
                    // (entry refresh + launch, or the full restore) without changing the state.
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
        running?.cancel()
    }

    private fun startJobLocked() {
        if (job?.isActive == true) return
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
            // may own the instance now; neither branch may restore or launch after that.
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
        val launchFailure = launchApp()
        if (launchFailure != null) {
            failed(launchFailure)
        }
    }

    /** True while the instance is stopping or this hydration owner is closed. */
    private fun closing(): Boolean =
        runtime.lifecycle.state == DaemonState.STOPPING || synchronized(guard) { closed }

    /**
     * Restores tekit's own registration and visibility with the retained package binder. It never
     * uses the default policy or starts Ensure; the App launch follows after the exclusive gate is
     * released so the App's hydration handshake is not blocked by the launch.
     */
    private fun restoreTekit(): String? {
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
        try {
            if (packages.isApplicationHidden(Endpoints.APP_PACKAGE)) {
                packages.setApplicationHidden(Endpoints.APP_PACKAGE, false)
            }
            runtime.markSelfRegistered()
        } catch (failure: Exception) {
            return "could not unhide tekit: ${failure.describe()}"
        }
        return null
    }

    private fun refreshMdm(): String? = try {
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        null
    } catch (failure: Exception) {
        "could not refresh the MDM catalogue: ${failure.describe()}"
    }

    private fun launchApp(): String? = try {
        startActivityWithAm(APP_MAIN_COMPONENT)
        Log.i(TAG, "launched ${Endpoints.APP_PACKAGE} to continue hydration")
        null
    } catch (failure: Exception) {
        "could not launch ${Endpoints.APP_PACKAGE}: ${failure.describe()}"
    }

    private fun failed(message: String) {
        lastError = message
        runtime.recordError("hydrate: $message")
        Log.e(TAG, message)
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
        const val APP_MAIN_COMPONENT = Endpoints.APP_PACKAGE + "/app.tekit.DockActivity"
    }
}
