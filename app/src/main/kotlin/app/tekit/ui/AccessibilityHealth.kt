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

    val accessibilityEnabled = when (readAccessibilitySetting(context, Settings.Secure.ACCESSIBILITY_ENABLED)) {
        "1" -> true
        "0" -> false
        else -> null
    }
    val enabledServices = if (accessibilityEnabled == false) null else readAccessibilitySetting(
        context,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        missingValue = "",
    )
    val component = ComponentName(context, EngineerModeActivationService::class.java)
    return accessibilityHealth(
        connected = EngineerModeActivationService.isConnected(),
        accessibilityEnabled = accessibilityEnabled,
        enabledServices = enabledServices,
        fullComponent = component.flattenToString(),
        shortComponent = component.flattenToShortString(),
    )
}

private fun readAccessibilitySetting(context: Context, name: String, missingValue: String? = null): String? = try {
    Settings.Secure.getString(context.contentResolver, name) ?: missingValue
} catch (failure: RuntimeException) {
    Log.w("AccessibilityHealth", "Could not read $name", failure)
    null
}

internal fun accessibilityHealth(
    connected: Boolean,
    accessibilityEnabled: Boolean?,
    enabledServices: String?,
    fullComponent: String,
    shortComponent: String,
): AccessibilityHealth {
    if (connected) return AccessibilityHealth.CONNECTED
    if (accessibilityEnabled == false) return AccessibilityHealth.DISABLED
    val configured = enabledServices?.split(':')?.any { it == fullComponent || it == shortComponent }
    return when {
        configured == false -> AccessibilityHealth.DISABLED
        accessibilityEnabled == null || configured == null -> AccessibilityHealth.UNAVAILABLE
        else -> AccessibilityHealth.CONFIGURED_UNBOUND
    }
}
