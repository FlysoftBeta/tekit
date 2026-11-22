package app.tekit.daemon.eng

import android.util.Log
import app.tekit.protocol.MdmApp
import app.tekit.protocol.RpcException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Restores the record bootstrap wrote for tekit when an MDM application rewrites its database
 * while eng runs. Subscription records are owned by the App and are not restored here.
 */
internal class SelfMdmWatchdog(
    private val scope: CoroutineScope,
    private val mdm: MdmOperations,
    private val window: SystemUpdateWindow,
) {
    private val started = AtomicBoolean(false)

    @Volatile
    private var record: MdmApp? = null

    fun start(app: MdmApp) {
        record = app
        if (!started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) { watch() }
    }

    /** Replaces the record after bootstrap switches from the loopback APK URL to the VPN URL. */
    fun update(app: MdmApp) {
        record = app
    }

    private suspend fun watch() {
        val poll = MdmPollState()
        var failing = false
        while (true) {
            val app = record
            if (app == null) {
                delay(IDLE_INTERVAL_MS)
                continue
            }
            val interval = if (window.state.value.active) WINDOW_INTERVAL_MS else IDLE_INTERVAL_MS
            try {
                val current = mdm.mtime()
                if (poll.changed(current)) {
                    Log.i(engLogTag, "MDM databases changed; restoring ${app.packageName}")
                    mdm.upsert(app)
                    poll.restored(mdm.mtime())
                } else {
                    poll.restored(current)
                }
                failing = false
            } catch (failure: RpcException) {
                if (!failing) {
                    failing = true
                    Log.w(engLogTag, "MDM watchdog poll failed: ${failure.code}: ${failure.message}")
                }
            }
            delay(interval)
        }
    }

    private companion object {
        const val IDLE_INTERVAL_MS = 1_000L
        const val WINDOW_INTERVAL_MS = 1L
    }
}

/**
 * Baselines of both MDM databases between polls. [changed] only compares; the baseline moves
 * forward after the observation is accepted or after a successful restore. A failed restore
 * therefore stays pending and is retried on the next poll.
 */
internal class MdmPollState {
    private var baseline: Map<String, MdmFileStat>? = null

    /** True when [current] differs from the last accepted observation. */
    fun changed(current: Map<String, MdmFileStat>): Boolean {
        val previous = baseline
        return previous != null && previous != current
    }

    fun restored(current: Map<String, MdmFileStat>) {
        baseline = current
    }
}
