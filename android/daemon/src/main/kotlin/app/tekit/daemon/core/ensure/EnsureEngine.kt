package app.tekit.daemon.core.ensure

import android.util.Log
import app.tekit.daemon.core.SystemContext
import app.tekit.daemon.core.device.UserUnlock
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the device state tekit depends on at its desired value. Every [POLL_MS] each [Ensurer]
 * reads the device and writes what is missing: Android removes the App's accessibility service on
 * force-stop, and the MDM can reset the other settings. Polling is used instead of a
 * `PACKAGE_RESTARTED` receiver because teksystemd's system Context is not an app registered with
 * ActivityManager and `registerReceiver` throws there.
 *
 * Ensurers that follow the App's [DevicePolicy] wait for its first push; the persistent-app list
 * keeps tekit itself from the first pass.
 *
 * Four of the ensurers are the permissions the App needs to start; [snapshot] reports exactly
 * those. Nothing is written before the user unlocks because the secure settings of the
 * direct-boot protected user do not exist yet, nor while the App is not installed.
 */
internal class EnsureEngine(
    private val scope: CoroutineScope,
    private val system: SystemContext,
) {
    private sealed interface State {
        class Running(val poller: Job) : State

        /** Stopped for a removal of tekit, a handover or the exit: nothing is written. */
        data object Stopped : State
    }

    private val accessibility = AccessibilityEnsurer(system)
    private val activateVpn = VpnActivateOpEnsurer(system)
    private val alwaysOn = AlwaysOnVpnEnsurer(system)
    private val mdmserviceVpn = MdmserviceVpnOpEnsurer(system)
    private val usb = UsbDebuggingEnsurer()
    private val ensurers: List<Ensurer> = listOf(
        accessibility,
        activateVpn,
        alwaysOn,
        mdmserviceVpn,
        VpnIconEnsurer(system),
        AssistantEnsurer(system),
        usb,
        DocumentsUiEnsurer(system),
        BluetoothEnsurer(),
        PersistentAppsEnsurer(system),
    )

    /** Held by every write, so a stopped engine has no write left in flight. */
    private val mutex = Mutex()

    /** Guarded by `this`. */
    private var state: State = State.Stopped

    /** Guarded by `this`; null until the App has pushed one. */
    private var desired: DevicePolicy? = null

    fun start() {
        synchronized(this) {
            if (state is State.Running) return
            state = State.Running(
                scope.launch(Dispatchers.IO) {
                    while (true) {
                        applyQuietly()
                        delay(POLL_MS)
                    }
                },
            )
        }
    }

    /** Stops polling and waits for a write in flight; apply requests then only report. */
    suspend fun stop() {
        val running = synchronized(this) {
            val current = state
            state = State.Stopped
            current as? State.Running
        }
        running?.poller?.cancelAndJoin()
        mutex.withLock { }
    }

    private fun running(): Boolean = synchronized(this) { state is State.Running }

    /** Records the App's policy and applies it at once instead of at the next poll. */
    suspend fun setPolicy(policy: DevicePolicy) {
        synchronized(this) { desired = policy }
        applyAll()
    }

    /** One pass over every ensurer; a failing one is logged and does not stop the others. */
    suspend fun applyAll(): Unit = mutex.withLock {
        if (!running() || !UserUnlock.isUnlocked(system)) return
        if (appUidOrNull() == null) return
        val policy = synchronized(this) { desired }
        for (ensurer in ensurers) {
            if (ensurer.requiresPolicy && policy == null) continue
            try {
                ensurer.apply(policy ?: DevicePolicy())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                // A hidden API can throw a LinkageError, not only an RpcException; one ensurer never stops the rest.
                Log.w(TAG, "${ensurer.id} failed: ${failure.describe()}")
            }
        }
    }

    /** The App's repair request; a stopped engine (tekit is being uninstalled) only reports. */
    suspend fun repair(): PermissionSnapshot {
        applyAll()
        return snapshot()
    }

    suspend fun snapshot(): PermissionSnapshot {
        val appUid = appUidOrNull() ?: return NOTHING_SET
        return PermissionSnapshot(
            accessibility = accessibility.observe(),
            activateVpn = activateVpn.observe(appUid),
            alwaysOnVpn = alwaysOn.observePackage(),
            lockdown = alwaysOn.observeLockdown(),
        )
    }

    /**
     * Undoes everything the ensurers keep on the device, in reverse order. Call [stop] first, or the
     * next poll writes everything back. Every ensurer is tried; the first failure is rethrown.
     */
    suspend fun restore(): Unit = mutex.withLock {
        val policy = synchronized(this) { desired } ?: DevicePolicy()
        var first: Throwable? = null
        for (ensurer in ensurers.asReversed()) {
            try {
                ensurer.restore(policy)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                Log.w(TAG, "restoring ${ensurer.id} failed: ${failure.describe()}")
                if (first == null) first = failure
            }
        }
        first?.let { throw it }
    }

    /** Deletes the OEM helper policy that allows USB debugging; part of uninstalling tekit. */
    suspend fun removeUsbPolicy(): Unit = mutex.withLock { usb.removePolicy() }

    private suspend fun applyQuietly() {
        try {
            applyAll()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Throwable) {
            Log.w(TAG, "ensure pass failed: ${failure.describe()}")
        }
    }

    private companion object {
        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            activateVpn = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
        const val TAG = "teksystemd-ensure"
        const val POLL_MS = 10_000L
    }
}
