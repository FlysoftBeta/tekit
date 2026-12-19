package app.tekit.companion.activation

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Remembers that the daemon was activated, or deliberately stopped, in the current period. A period
 * ends with a system boot or a package replacement, so a self update and a boot install start a new
 * one. [ActivationController] makes its single automatic attempt only in a period without a mark.
 *
 * The mark lives in device-protected storage, apart from `app-state.json`: it is not user state.
 */
internal object ActivationAttempts {
    private const val TAG = "ActivationAttempts"
    private const val PREFERENCES = "activation"
    private const val KEY_PERIOD = "attemptedPeriod"

    fun attempted(context: Context): Boolean =
        preferences(context).getString(KEY_PERIOD, null) == currentPeriod(context)

    /** Written synchronously, so a process that dies during the activation does not repeat it. */
    fun mark(context: Context) {
        if (!preferences(context).edit().putString(KEY_PERIOD, currentPeriod(context)).commit()) {
            Log.e(TAG, "could not store the activation mark")
        }
    }

    private fun currentPeriod(context: Context): String {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        val installedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        return "$boot:$installedAt"
    }

    private fun preferences(context: Context) =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
