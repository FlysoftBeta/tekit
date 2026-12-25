package app.tekit.adb

import android.util.Log
import app.tekit.protocol.Endpoints

/**
 * Keeps tekit in `Settings.Global.install_whitelist` (`;a;b;` form) through the settings provider
 * as `com.android.shell`. Existing entries are preserved and a repeated call is a no-op.
 */
internal object InstallWhitelist {
    private const val TAG = "tekit-adb"

    fun ensure() {
        val current = ShellSettings.getGlobal(Endpoints.INSTALL_WHITELIST_KEY)
        val entries = current.orEmpty().split(';').map(String::trim).filter(String::isNotEmpty)
        if (Endpoints.APP_PACKAGE in entries) {
            Log.i(TAG, "${Endpoints.INSTALL_WHITELIST_KEY} already lists ${Endpoints.APP_PACKAGE}")
            return
        }
        val merged = (entries + Endpoints.APP_PACKAGE)
            .joinToString(";", prefix = ";", postfix = ";")
        ShellSettings.putGlobal(Endpoints.INSTALL_WHITELIST_KEY, merged)
        Log.i(TAG, "wrote ${Endpoints.INSTALL_WHITELIST_KEY}=$merged")
    }
}
