package app.tekit.vpn

import java.util.concurrent.atomic.AtomicLong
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
 * The single owner of the local-admin window. The App calls [activate] before opening the OEM admin
 * login; the window stays open for at most [WINDOW_MS]. The rewriter reports the verify-code answer
 * through the callback passed to [app.tekit.rewriter.rules.Rules.create], which calls
 * [onCheckServed], and the VPN service closes the window when it stops. The service reads [active]
 * per request into [app.tekit.rewriter.RewriterPolicy.localAdmin].
 */
object LocalAdminController {
    const val WINDOW_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private var timeout: Job? = null
    private var generation = 0L
    private val window = LocalAdminWindow()
    private val mutableActive = MutableStateFlow(false)

    /** True while the App/VPN five-minute guard is open. */
    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    /** Turns the window on and restarts it from now. */
    fun activate() {
        synchronized(lock) {
            timeout?.cancel()
            window.activate()
            mutableActive.value = window.active
            val token = ++generation
            val remaining = window.remainingMillis
            timeout = scope.launch {
                delay(remaining)
                expire(token)
            }
        }
    }

    /** Turns the window off; called when the verify code is served and when the VPN stops. */
    fun onCheckServed() {
        synchronized(lock) {
            generation++
            timeout?.cancel()
            timeout = null
            close()
        }
    }

    /** The timer for [token] fires; a later activation or close makes it stale. */
    private fun expire(token: Long) {
        synchronized(lock) {
            if (token != generation) return
            timeout = null
            close()
        }
    }

    private fun close() {
        window.clear()
        mutableActive.value = window.active
    }
}

/**
 * The local-admin deadline. Time is injectable so the window can be tested without waiting for the
 * five-minute timer.
 */
internal class LocalAdminWindow(
    private val windowMillis: Long = LocalAdminController.WINDOW_MS,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val deadline = AtomicLong(0)

    /** Sets the deadline to now plus the window. */
    fun activate() {
        deadline.set(nanoTime() + windowMillis * NANOS_PER_MILLI)
    }

    /** Clears the deadline; the window is closed even when it had not expired yet. */
    fun clear() {
        deadline.set(0)
    }

    val active: Boolean
        get() {
            val until = deadline.get()
            return until != 0L && nanoTime() < until
        }

    /** Milliseconds left in the window, rounded up; zero when it is closed or expired. */
    val remainingMillis: Long
        get() {
            val until = deadline.get()
            if (until == 0L) return 0
            val left = until - nanoTime()
            if (left <= 0) return 0
            return (left + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI
        }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
