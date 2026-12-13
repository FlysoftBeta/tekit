package app.tekit

import app.tekit.vpn.VpnState

/**
 * The user's intent about the VPN, independent of the service state.
 *
 * The startup watch starts the VPN only while the intent is on. [observe] turns it off when the
 * service stops without a stop request: the system or another VPN app revoked it, and silently
 * reconnecting would undo that. A user stop goes through [requestStop] first, so its own transition
 * is not mistaken for a revocation. All transitions are serialized; the watch reads [wantsVpn] from
 * its own thread.
 */
internal class VpnLatch(initialWanted: Boolean = true) {
    private val lock = Any()
    private var wanted = initialWanted
    private var stopRequested = false

    /** Whether the user wants the VPN up; the startup watch consults this every tick. */
    val wantsVpn: Boolean
        get() = synchronized(lock) { wanted }

    /** Adopts the persisted intent; only the runtime's load path calls this. */
    fun adopt(persistedWanted: Boolean) {
        synchronized(lock) {
            wanted = persistedWanted
            stopRequested = false
        }
    }

    /**
     * Records a user start; returns true when the intent changed from "stopped".
     *
     * A stop that was already sent keeps its marker until the service reports [VpnState.Stopped]:
     * the user may press start before the stop intent is handled, and that stale transition must
     * not look like a revocation.
     */
    fun requestStart(): Boolean = synchronized(lock) {
        val changed = !wanted
        wanted = true
        changed
    }

    /** Records a user stop; returns true when the intent changed from "wanted". */
    fun requestStop(): Boolean = synchronized(lock) {
        val changed = wanted
        wanted = false
        stopRequested = true
        changed
    }

    /**
     * Applies one service state transition and returns true when a revocation cleared the intent.
     *
     * Only a transition out of a live state into [VpnState.Stopped] is a revocation; the initial
     * [VpnState.Stopped] of a fresh process is not. A stop this latch requested only consumes its
     * marker, so the intent stays off without a second notification.
     */
    fun observe(previous: VpnState, state: VpnState): Boolean = synchronized(lock) {
        if (state is VpnState.Running) {
            // A successful start supersedes any stop that was sent before it.
            stopRequested = false
            return false
        }
        if (state !is VpnState.Stopped) return false
        if (!previous.wasLive()) return false
        if (stopRequested) {
            stopRequested = false
            return false
        }
        if (!wanted) return false
        wanted = false
        true
    }

    private fun VpnState.wasLive(): Boolean =
        this is VpnState.Starting || this is VpnState.Running || this is VpnState.Failed
}
