package app.tekit.daemon.policy

import android.os.Build
import android.util.Log
import app.tekit.daemon.DaemonCall
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.LauncherCleanup
import app.tekit.daemon.Lifecycle
import app.tekit.daemon.system.DocumentsUiSettings
import app.tekit.daemon.system.PersistentAppsPolicy
import app.tekit.daemon.system.SprdStartup
import app.tekit.daemon.system.reconcileSetting
import app.tekit.protocol.DevicePolicy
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
 * Schedules reconciliation of the device settings required by Main's [DevicePolicy].
 *
 * A pass holds a lifecycle write permit and [passLock]. The permit orders it with other mutations,
 * including hydration and cleanup. The lock orders policy work with Main attachment changes.
 *
 * Policy lives for the daemon instance. A pass without an attached Main reconciles settings
 * accessible without Main's package service.
 */
internal class DevicePolicyReconciler(private val runtime: DaemonRuntime) {
    private val launcherCleanup = LauncherCleanup(runtime)

    private val passLock = runtime.devicePolicyLock
    private var job: Job? = null
    private var policy: DevicePolicy? = null
    private var persistentAppsPolicy = PersistentAppsPolicy.EMPTY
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
                } catch (failure: Exception) {
                    Log.w(TAG, "device policy reconciliation failed: ${failure.describe()}", failure)
                }
                delay(POLL_MS)
            }
        }
    }

    /** Records Main's policy and reconciles it when hydrated. */
    fun apply(
        call: DaemonCall,
        policy: DevicePolicy,
        autoStopOemComponents: Boolean? = null,
        managedApps: List<String>? = null,
    ) = passLock.withLock {
        val permit = runtime.requireMainWrite(call)
        if (runtime.hydration.state == HydrationState.NOT_HYDRATED) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Main must be visible to set device policy")
        }
        this.policy = policy
        persistentAppsPolicy = PersistentAppsPolicy.from(policy, managedApps, persistentAppsPolicy.scope)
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

    fun hasPolicy(): Boolean = passLock.withLock { policy != null }

    fun managesPersistence(packageName: String): Boolean = passLock.withLock {
        packageName in persistentAppsPolicy.scope
    }

    /** Withdraws normal policy writes and clears the policy before dehydrate cleanup. */
    fun beginDehydrate(call: DaemonCall): Set<String> = passLock.withLock {
        runtime.requireMainWrite(call)
        if (!runtime.hydration.beginDehydrate()) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the daemon cannot dehydrate from ${runtime.hydration.state}",
            )
        }
        val scope = persistentAppsPolicy.scope
        suspendLocked(clearPolicy = true)
        scope
    }

    /** Teardown retains the policy for recovery if cleanup fails. */
    fun beginTeardown(call: DaemonCall): Set<String> = passLock.withLock {
        runtime.requireMainWrite(call)
        suspendLocked(clearPolicy = false)
        persistentAppsPolicy.scope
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
            persistentAppsPolicy = PersistentAppsPolicy.EMPTY
            launcherCleanup.setEnabled(false)
        }
    }

    /** Waits for a running pass and stops the loop during daemon shutdown. */
    fun stop() = passLock.withLock { suspendLocked(clearPolicy = false) }

    private fun runPassLocked(permit: Lifecycle.Exclusive) {
        if (stopped || !hydrated()) return
        val desired = policy ?: return
        val packages = runtime.packages
        runtime.vpnSettings.reconcile(permit, packages)
        reconcileSetting(permit, "persistent-apps") {
            runtime.persistentApps.reconcile(persistentAppsPolicy, packages)
        }
        reconcileSetting(permit, "accessibility") { runtime.accessibilitySettings.reconcile() }
        reconcileSetting(permit, "assistant") { runtime.assistantSettings.reconcile() }
        reconcileSetting(permit, "usb-debugging") { runtime.usbDebugging.reconcile(desired.usbDebugging) }
        reconcileSetting(permit, "bluetooth") { runtime.helperPolicy.reconcileBluetooth(desired.allowBluetooth) }
        reconcileSetting(permit, "documents-ui") {
            DocumentsUiSettings.reconcile(packages, desired.allowDocumentsUi)
        }
        reconcileSetting(permit, "sprd-startup", SprdStartup::reconcile)
    }

    private fun hydrated(): Boolean = runtime.hydration.state == HydrationState.HYDRATED

    private fun readSnapshotLocked(): PermissionSnapshot {
        val session = runtime.session ?: return NOTHING_SET
        return permissionSnapshot(
            accessibilityServices = runtime.accessibilitySettings.services(),
            accessibilityEnabled = runtime.accessibilitySettings.enabledFlag(),
            vpnAppOp = runtime.vpnSettings.appOpAllowed(session.appUid),
            alwaysOnVpnApp = runtime.vpnSettings.alwaysOnApp(),
            alwaysOnVpnLockdown = runtime.vpnSettings.lockdownSetting(),
        )
    }

    private companion object {
        const val TAG = "tekit-daemon-policy"
        const val POLL_MS = 10_000L
        const val BUSY_RETRY_MS = 250L

        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            vpnAppOp = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
    }
}
