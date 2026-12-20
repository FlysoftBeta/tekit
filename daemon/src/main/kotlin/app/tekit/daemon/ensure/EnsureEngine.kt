package app.tekit.daemon.ensure

import android.util.Log
import app.tekit.protocol.DevicePolicy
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
    ASSISTANT,
    USB_DEBUGGING,
    BLUETOOTH,
    DOCUMENTS_UI,
    PERSISTENT_APPS,
    AUTO_ACTIVATION,
}

/**
 * The ensurers the main-user engine runs, in pass order. The assistant is the Companion's
 * `DockActivity` entry the main user's assist gesture opens, so the main engine includes it.
 */
internal fun mainEnsureKinds(): List<EnsureKind> = ensureKinds(includeAssistant = true)

/**
 * The ensurers an engine runs when [includeAssistant] is set. The assistant is the Companion's
 * `DockActivity` entry; the main-user engine includes it.
 */
internal fun ensureKinds(includeAssistant: Boolean): List<EnsureKind> = buildList {
    add(EnsureKind.ACCESSIBILITY)
    if (includeAssistant) add(EnsureKind.ASSISTANT)
    add(EnsureKind.USB_DEBUGGING)
    add(EnsureKind.BLUETOOTH)
    add(EnsureKind.DOCUMENTS_UI)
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
 * A pass, a policy apply, a repair and the loop all require the main Companion to be installed:
 * [installed] is the gate derived from the main package installation state. While it is false the
 * policy is still recorded so the daemon can apply it once the install exists, but no ensurer runs
 * and the loop does not start. `system.policy` and `system.repair` therefore keep the settings
 * untouched before the main Companion is installed and after it is removed.
 *
 * The engine reconciles one [PolicyScope]. The main-user engine includes [AssistantEnsurer];
 * [AutoActivationEnsurer] runs regardless of [includeAssistant] and writes the main user's
 * auto-activation mirror.
 *
 * The engine is alive for the daemon instance, not for one App attachment. A pass runs only while
 * [installed] is true; when the main Companion's package/session is unavailable the gate is false
 * and no pass runs until the App and its package service return.
 */
internal class EnsureEngine(
    private val ensurers: List<Ensurer>,
    private val readSnapshot: () -> PermissionSnapshot,
    private val installed: () -> Boolean,
) : EnsureStopper {
    /** Held by every pass and by every snapshot, so a read never observes a half-applied pass. */
    private val passLock = ReentrantLock()

    /** Guards [policy], [job], [stopped] and [setupAttached]. Ensurers run outside this guard. */
    private val guard = Any()

    private var job: Job? = null

    /** Null until the Primary pushes its policy; a pass before that applies nothing. */
    private var policy: DevicePolicy? = null

    private var stopped = false

    /** Limits setup's reconciliation and restart to the Primary that requested setup. */
    private var setupAttached: (() -> Boolean)? = null

    /** Whether the loop is running. */
    internal val isRunning: Boolean
        get() = synchronized(guard) { job != null }

    /**
     * Starts the loop and runs the recorded policy at once, then every ten seconds. A second call
     * is a no-op, so an App reattach keeps the loop it already has. The loop does not start while
     * [installed] is false.
     */
    fun start(scope: CoroutineScope) {
        synchronized(guard) {
            if (job != null || stopped || !installed()) return
            job = launchLoop(scope)
        }
    }

    /**
     * Revives the loop after [stop] when the main Companion is installed. A `companion.remove`
     * that failed after stopping the engine uses this so the daemon keeps serving with the App's
     * policy applied.
     */
    fun restart(scope: CoroutineScope) {
        synchronized(guard) {
            restartLocked(scope)
        }
    }

    /** Revives the loop after setup only while its requesting Primary is still attached. */
    fun restartAfterSetup(scope: CoroutineScope) {
        synchronized(guard) {
            val isAttached = setupAttached ?: return
            restartLocked(scope, isAttached)
        }
    }

    private fun restartLocked(scope: CoroutineScope, isAttached: () -> Boolean = { true }) {
        if (job != null || !isAttached() || !installed() || !isAttached()) return
        stopped = false
        job = launchLoop(scope)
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

    /** Records the App's policy without applying it; the recorded policy applies after install. */
    fun record(policy: DevicePolicy) {
        synchronized(guard) {
            if (setupAttached != null) {
                // An explicit policy push can resume Ensure after an interrupted setup.
                setupAttached = null
                stopped = false
            }
            this.policy = policy
        }
    }

    /** Records the App's policy and applies it when the main Companion is installed. */
    fun apply(policy: DevicePolicy): PermissionSnapshot = passLock.withLock {
        record(policy)
        if (installed()) runPassLocked()
        readSnapshotLocked()
    }

    /** Applies the current policy now when the main Companion is installed; used by `system.repair`. */
    fun repair(): PermissionSnapshot = passLock.withLock {
        if (installed()) runPassLocked()
        readSnapshotLocked()
    }

    /** Applies the policy for the attachment that requested setup, including while the loop is paused. */
    fun reconcileSetup(): DevicePolicy? = passLock.withLock { runPassLocked(forSetup = true) }

    /** Reads the snapshot without writing. */
    fun snapshot(): PermissionSnapshot = passLock.withLock { readSnapshotLocked() }

    /** The policy the App last pushed, or null before the first `system.policy`. */
    fun currentPolicy(): DevicePolicy? = synchronized(guard) { policy }

    /**
     * Stops the loop and waits for a pass that is already running. Idempotent, so calling it both
     * before the lifecycle hooks and from the exit hook is safe.
     */
    override fun stop() = stopLoop(setupAttached = null)

    /** Stops periodic passes during setup, allowing a pass for its requesting Primary. */
    fun stopForSetup(isAttached: () -> Boolean) = stopLoop(setupAttached = isAttached)

    private fun stopLoop(setupAttached: (() -> Boolean)?) {
        val running = synchronized(guard) {
            stopped = true
            this.setupAttached = setupAttached
            val current = job
            job = null
            current
        }
        running?.cancel()
        // A pass that started before the cancel holds the lock; acquiring it waits for that pass.
        passLock.withLock { }
    }

    private fun runPassLocked(forSetup: Boolean = false): DevicePolicy? {
        val (desired, isAttached) = synchronized(guard) {
            if (forSetup && setupAttached == null) return null
            if (stopped && !forSetup) return null
            policy to setupAttached
        }
        if (desired == null || isAttached?.invoke() == false || !installed()) return null
        for (ensurer in ensurers) {
            if (isAttached?.invoke() == false) return null
            ensurer.apply(desired)
        }
        return desired.takeIf { isAttached?.invoke() != false }
    }

    private fun readSnapshotLocked(): PermissionSnapshot = readSnapshot()

    companion object {
        private const val TAG = "tekit-daemon-ensure"
        private const val POLL_MS = 10_000L

        /**
         * The main-user engine: it runs the main ensure kinds (with the Assistant) and writes only
         * while the supplied installation gate reports the main Companion package as installed.
         */
        fun forMainScope(policyScope: PolicyScope, installed: () -> Boolean): EnsureEngine =
            EnsureEngine(
                ensurers = mainEnsureKinds().map { kind -> ensurer(kind, policyScope) },
                readSnapshot = {
                    readPermissionSnapshot(
                        companionPresent = policyScope.companionPresent(),
                        readSecure = policyScope.settings::secure,
                    )
                },
                installed = installed,
            )

        private fun ensurer(kind: EnsureKind, scope: PolicyScope): Ensurer = when (kind) {
            EnsureKind.ACCESSIBILITY -> AccessibilityEnsurer(scope.settings)
            EnsureKind.ASSISTANT -> AssistantEnsurer(scope.settings)
            EnsureKind.USB_DEBUGGING ->
                UsbDebuggingEnsurer(scope.helperPolicy, scope.settings)
            EnsureKind.BLUETOOTH -> BluetoothEnsurer(scope.helperPolicy)
            EnsureKind.DOCUMENTS_UI -> DocumentsUiEnsurer(scope)
            EnsureKind.PERSISTENT_APPS -> PersistentAppsEnsurer(scope.settings)
            EnsureKind.AUTO_ACTIVATION -> AutoActivationEnsurer(scope.settings)
        }
    }
}
