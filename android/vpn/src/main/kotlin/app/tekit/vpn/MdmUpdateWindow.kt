package app.tekit.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Process-wide MDM system update window. The App opens it while it allows a system update and the
 * VPN route reads the same state, so the App and the VPN service must run in one process. The
 * window closes itself after five minutes; [clear] closes it earlier.
 */
object MdmUpdateWindow {
    private const val DURATION_MS = 5 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableActive = MutableStateFlow(false)
    private var generation = 0
    private var expiry: Job? = null

    /** True while the window is open; flips to false when it expires or is cleared. */
    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    /** Opens the window until [until] (or five minutes from now); another call restarts it. */
    @Synchronized
    fun activate(until: Long = System.currentTimeMillis() + DURATION_MS) {
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0) {
            clear()
            return
        }
        val current = ++generation
        mutableActive.value = true
        expiry?.cancel()
        expiry = scope.launch {
            delay(remaining)
            synchronized(this@MdmUpdateWindow) {
                if (generation == current) mutableActive.value = false
            }
        }
    }

    /** Closes the window now. */
    @Synchronized
    fun clear() {
        generation++
        expiry?.cancel()
        expiry = null
        mutableActive.value = false
    }
}
