package app.tekit.companion.activation

import android.content.Context
import android.provider.Settings
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe

/**
 * Reads the boot in which the daemon was deliberately stopped and compares it with the current
 * boot count.
 *
 * A deliberate stop marks the boot count in `Settings.Global`; automatic activation stays off while
 * the marker names the current boot. A missing or malformed marker means the boot is not
 * suppressed. A failed read is reported and also leaves the boot unsuppressed, so it never
 * fabricates a stop.
 */
internal object CompanionSuppression {
    fun suppressedForBoot(context: Context): Boolean {
        val bootCount = readBootCount(context) ?: return false
        val marker = try {
            Settings.Global.getString(
                context.contentResolver,
                Endpoints.AUTO_ACTIVATION_SUPPRESSION_KEY,
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the suppression marker: ${failure.describe()}", failure)
            return false
        }
        return isSuppressedForBoot(bootCount, marker)
    }

    /**
     * Whether [suppressedBoot] names [bootCount]. A missing boot count or a missing, malformed, or
     * different marker does not suppress.
     */
    fun isSuppressedForBoot(bootCount: Int?, suppressedBoot: String?): Boolean {
        if (bootCount == null) return false
        val suppressed = suppressedBoot?.toIntOrNull() ?: return false
        return suppressed == bootCount
    }

    private fun readBootCount(context: Context): Int? =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
        } catch (failure: Settings.SettingNotFoundException) {
            Log.w(
                TAG,
                "the boot count is unavailable; not treating the boot as suppressed: " +
                    failure.describe(),
                failure,
            )
            null
        } catch (failure: RuntimeException) {
            Log.w(
                TAG,
                "could not read the boot count; not treating the boot as suppressed: " +
                    failure.describe(),
                failure,
            )
            null
        }

    private const val TAG = "CompanionSuppression"
}
