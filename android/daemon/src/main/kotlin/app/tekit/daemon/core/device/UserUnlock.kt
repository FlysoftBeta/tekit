package app.tekit.daemon.core.device

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Waits for the direct-boot protected user to be unlocked; every file under `state/` needs it. */
internal object UserUnlock {
    suspend fun await(system: SystemContext, timeout: Duration = DEFAULT_TIMEOUT) {
        if (system.isUserUnlocked()) return
        val unlocked = withTimeoutOrNull(timeout) {
            while (!system.isUserUnlocked()) delay(POLL_MS)
            true
        } ?: false
        if (!unlocked) {
            throw RpcException(ErrorCode.TIMEOUT, "the device was not unlocked within $timeout")
        }
    }

    /** For background work that has nothing to do before the user unlocks, however long that takes. */
    suspend fun awaitIndefinitely(system: SystemContext) {
        while (!system.isUserUnlocked()) delay(POLL_MS)
    }

    fun isUnlocked(system: SystemContext): Boolean = system.isUserUnlocked()

    private val DEFAULT_TIMEOUT = 120.seconds
    private const val POLL_MS = 250L
}
