package app.tekit.ui

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import app.tekit.EngineerModeActivationService
import app.tekit.R

internal enum class AccessibilityHealth(@StringRes val label: Int) {
    DISABLED(R.string.accessibility_health_disabled),
    CONFIGURED_UNBOUND(R.string.accessibility_health_configured_unbound),
    CONNECTED(R.string.accessibility_health_connected),
    UNAVAILABLE(R.string.accessibility_health_unavailable),
}

internal fun readAccessibilityHealth(context: Context): AccessibilityHealth {
    if (EngineerModeActivationService.isConnected()) return AccessibilityHealth.CONNECTED

    val enabledServices = try {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    } catch (failure: RuntimeException) {
        Log.w("AccessibilityHealth", "Could not read the enabled accessibility services", failure)
        null
    }
    val component = ComponentName(context, EngineerModeActivationService::class.java)
    return accessibilityHealth(
        connected = EngineerModeActivationService.isConnected(),
        enabledServices = enabledServices,
        fullComponent = component.flattenToString(),
        shortComponent = component.flattenToShortString(),
    )
}

internal fun accessibilityHealth(
    connected: Boolean,
    enabledServices: String?,
    fullComponent: String,
    shortComponent: String,
): AccessibilityHealth {
    if (connected) return AccessibilityHealth.CONNECTED
    if (enabledServices == null) return AccessibilityHealth.UNAVAILABLE
    return if (enabledServices.split(':').any { it == fullComponent || it == shortComponent }) {
        AccessibilityHealth.CONFIGURED_UNBOUND
    } else {
        AccessibilityHealth.DISABLED
    }
}
