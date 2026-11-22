package app.tekit.daemon.eng

import app.tekit.protocol.SystemUpdateWindowState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The single owner of the temporary system-update window. The window lasts a fixed five minutes;
 * enabling it again restarts those five minutes, disabling it ends it immediately.
 */
internal class SystemUpdateWindow(
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutableState = MutableStateFlow(SystemUpdateWindowState(active = false, expiresAt = null))
    val state: StateFlow<SystemUpdateWindowState> = mutableState.asStateFlow()

    private var expiry: Job? = null

    @Synchronized
    fun set(enabled: Boolean): SystemUpdateWindowState {
        expiry?.cancel()
        expiry = null
        if (!enabled) {
            mutableState.value = SystemUpdateWindowState(active = false, expiresAt = null)
            return mutableState.value
        }
        val expiresAt = clock() + DURATION_MS
        mutableState.value = SystemUpdateWindowState(active = true, expiresAt = expiresAt)
        expiry = scope.launch {
            delay(DURATION_MS)
            expire(expiresAt)
        }
        return mutableState.value
    }

    fun current(): SystemUpdateWindowState = mutableState.value

    @Synchronized
    private fun expire(expiresAt: Long) {
        if (mutableState.value.expiresAt != expiresAt) return
        mutableState.value = SystemUpdateWindowState(active = false, expiresAt = null)
        expiry = null
    }

    private companion object {
        const val DURATION_MS = 5 * 60 * 1000L
    }
}
