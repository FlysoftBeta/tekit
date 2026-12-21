package app.tekit.vpn

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface CompanionTunRead<out Lease> {
    data object Absent : CompanionTunRead<Nothing>
    data class Present<Lease>(val lease: Lease) : CompanionTunRead<Lease>
    data object Unavailable : CompanionTunRead<Nothing>
}

/** The observer abandons a read at its deadline. A synchronous call holds its slot until it returns. */
internal class CompanionTunReader(private val timeoutMs: Long = 2_000L) {
    // A blocking call holds its slot even if the VPN service or the observer stops.
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = mutableSetOf<Long>()

    suspend fun <Lease : Any> read(
        sessionId: Long,
        take: () -> Lease?,
        close: (Lease) -> Unit,
        onError: (Exception) -> Unit,
    ): CompanionTunRead<Lease> {
        // Keep ownership here until the lease leaves the timeout block successfully.
        val pending = AtomicReference<Lease?>()
        fun closePending() {
            pending.getAndSet(null)?.let(close)
        }
        try {
            val sample = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<CompanionTunRead<Lease>> { caller ->
                    val admitted = synchronized(inFlight) {
                        inFlight.size < MAX_READS && inFlight.add(sessionId)
                    }
                    if (!admitted) {
                        caller.resume(CompanionTunRead.Unavailable) { _, _, _ -> }
                        return@suspendCancellableCoroutine
                    }
                    io.launch {
                        val result = try {
                            if (!caller.isActive) return@launch
                            val lease = take()
                            if (lease == null) CompanionTunRead.Absent else {
                                pending.set(lease)
                                CompanionTunRead.Present(lease)
                            }
                        } catch (error: Exception) {
                            onError(error)
                            CompanionTunRead.Unavailable
                        } finally {
                            synchronized(inFlight) { inFlight.remove(sessionId) }
                        }
                        caller.resume(result) { _, _, _ -> closePending() }
                    }
                }
            } ?: return CompanionTunRead.Unavailable
            pending.set(null)
            return sample
        } finally {
            closePending()
        }
    }

    companion object {
        private const val MAX_READS = 2

        /** Shared by service instances so a restart keeps the limits for any outstanding reads. */
        val process = CompanionTunReader()
    }
}

/** Discards the previous session's mount and polls only while a peer is connected. */
internal suspend fun watchCompanionTun(
    sessionIds: Flow<Long?>,
    onSessionChanged: suspend () -> Unit,
    sampleAndApply: suspend (Long) -> Unit,
    pollMs: Long = 2_000L,
) {
    sessionIds.distinctUntilChanged().collectLatest { sessionId ->
        onSessionChanged()
        if (sessionId == null) return@collectLatest
        while (currentCoroutineContext().isActive) {
            sampleAndApply(sessionId)
            delay(pollMs)
        }
    }
}
