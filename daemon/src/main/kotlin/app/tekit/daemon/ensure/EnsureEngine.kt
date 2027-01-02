package app.tekit.daemon.ensure

import android.os.Build
import android.util.Log
import app.tekit.daemon.DaemonCall
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.LauncherCleanup
import app.tekit.daemon.Lifecycle
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.Packages
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ResizableActivitiesSettings
import app.tekit.protocol.HydrationState
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the device state tekit depends on at the value of the App's [DevicePolicy].
 *
 * A pass holds a lifecycle write permit and [passLock]. The permit orders it with other mutations,
 * including hydration and cleanup. The lock orders policy work with Main attachment changes.
 *
 * The engine is alive for the daemon instance, not for one App attachment. A pass without an
 * attached session still keeps the settings that do not need the package service, and the ensurers
 * that do need it skip until the App comes back.
 */
internal class EnsureEngine(private val runtime: DaemonRuntime) {
    private val launcherCleanup = LauncherCleanup(runtime)
    private val ensurers = vpnEnsurers { runtime.packages } + listOf(
        AccessibilityEnsurer(runtime.settings),
        AssistantEnsurer(runtime.settings),
        UsbDebuggingEnsurer(runtime.helperPolicy, runtime.settings),
        BluetoothEnsurer(runtime.helperPolicy),
        DocumentsUiEnsurer(runtime),
        PersistentAppsEnsurer(runtime.settings),
        SprdStartupEnsurer(),
    )

    private fun vpnEnsurers(packageService: () -> Packages?): List<Ensurer> = listOf(
        VpnAppOpEnsurer(runtime.appOps, packageService),
        VpnConsentEnsurer(packageService),
        VpnIconEnsurer(runtime.settings),
        AlwaysOnVpnEnsurer(runtime.settings),
    )

    private val passLock = runtime.devicePolicyLock
    private var job: Job? = null
    private var policy: DevicePolicy? = null
    private var stopped = false

    private fun startLoopIfReadyLocked() {
        if (job == null && !stopped && policy != null && hydrated()) job = launchLoop()
    }

