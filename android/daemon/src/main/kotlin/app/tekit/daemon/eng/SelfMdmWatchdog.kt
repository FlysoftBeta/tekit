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

    fun start(app: MdmApp) {
        if (!started.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) { watch(app) }
    }

    private suspend fun watch(app: MdmApp) {
        val poll = MdmPollState()
        var failing = false
        while (true) {
            val interval = if (window.state.value.active) WINDOW_INTERVAL_MS else IDLE_INTERVAL_MS
            try {
                val current = mdm.mtime()
                if (poll.changed(current)) {
                    Log.i(engLogTag, "MDM databases changed; restoring ${app.packageName}")
                    mdm.upsert(app)
                    poll.restored(mdm.mtime())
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
 * Baselines of both MDM databases between polls. The first observation only records a baseline;
 * after a restore the statistics from the write must become the new baseline, otherwise the
 * watchdog would react to its own write.
 */
internal class MdmPollState {
    private var baseline: Map<String, MdmFileStat>? = null

    /** Records [current] and returns true when it differs from the previous observation. */
    fun changed(current: Map<String, MdmFileStat>): Boolean {
        val previous = baseline
        baseline = current
        return previous != null && previous != current
    }

    fun restored(current: Map<String, MdmFileStat>) {
        baseline = current
    }
}
