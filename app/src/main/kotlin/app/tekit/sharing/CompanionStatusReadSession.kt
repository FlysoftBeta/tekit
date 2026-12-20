package app.tekit.sharing

import app.tekit.state.SharedPrimaryPreferences

internal class CompanionStatusReadSession {
    private var reader: Pair<String, () -> LongArray?>? = null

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
}

internal data class PrimaryStatusSnapshot(
    val preferences: SharedPrimaryPreferences?,
    val readPreferences: () -> LongArray?,
)
