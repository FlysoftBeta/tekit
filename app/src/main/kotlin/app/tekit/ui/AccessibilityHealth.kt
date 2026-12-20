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
    val component = ComponentName(context, EngineerModeActivationService::class.java)
    val enabledServices = try {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    } catch (failure: RuntimeException) {
        Log.w("AccessibilityHealth", "Could not read enabled accessibility services", failure)
        null
    }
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
    val configured = enabledServices.split(':').any { it == fullComponent || it == shortComponent }
    return if (configured) AccessibilityHealth.CONFIGURED_UNBOUND else AccessibilityHealth.DISABLED
}
