package app.tekit.daemon.ensure

import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.VpnRestore
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.VpnRestoreFailure
import app.tekit.protocol.describe
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the device state tekit depends on at the value of the App's [DevicePolicy].
 *
 * One pass is one call to every [Ensurer]; a pass holds [passLock], so a policy change, a repair,
 * the ten-second loop and an in-flight pass never write concurrently. Nothing is persisted: the
 * policy is the App's, and after a daemon restart the App pushes it again while the default policy
 * covers the interval.
 *
 * Turning the VPN off runs [VpnRestore] once, on that policy push (the App may be gone, but the
 * default policy has already written the always-on state). The loop never restores: while the
 * policy keeps the VPN off, the VPN ensurers return immediately, and only an explicit repair
 * retries a failed restore. The restore result stays in [PermissionSnapshot.vpnRestoreFailures]
 * until the VPN is enabled again or a repair succeeds.
 *
 * The engine is alive for the daemon instance, not for one App attachment. A pass without an
 * attached session still keeps the settings that do not need the package service, and the ensurers
 * that do need it skip until the App comes back.
 */
internal class EnsureEngine(private val runtime: DaemonRuntime) {
    private val ensurers: List<Ensurer> = listOf(
        AccessibilityEnsurer(runtime.settings),
        VpnAppOpEnsurer(runtime),
        AlwaysOnVpnEnsurer(runtime.settings),
        VpnIconEnsurer(runtime.settings),
        AssistantEnsurer(runtime.settings),
        UsbDebuggingEnsurer(runtime.helperPolicy, runtime.settings),
        BluetoothEnsurer(runtime.helperPolicy),
        DocumentsUiEnsurer(runtime),
        VpnConsentEnsurer(runtime),
        PersistentAppsEnsurer(runtime.settings),
    )

    /** Held by every pass and by every snapshot, so a read never observes a half-applied pass. */
    private val passLock = ReentrantLock()

    /** Guards [policy], [job] and [stopped]; never held while a pass runs. */
    private val guard = Any()

    private var job: Job? = null

    /** Null until the App pushes its policy; a pass then uses [DEFAULT_POLICY]. */
    private var policy: DevicePolicy? = null

    /** The one-shot restore result of the current disabled transition; guarded by [passLock]. */
    private var restoreFailures: List<VpnRestoreFailure> = emptyList()

    @Volatile
    private var stopped = false

    /**
     * Starts the loop and runs the default policy at once, then every ten seconds. A second call is
     * a no-op, so an App reattach keeps the loop it already has.
     */
    fun start(scope: CoroutineScope) {
        synchronized(guard) {
            if (job != null || stopped) return
            job = launchLoop(scope)
        }
    }

    /**
     * Revives the loop after [stop]. A teardown that failed after stopping the engine uses this so
     * the daemon keeps serving with the App's policy applied.
     */
    fun restart(scope: CoroutineScope) {
        synchronized(guard) {
            if (job != null) return
            stopped = false
            job = launchLoop(scope)
        }
    }

    private fun launchLoop(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            try {
                passLock.withLock { runPassLocked() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                Log.w(TAG, "ensure pass failed: ${failure.describe()}", failure)
            }
            delay(POLL_MS)
        }
    }

    /** Records the App's policy and applies it now; returns the resulting gate snapshot. */
    fun apply(policy: DevicePolicy): PermissionSnapshot = passLock.withLock {
        val previous = synchronized(guard) {
            val previousPolicy = this.policy
            this.policy = policy
            previousPolicy
        }
        if (policy.vpnEnabled) {
            restoreFailures = emptyList()
        } else if (shouldRestoreVpn(previous?.vpnEnabled, policy.vpnEnabled)) {
            restoreFailures = runVpnRestore()
        }
        runPassLocked()
        readSnapshotLocked()
    }

    /** Applies the current policy now; used by `system.repair`. */
    fun repair(): PermissionSnapshot = passLock.withLock {
        val current = synchronized(guard) { policy }
        // An explicit repair retries a failed one-shot restore; the loop never does.
        if (current?.vpnEnabled == false && restoreFailures.isNotEmpty()) {
            restoreFailures = runVpnRestore()
        }
        runPassLocked()
        readSnapshotLocked()
    }

    /** Reads the snapshot without writing. */
    fun snapshot(): PermissionSnapshot = passLock.withLock { readSnapshotLocked() }

    /** The policy the App last pushed, or null before the first `system.policy`. */
    fun currentPolicy(): DevicePolicy? = synchronized(guard) { policy }

    /**
     * Stops the loop and waits for a pass that is already running. Idempotent, so calling it both
     * before the lifecycle hooks and from the exit hook is safe.
     */
    fun stop() {
        val running = synchronized(guard) {
            stopped = true
            val current = job
            job = null
            current
        }
        running?.cancel()
        // A pass that started before the cancel holds the lock; acquiring it waits for that pass.
        passLock.withLock { }
    }

    private fun runPassLocked() {
        if (stopped) return
        val desired = synchronized(guard) { policy } ?: DEFAULT_POLICY
        for (ensurer in ensurers) {
            ensurer.apply(desired)
        }
    }

    /** Runs the one-shot restore against the state as it is now; called under [passLock]. */
    private fun runVpnRestore(): List<VpnRestoreFailure> = VpnRestore(
        settings = runtime.settings,
        appOps = runtime.appOps,
        packages = runtime.packages,
        appUid = runtime.session?.appUid,
    ).run()

    private fun readSnapshotLocked(): PermissionSnapshot {
        val current = synchronized(guard) { policy } ?: DEFAULT_POLICY
        val failures = restoreFailures
        val session = runtime.session
        if (session == null) {
            return PermissionSnapshot(
                accessibility = false,
                vpnAppOp = false,
                alwaysOnVpn = false,
                lockdown = false,
                vpnEnabled = current.vpnEnabled,
                vpnRestoreFailures = failures,
            )
        }
        return permissionSnapshot(
            accessibilityServices = runtime.settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES),
            accessibilityEnabled = runtime.settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED),
            vpnAppOp = runtime.appOps.checkOp(AppOps.ACTIVATE_VPN, session.appUid, Endpoints.APP_PACKAGE),
            alwaysOnVpnApp = runtime.settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP),
            alwaysOnVpnLockdown = runtime.settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN),
            vpnEnabled = current.vpnEnabled,
            vpnRestoreFailures = failures,
        )
    }

    private companion object {
        const val TAG = "tekit-daemon-ensure"
        const val POLL_MS = 10_000L

        val DEFAULT_POLICY = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = false,
            allowBluetooth = false,
            vpnEnabled = true,
            alwaysRunApps = emptyList(),
        )
    }
}
