package app.tekit.companion.activation

import android.content.Context
import android.content.pm.PackageManager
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

    /** Treats an unavailable period or unreadable mark as already attempted for activation gating. */
    fun attempted(context: Context): Boolean {
        val period = currentPeriod(context) ?: return true
        return try {
            val mark = preferences(context).getString(KEY_PERIOD, null) ?: return false
            val boot = mark.substringBefore(':', "").toIntOrNull()
            val update = mark.substringAfter(':', "").toLongOrNull()
            if (boot == null || boot < 0 || update == null || update < 0 || mark != "$boot:$update") {
                Log.w(TAG, "invalid activation mark")
                return true
            }
            mark == period
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the activation mark", failure)
            true
        }
    }

    /** Written synchronously, so a process that dies during the activation does not repeat it. */
    fun mark(context: Context): Boolean {
        val period = currentPeriod(context) ?: return false
        return try {
            val stored = preferences(context).edit().putString(KEY_PERIOD, period).commit()
            if (!stored) Log.e(TAG, "could not store the activation mark")
            stored
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not store the activation mark", failure)
            false
        }
    }

    private fun currentPeriod(context: Context): String? = try {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
        val installedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        if (boot < 0 || installedAt < 0) null else "$boot:$installedAt"
    } catch (failure: Settings.SettingNotFoundException) {
        Log.w(TAG, "could not read the boot count", failure)
        null
    } catch (failure: PackageManager.NameNotFoundException) {
        Log.w(TAG, "could not read the installed package", failure)
        null
    } catch (failure: RuntimeException) {
        Log.w(TAG, "could not read the activation period", failure)
        null
    }

    private fun preferences(context: Context) =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
