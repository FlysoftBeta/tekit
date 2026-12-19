package app.tekit.companion.activation

import android.content.Context
import android.provider.Settings
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe

/**
 * Reads the managed-profile user id that the uid 1000 bootstrap helper publishes in
 * `Settings.Global`.
 *
 * The marker is the decimal id of a user other than the main user. A missing, malformed, or
 * out-of-range value has no target, and a failed Settings read is reported and yields the same
 * result. The automatic activation never falls back to user 0.
 */
internal object CompanionTarget {
    fun managedUserId(context: Context): Int? {
        val raw = try {
            Settings.Global.getString(context.contentResolver, Endpoints.MANAGED_PROFILE_USER_KEY)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the managed profile marker: ${failure.describe()}", failure)
            return null
        }
        return parseManagedUserId(raw)
    }

    /** Parses the marker; only a user id in the managed-profile range is a target. */
    fun parseManagedUserId(raw: String?): Int? =
        raw?.toIntOrNull()?.takeIf { it in 1..Endpoints.MAX_USER_ID }

    private const val TAG = "CompanionTarget"
}
