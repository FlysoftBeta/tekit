package app.tekit.daemon.ensure

import android.util.Log
import app.tekit.daemon.system.AppOps
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot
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

/** The ensurers one engine runs, in pass order. */
internal enum class EnsureKind {
    ACCESSIBILITY,
    VPN_APP_OP,
    ALWAYS_ON_VPN,
    VPN_ICON,
    ASSISTANT,
    USB_DEBUGGING,
    BLUETOOTH,
    DOCUMENTS_UI,
    VPN_CONSENT,
    PERSISTENT_APPS,
    AUTO_ACTIVATION,
}

/**
 * The ensurers an engine runs when [includeAssistant] is set. The assistant is the App's dock
 * shortcut; the main-user scope has no dock UI, so the main engine omits it.
 */
internal fun ensureKinds(includeAssistant: Boolean): List<EnsureKind> = buildList {
    add(EnsureKind.ACCESSIBILITY)
    add(EnsureKind.VPN_APP_OP)
    add(EnsureKind.ALWAYS_ON_VPN)
    add(EnsureKind.VPN_ICON)
    if (includeAssistant) add(EnsureKind.ASSISTANT)
    add(EnsureKind.USB_DEBUGGING)
    add(EnsureKind.BLUETOOTH)
    add(EnsureKind.DOCUMENTS_UI)
    add(EnsureKind.VPN_CONSENT)
    add(EnsureKind.PERSISTENT_APPS)
    add(EnsureKind.AUTO_ACTIVATION)
}

/** A running ensure loop that can be stopped. */
internal fun interface EnsureStopper {
    fun stop()
}

/** Stops every engine that exists; a missing engine is a no-op. */
internal fun stopEnsureEngines(vararg engines: EnsureStopper?) {
    for (engine in engines) {
        engine?.stop()
    }
}

/**
 * Keeps the device state tekit depends on at the value of the App's [DevicePolicy].
 *
 * One pass is one call to every [Ensurer]; a pass holds [passLock], so a policy change, a repair,
 * the ten-second loop and an in-flight pass never write concurrently. Nothing is persisted: the
 * policy is the App's, and after a daemon restart the App pushes it again. No pass writes anything
 * before the Primary has pushed its first policy.
 *
 * The engine reconciles one [PolicyScope]. An engine built with [includeAssistant] includes
 * [AssistantEnsurer]; the main-user engine of a daemon omits it. [AutoActivationEnsurer] runs
 * regardless of [includeAssistant] and writes the main user's auto-activation mirror.
 *
 * The engine only reconciles the desired state. While the policy keeps the VPN off, the three VPN
 * ensurers return immediately; the one-shot cleanup is the separate `vpn.restore` op.
 *
 * The engine is alive for the daemon instance, not for one App attachment. A pass without an
 * attached session still keeps the settings that do not need the package service, and the ensurers
 * that do need it skip until the App comes back.
 */
internal class EnsureEngine(
    private val policyScope: PolicyScope,
    includeAssistant: Boolean = true,
) : EnsureStopper {
    private val ensurers: List<Ensurer> = ensureKinds(includeAssistant).map { kind ->
        when (kind) {
            EnsureKind.ACCESSIBILITY -> AccessibilityEnsurer(policyScope.settings)
            EnsureKind.VPN_APP_OP -> VpnAppOpEnsurer(policyScope)
            EnsureKind.ALWAYS_ON_VPN -> AlwaysOnVpnEnsurer(policyScope.settings)
            EnsureKind.VPN_ICON -> VpnIconEnsurer(policyScope.settings)
            EnsureKind.ASSISTANT -> AssistantEnsurer(policyScope.settings)
            EnsureKind.USB_DEBUGGING ->
                UsbDebuggingEnsurer(policyScope.helperPolicy, policyScope.settings)
            EnsureKind.BLUETOOTH -> BluetoothEnsurer(policyScope.helperPolicy)
            EnsureKind.DOCUMENTS_UI -> DocumentsUiEnsurer(policyScope)
            EnsureKind.VPN_CONSENT -> VpnConsentEnsurer(policyScope)
            EnsureKind.PERSISTENT_APPS -> PersistentAppsEnsurer(policyScope.settings)
            EnsureKind.AUTO_ACTIVATION -> AutoActivationEnsurer(policyScope.settings)
        }
    }

    /** Held by every pass and by every snapshot, so a read never observes a half-applied pass. */
    private val passLock = ReentrantLock()

    /** Guards [policy], [job] and [stopped]; never held while a pass runs. */
    private val guard = Any()

    private var job: Job? = null

    /** Null until the Primary pushes its policy; a pass before that applies nothing. */
    private var policy: DevicePolicy? = null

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
     * Revives the loop after [stop]. A `companion.remove` that failed after stopping the engine uses
     * this so the daemon keeps serving with the App's policy applied.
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
        synchronized(guard) { this.policy = policy }
        runPassLocked()
        readSnapshotLocked()
    }

    /** Applies the current policy now; used by `system.repair`. */
    fun repair(): PermissionSnapshot = passLock.withLock {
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
    override fun stop() {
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
        val desired = synchronized(guard) { policy } ?: return
        for (ensurer in ensurers) {
            ensurer.apply(desired)
        }
    }

    private fun readSnapshotLocked(): PermissionSnapshot {
        val appUid = policyScope.appUid() ?: return NOTHING_SET
        return permissionSnapshot(
            accessibilityServices = policyScope.settings.secure(
                EnsureTargets.ACCESSIBILITY_SERVICES,
            ),
            accessibilityEnabled = policyScope.settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED),
            vpnAppOp = policyScope.appOps.checkOp(
                AppOps.ACTIVATE_VPN,
                appUid,
                Endpoints.APP_PACKAGE,
            ),
            alwaysOnVpnApp = policyScope.settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP),
            alwaysOnVpnLockdown = policyScope.settings.secure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN),
        )
    }

    private companion object {
        const val TAG = "tekit-daemon-ensure"
        const val POLL_MS = 10_000L

        val DEFAULT_POLICY = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = false,
            allowBluetooth = false,
            vpnEnabled = false,
            autoActivation = false,
            alwaysRunApps = emptyList(),
            assistantEnabled = true,
        )

        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            vpnAppOp = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
    }
}
