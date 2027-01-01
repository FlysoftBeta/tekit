package app.tekit.daemon.ensure

import android.os.Build
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.LauncherCleanup
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.Packages
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ResizableActivitiesSettings
import app.tekit.protocol.HydrationState
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.describe
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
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

    /** Held by every pass and by every snapshot, so a read never observes a half-applied pass. */
    private val passLock = ReentrantLock()

    /** Guards [policy], [job] and [stopped]; never held while a pass runs. */
    private val guard = Any()

    private var job: Job? = null

    /** Null until the App pushes its policy; a pass then uses [DEFAULT_POLICY]. */
    private var policy: DevicePolicy? = null

    @Volatile
    private var stopped = false

    /** Starts the loop if needed, including after [stop], with the current or default policy. */
    fun restart(scope: CoroutineScope) {
        synchronized(guard) {
            if (job != null) return
            stopped = false
            job = launchLoop(scope)
        }
    }

    private fun launchLoop(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        coroutineScope {
            launch { launcherCleanup.run() }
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
    }

    /** Records the App's policy and applies it now; returns the resulting gate snapshot. */
    fun apply(policy: DevicePolicy, autoStopOemComponents: Boolean? = null): PermissionSnapshot = passLock.withLock {
        synchronized(guard) { this.policy = policy }
        if (autoStopOemComponents != null) launcherCleanup.setEnabled(autoStopOemComponents)
        reconcileAndReadSnapshotLocked()
    }

    /** Reconciles the VPN gates during the exclusive hydration step, before Main attaches. */
    fun ensureVpnAfterUnhide(packages: Packages) = passLock.withLock {
        for (ensurer in vpnEnsurers { packages }) {
            ensurer.apply(DEFAULT_POLICY)
        }
    }

    /** Applies the current policy now; used by `system.repair`. */
    fun repair(): PermissionSnapshot = passLock.withLock {
        if (hydrated() && Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            runCatching { ResizableActivitiesSettings.enable(runtime.settings::global, runtime.settings::putGlobal) }
                .onFailure { Log.w(TAG, "could not enable forced activity resizing", it) }
        }
        reconcileAndReadSnapshotLocked()
    }

    private fun reconcileAndReadSnapshotLocked(): PermissionSnapshot {
        if (hydrated()) runPassLocked()
        return readSnapshotLocked()
    }

    /** Reads the snapshot without writing. */
    fun snapshot(): PermissionSnapshot = passLock.withLock { readSnapshotLocked() }

    /** The policy the App last pushed, or null before the first `system.policy`. */
    fun currentPolicy(): DevicePolicy? = synchronized(guard) { policy }

    /**
     * Captures the current policy and stops the loop. The caller decides whether the policy is
     * cleared (dehydrate) or kept for a later [restart] (teardown).
     */
    fun pause(): DevicePolicy? {
        val current = currentPolicy()
        stop()
        return current
    }

    /** Drops the App's policy after [pause]; only a stopped engine may clear it. */
    fun clearPolicy() {
        synchronized(guard) {
            check(stopped) { "the ensure engine must be stopped before its policy is cleared" }
            policy = null
            launcherCleanup.setEnabled(false)
        }
    }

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
        if (stopped || !hydrated()) return
        val desired = synchronized(guard) { policy } ?: DEFAULT_POLICY
        for (ensurer in ensurers) {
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

        val DEFAULT_POLICY = DevicePolicy(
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
