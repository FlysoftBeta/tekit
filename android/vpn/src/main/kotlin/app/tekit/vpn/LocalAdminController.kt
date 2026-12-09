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
 * The only owner of the transient local-admin mode. While [active], the MITM answers the OEM admin
 * login's send-message and verify-code requests locally; the mode ends when the verify-code request
 * is served or [WINDOW_MS] elapses, whichever comes first.
 */
object LocalAdminController {
    const val WINDOW_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var timeout: Job? = null
    private val mutableActive = MutableStateFlow(false)

    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    /** Turns the mode on and restarts the timeout. */
    fun activate() = synchronized(lock) {
        timeout?.cancel()
        mutableActive.value = true
        timeout = scope.launch {
            delay(WINDOW_MS)
            onCheckServed()
        }
        Unit
    }

    /** Turns the mode off; called when the verify-code request is served, and when the window ends. */
    fun onCheckServed() = synchronized(lock) {
        timeout?.cancel()
        timeout = null
        mutableActive.value = false
    }
}
