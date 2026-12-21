package app.tekit.permissions

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** Opens the supported manual recovery surface in the caller's Android user. */
internal enum class AndroidPermissionSettings(private val action: String) {
    VPN(Settings.ACTION_VPN_SETTINGS),
    ACCESSIBILITY(Settings.ACTION_ACCESSIBILITY_SETTINGS),
    OVERLAY(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);

    fun open(context: Context) {
        val intent = Intent(action)
        if (this == OVERLAY) intent.data = Uri.fromParts("package", context.packageName, null)
        context.startActivity(intent)
    }
}
