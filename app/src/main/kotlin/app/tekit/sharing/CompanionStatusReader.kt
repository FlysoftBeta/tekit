package app.tekit.sharing

import android.os.DeadObjectException
import app.tekit.state.SharedPrimaryPreferences

/** Retains the Binder for one grant and serializes refreshes of that connection. */
internal class CompanionStatusReader {
    private class Connection(val uri: String, val readPreferences: () -> LongArray?)

    private var connection: Connection? = null
    val uri: String? get() = connection?.uri

    @Synchronized
    fun refresh(view: () -> CompanionStatusView): CompanionStatusView {
        var result: CompanionStatusView = CompanionStatusView.Unavailable
        try {
            result = companionStatusOperation(CompanionStatusView.Unavailable, view)
            return result
        } finally {
            if (result !is CompanionStatusView.Ready) connection = null
        }
    }

    /** Reads the authenticated URI during a refresh. */
    fun read(uri: String, query: () -> PrimaryStatusSnapshot?): SharedPrimaryPreferences? {
        val connected = connection?.takeIf { it.uri == uri }
        if (connected != null) {
            try {
                return connected.readPreferences()?.let(::decodeStatusValues)
            } catch (_: DeadObjectException) {
                // Primary's process can restart between requests on the same persisted grant.
                connection = null
            }
        }

        val snapshot = query() ?: return null
        val preferences = snapshot.preferences ?: return null
        connection = Connection(uri, snapshot.readPreferences)
        return preferences
    }
}

internal data class PrimaryStatusSnapshot(
    val preferences: SharedPrimaryPreferences?,
    val readPreferences: () -> LongArray?,
)
