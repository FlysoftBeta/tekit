package app.tekit.sharing

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

internal class CompanionStatusReadSession : AutoCloseable {
    val reader = CompanionStatusReader()
    private var observation: Pair<String, AutoCloseable>? = null
    private val invalidations = Channel<Unit>(Channel.CONFLATED)

    /** Updates the foreground observer on the UI thread after each refresh. */
    fun updateObservation(register: (String, () -> Unit) -> AutoCloseable?) {
        val uri = reader.uri
        if (uri == observation?.first) return
        observation?.second?.close()
        observation = uri?.let { observedUri ->
            register(observedUri) { invalidations.trySend(Unit) }?.let { observedUri to it }
        }
    }

    /** Consumes a pending invalidation. A null result requests another read immediately. */
    fun takeDisplayableView(view: CompanionStatusView): CompanionStatusView? =
        view.takeUnless { invalidations.tryReceive().isSuccess }

    suspend fun awaitRefresh(fallbackMs: Long) {
        withTimeoutOrNull(fallbackMs) { invalidations.receive() }
    }

    override fun close() {
        invalidations.cancel()
        observation?.second?.close()
        observation = null
    }
}
