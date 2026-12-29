package app.tekit.daemon

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.ServiceManager
import android.util.Log
import android.view.KeyEvent
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.system.NetworkKillLoop
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The single owner of the daemon's hydration state.
 *
 * An interrupted Android 9 recovery starts `DEHYDRATED` so Companion can request another attempt.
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
    private var recoveryPending = false

    /** Runs with the instance lock held, before either bridge can attach. */
    fun restoreInterruptedAttempt() {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) return
        recoveryPending = try {
            runtime.settings.secure(RECOVERY_PENDING_SETTING) == "1"
        } catch (failure: Exception) {
            val message = "could not read pending hydration: ${failure.describe()}"
            state = HydrationState.DEHYDRATED
            lastError = message
            runtime.recordError("hydrate: $message")
            Log.w(TAG, message, failure)
            return
        }
        if (recoveryPending) {
            state = HydrationState.DEHYDRATED
            clearRecoveryAssistant()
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
        if (recoveryPending) {
            clearRecoveryAssistant()
            runtime.settings.putSecure(RECOVERY_PENDING_SETTING, null)
            check(runtime.settings.secure(RECOVERY_PENDING_SETTING) == null) {
                "could not clear the pending hydration setting"
            }
            recoveryPending = false
        }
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
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            delay(MAIN_BRIDGE_GRACE_MS)
            if (!waitingForMain()) return
            val assistantFailure = try {
                tryRecoveryAssistant()
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = "could not start Main through Assist: ${failure.describe()}"
                Log.w(TAG, message, failure)
                message
            }
            if (!waitingForMain()) return
            startMainIfCold()
            if (!awaitMain()) {
                synchronized(guard) {
                    if (waitingForMain()) {
                        failed(assistantFailure ?: "Main did not attach after Assist and activity start")
                    }
                }
            }
        }
    }

    private suspend fun tryRecoveryAssistant() {
        check(currentAndroidUser() == Endpoints.USER_ID) { "user 0 is not the foreground user" }
        try {
            synchronized(guard) {
                if (!waitingForMain()) return
                runtime.settings.putSecure(EnsureTargets.ASSISTANT, RECOVERY_ASSISTANT)
                check(runtime.settings.secure(EnsureTargets.ASSISTANT) == RECOVERY_ASSISTANT) {
                    "could not select the recovery assistant"
                }
            }
            currentCoroutineContext().ensureActive()
            if (!waitingForMain()) return
            val input = ProcessBuilder("/system/bin/input", "keyevent", KeyEvent.KEYCODE_ASSIST.toString())
                .redirectErrorStream(true)
                .start()
            try {
                check(withTimeoutOrNull(ASSIST_COMMAND_TIMEOUT_MS) {
                    while (input.isAlive && waitingForMain()) delay(ASSIST_POLL_MS)
                    !waitingForMain() || input.exitValue() == 0
                } == true) { "Assist input failed or timed out" }
            } finally {
                input.destroy()
            }
            if (waitingForMain()) {
                runtime.bridge.reattach()
                awaitMain()
            }
        } finally {
            synchronized(guard) { clearRecoveryAssistant() }
        }
    }

    private fun currentAndroidUser(): Int {
        val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: error("the activity manager is unavailable")
        val user = IActivityManager::class.java.getMethod("getCurrentUser").invoke(am)
            ?: error("the current Android user is unavailable")
        return user.javaClass.getField("id").getInt(user)
    }

    private fun clearRecoveryAssistant() {
        try {
            runtime.settings.clearSecureIfMatching(EnsureTargets.ASSISTANT, RECOVERY_ASSISTANT)
        } catch (failure: Exception) {
            Log.w(TAG, "could not clear the recovery assistant: ${failure.describe()}", failure)
        }
    }

    private fun waitingForMain(): Boolean =
        !closing() && state == HydrationState.HYDRATING && runtime.session == null

    private suspend fun awaitMain(): Boolean = withTimeoutOrNull(MAIN_BRIDGE_GRACE_MS) {
        while (waitingForMain()) delay(ASSIST_POLL_MS)
        true
    } == true

    /** An explicit activity start can wake Main on Android 9 ROMs that block provider cold starts. */
    private fun startMainIfCold() {
        if (closing() || state != HydrationState.HYDRATING || runtime.session != null) return
        try {
            val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
                ?: error("the activity manager is unavailable")
            val mainRunning = am.runningAppProcesses.orEmpty().any {
                isMainHydrationProcess(it.processName, it.uid)
            }
            if (mainRunning || closing() || state != HydrationState.HYDRATING || runtime.session != null) return

            val start = IActivityManager::class.java.methods.single {
                it.name == "startActivityAsUser" && it.parameterTypes.size == 11
            }
            val intent = Intent().setComponent(ComponentName(Endpoints.APP_PACKAGE, MAIN_SETTINGS_ACTIVITY))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // The daemon supplies system attribution and has no registered application thread.
            val result = start.invoke(
                am, null, "android", intent, null, null, null, 0, 0, null, null, Endpoints.USER_ID,
            ) as Int
            check(result >= 0) { "startActivityAsUser returned $result" }
            Log.i(TAG, "requested Main activity start after the bridge grace period (result=$result)")
        } catch (failure: Exception) {
            val cause = (failure as? InvocationTargetException)?.targetException ?: failure
            val message = "could not start Main after unhide: ${cause.describe()}"
            lastError = message
            runtime.recordError("hydrate: $message")
            Log.w(TAG, message, cause)
        }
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
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P && !recoveryPending) {
                    runtime.settings.putSecure(RECOVERY_PENDING_SETTING, "1")
                    check(runtime.settings.secure(RECOVERY_PENDING_SETTING) == "1") {
                        "could not persist pending hydration"
                    }
                    recoveryPending = true
                }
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
        const val MAIN_BRIDGE_GRACE_MS = 5_000L
        const val ASSIST_POLL_MS = 100L
        const val ASSIST_COMMAND_TIMEOUT_MS = 2_000L
        const val RECOVERY_PENDING_SETTING = "tekit_hydration_pending"
        const val RECOVERY_ASSISTANT = "app.tekit/app.tekit.HydrationAssistActivity"
        const val MAIN_SETTINGS_ACTIVITY = "app.tekit.SettingsActivity"
    }
}

internal fun isMainHydrationProcess(processName: String, uid: Int): Boolean =
    processName == Endpoints.APP_PACKAGE && uid >= 0 && uid / ANDROID_UID_USER_RANGE == Endpoints.USER_ID

private const val ANDROID_UID_USER_RANGE = 100_000