    private fun launchLoop(): Job = runtime.scope.launch(Dispatchers.IO) {
        coroutineScope {
            launch { launcherCleanup.run() }
            while (isActive) {
                val permit = runtime.lifecycle.tryExclusive("reconcile device policy")
                if (permit == null) {
                    delay(BUSY_RETRY_MS)
                    continue
                }
                try {
                    permit.use {
                        passLock.withLock {
                            coroutineContext.ensureActive()
                            runPassLocked(permit)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Throwable) {
                    Log.w(TAG, "ensure pass failed: ${failure.describe()}", failure)
                }
                delay(POLL_MS)
            }
        }
    }

    /** Records the App's policy and applies it now; returns the resulting gate snapshot. */
    fun apply(call: DaemonCall, policy: DevicePolicy, autoStopOemComponents: Boolean? = null) = passLock.withLock {
        val permit = runtime.requireMainWrite(call)
        if (runtime.hydration.state == HydrationState.NOT_HYDRATED) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Main must be visible to set device policy")
        }
        this.policy = policy
        if (autoStopOemComponents != null) launcherCleanup.setEnabled(autoStopOemComponents)
        startLoopIfReadyLocked()
        runPassLocked(permit)
    }

    /** Serializes the hydration transition and its policy reset with Main's policy RPCs. */
    fun onMainAttached(notHydrated: Boolean) = passLock.withLock {
        runtime.hydration.onMainAttached(notHydrated) {
            suspendLocked(clearPolicy = true)
        }
    }

    /** Reconciles the VPN gates during the exclusive hydration step, before Main attaches. */
    fun ensureVpnAfterUnhide(permit: Lifecycle.Exclusive, packages: Packages) = passLock.withLock {
        for (ensurer in vpnEnsurers { packages }) {
            permit.requireActive()
            ensurer.apply(HYDRATION_VPN_POLICY)
        }
    }

    /** Applies the current policy now; used by `system.repair`. */
    fun repair(call: DaemonCall): PermissionSnapshot = passLock.withLock {
        val permit = runtime.requireMainWrite(call)
        if (!stopped && hydrated() && policy != null && Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            runCatching { ResizableActivitiesSettings.enable(runtime.settings::global, runtime.settings::putGlobal) }
                .onFailure { Log.w(TAG, "could not enable forced activity resizing", it) }
        }
        runPassLocked(permit)
        readSnapshotLocked()
    }

    /** Reads the snapshot without writing. */
    fun snapshot(): PermissionSnapshot = passLock.withLock { readSnapshotLocked() }

    /** The policy the App last pushed, or null before the first `system.policy`. */
    fun currentPolicy(): DevicePolicy? = passLock.withLock { policy }

    /** Withdraws normal policy writes and clears the policy before dehydrate cleanup. */
    fun beginDehydrate(call: DaemonCall): DevicePolicy? = passLock.withLock {
        runtime.requireMainWrite(call)
        if (!runtime.hydration.beginDehydrate()) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the daemon cannot dehydrate from ${runtime.hydration.state}",
            )
        }
        val previous = policy
        suspendLocked(clearPolicy = true)
        previous
    }

    /** Teardown retains the policy for recovery if cleanup fails. */
    fun beginTeardown(call: DaemonCall): DevicePolicy? = passLock.withLock {
        runtime.requireMainWrite(call)
        val previous = policy
        suspendLocked(clearPolicy = false)
        previous
    }

    fun resumeAfterTeardownFailure(call: DaemonCall) = passLock.withLock {
        call.requireWritePermit()
        stopped = false
        startLoopIfReadyLocked()
    }

    /** Completes Main's restoration and enables the policy staged during APP_READY. */
    fun completeHydration(call: DaemonCall) = passLock.withLock {
        runtime.requireMainWrite(call)
        if (policy == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App must push its policy before completing hydration")
        }
        if (!runtime.hydration.complete()) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the daemon cannot complete hydration from ${runtime.hydration.state}",
            )
        }
        stopped = false
        startLoopIfReadyLocked()
    }

    private fun suspendLocked(clearPolicy: Boolean) {
        stopped = true
        job?.cancel()
        job = null
        if (clearPolicy) {
            policy = null
            launcherCleanup.setEnabled(false)
        }
    }

    /** Waits for a running pass and stops the loop during daemon shutdown. */
    fun stop() = passLock.withLock { suspendLocked(clearPolicy = false) }

    private fun runPassLocked(permit: Lifecycle.Exclusive) {
        if (stopped || !hydrated()) return
        val desired = policy ?: return
        for (ensurer in ensurers) {
            permit.requireActive()
            ensurer.apply(desired)
        }
    }

    private fun hydrated(): Boolean = runtime.hydration.state == HydrationState.HYDRATED

    private fun readSnapshotLocked(): PermissionSnapshot {
        val session = runtime.session ?: return NOTHING_SET
        return permissionSnapshot(
            accessibilityServices = runtime.settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES),
            accessibilityEnabled = runtime.settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED),
            vpnAppOp = runtime.appOps.checkOp(AppOps.ACTIVATE_VPN, session.appUid, Endpoints.APP_PACKAGE),
            alwaysOnVpnApp = runtime.settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP),
            alwaysOnVpnLockdown = runtime.settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN),
        )
    }

    private companion object {
        const val TAG = "tekit-daemon-ensure"
        const val POLL_MS = 10_000L
        const val BUSY_RETRY_MS = 250L

        val HYDRATION_VPN_POLICY = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = false,
            allowBluetooth = false,
            vpnEnabled = true,
            alwaysRunApps = emptyList(),
        )

        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            vpnAppOp = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
    }
}
