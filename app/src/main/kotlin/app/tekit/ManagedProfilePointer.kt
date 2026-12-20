package app.tekit

import android.content.Context
import android.provider.Settings
import app.tekit.protocol.Endpoints

internal object ManagedProfilePointer {
    val uri get() = Settings.Global.getUriFor(Endpoints.MANAGED_PROFILE_USER_KEY)

    fun read(context: Context): Int? = try {
        Endpoints.parseManagedProfileUserId(
            Settings.Global.getString(context.contentResolver, Endpoints.MANAGED_PROFILE_USER_KEY),
        )
    } catch (_: RuntimeException) {
        null
    }
}
