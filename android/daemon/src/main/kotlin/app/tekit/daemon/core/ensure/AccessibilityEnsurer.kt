package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/** Keeps the App's accessibility service enabled; Android removes it on force-stop. Gated. */
internal class AccessibilityEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "accessibility"

    private val component = "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.EngineerModeActivationService"

    fun observe(): Boolean = component in services()

    override suspend fun apply(desired: DevicePolicy) {
        if (observe()) return
        system.putSecureString(SETTING_SERVICES, (services() + component).joinToString(":"))
        system.putSecureString(SETTING_ENABLED, "1")
    }

    override suspend fun restore(desired: DevicePolicy) {
        val current = services()
        if (component !in current) return
        val remaining = current - component
        system.putSecureString(SETTING_SERVICES, remaining.joinToString(":"))
        if (remaining.isEmpty()) system.putSecureString(SETTING_ENABLED, "0")
    }

    private fun services(): List<String> = system.secureString(SETTING_SERVICES).orEmpty()
        .split(':')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    private companion object {
        const val SETTING_SERVICES = "enabled_accessibility_services"
        const val SETTING_ENABLED = "accessibility_enabled"
    }
}
