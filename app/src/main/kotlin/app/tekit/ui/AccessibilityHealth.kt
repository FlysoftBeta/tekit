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

    fun readSecureSetting(name: String): String? = try {
        Settings.Secure.getString(context.contentResolver, name).orEmpty()
    } catch (failure: RuntimeException) {
        Log.w("AccessibilityHealth", "Could not read Android secure setting $name", failure)
        null
    }

    val enabledServices = readSecureSetting(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
    val accessibilityEnabled = readSecureSetting(Settings.Secure.ACCESSIBILITY_ENABLED)
    val component = ComponentName(context, EngineerModeActivationService::class.java)
    return accessibilityHealth(
        connected = EngineerModeActivationService.isConnected(),
        enabledServices = enabledServices,
        accessibilityEnabled = accessibilityEnabled,
        fullComponent = component.flattenToString(),
        shortComponent = component.flattenToShortString(),
    )
}

internal fun accessibilityHealth(
    connected: Boolean,
    enabledServices: String?,
    accessibilityEnabled: String?,
    fullComponent: String,
    shortComponent: String,
): AccessibilityHealth {
    if (connected) return AccessibilityHealth.CONNECTED
    if (enabledServices == null) return AccessibilityHealth.UNAVAILABLE
    if (enabledServices.split(':').none { it == fullComponent || it == shortComponent }) {
        return AccessibilityHealth.DISABLED
    }
    return when (accessibilityEnabled) {
        "1" -> AccessibilityHealth.CONFIGURED_UNBOUND
        null -> AccessibilityHealth.UNAVAILABLE
        else -> AccessibilityHealth.DISABLED
    }
}
