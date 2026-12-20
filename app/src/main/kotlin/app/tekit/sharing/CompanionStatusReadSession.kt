package app.tekit.sharing

import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

internal class CompanionStatusReadSession : AutoCloseable {
    private var reader: Pair<String, () -> LongArray?>? = null
    private var observation: Pair<String, AutoCloseable>? = null
    private val invalidations = Channel<Unit>(Channel.CONFLATED)

    fun refresh(view: () -> CompanionStatusView): CompanionStatusView {
        var result: CompanionStatusView? = null
        try {
            return view().also { result = it }
        } finally {
            if (result !is CompanionStatusView.Ready) reader = null
        }
    }

    fun read(uri: String, query: () -> PrimaryStatusSnapshot?): SharedPrimaryPreferences? {
        val connected = reader?.takeIf { it.first == uri }?.second
        if (connected != null) {
            val values = connected() ?: return null
            return if (values.size == 2) decodeStatusValues(values[0], values[1]) else null
        }

        val snapshot = query() ?: return null
        reader = uri to snapshot.readPreferences
        return snapshot.preferences
    }

    /** Updates the foreground observer on the UI thread after each refresh. */
    fun updateObservation(register: (String, () -> Unit) -> AutoCloseable?) {
        val uri = reader?.first
        if (uri == observation?.first) return
        observation?.second?.close()
        observation = uri?.let { observedUri ->
            register(observedUri) { invalidations.trySend(Unit) }?.let { observedUri to it }
        }
    }

    suspend fun awaitRefresh(fallbackMs: Long) {
        withTimeoutOrNull(fallbackMs) { invalidations.receive() }
    }

    override fun close() {
        invalidations.cancel()
        observation?.second?.close()
        observation = null
    }
}

internal data class PrimaryStatusSnapshot(
    val preferences: SharedPrimaryPreferences?,
    val readPreferences: () -> LongArray?,
)
