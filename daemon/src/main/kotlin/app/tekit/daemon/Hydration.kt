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
    private var entryHydrationAvailable = false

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
    }

    /**
     * The fresh `DaemonMain hydrate` process after the boot helper's package bring-up. It has no
     * retained package binder. It notifies MDM once and launches the App; package work belongs to
     * the helper and the App restores its owned rows from its own state and the installed packages.
     * The entry branch stays active until the first hydration completes, so a dead or never-attached
     * App can be launched again by a repeated hydrate request.
     */
    fun startEntryHydration() {
        synchronized(guard) {
            if (closed) return
            entryHydrationAvailable = true
            if (state == HydrationState.HYDRATING) return
            state = HydrationState.HYDRATING
            startJobLocked()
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
        entryHydrationAvailable = false
        true
    }

    /** The instance is stopping: no conversion may start and no job may change the state. */
    fun close() {
        val running = synchronized(guard) {
            closed = true
            pendingHydrate = false
            entryHydrationAvailable = false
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
        // The boot-launched hydrate entry wins over an early App attach. The App may already hold
        // this daemon's binder before the first hydrate job runs, but it has not written a self row
        // yet; treating that binder as a daemon-led full hydrate would fail on the missing row.
        // The entry branch stays active until the first hydration completes; a launch alone does
        // not consume it, so a dead or never-attached App can be launched again.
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
                val entry = entryBranchAvailable()
                val hasBinder = runtime.retainedPackages() != null
                when {
                    entry -> refreshEntryBringUp()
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
        val packages = runtime.retainedPackages()
            ?: return "there is no retained package service binder to hydrate tekit"
        val selfRow = runtime.selfRow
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

    /**
     * The boot helper already registered and unhid tekit before this fresh process started. Notify
     * MDM once before launching the App; a refresh failure is recorded but does not prevent the
     * App from attaching and writing its rows.
     */
    private fun refreshEntryBringUp(): String? {
        val failure = refreshMdm()
        if (failure != null) {
            lastError = failure
            runtime.recordError("hydrate: $failure")
            Log.w(TAG, failure)
        }
        return null
    }

    private fun refreshMdm(): String? = try {
        runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        null
    } catch (failure: Exception) {
        "could not refresh the MDM catalogue: ${failure.describe()}"
    }

    private fun entryBranchAvailable(): Boolean = synchronized(guard) { entryHydrationAvailable }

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
        const val APP_MAIN_COMPONENT = Endpoints.APP_PACKAGE + "/app.tekit.MainActivity"
    }
}
