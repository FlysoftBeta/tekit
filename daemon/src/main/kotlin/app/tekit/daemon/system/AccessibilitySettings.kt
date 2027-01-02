package app.tekit.daemon.system

import app.tekit.protocol.Endpoints

/** Maintains Tekit's accessibility component and the system service flag. */
internal class AccessibilitySettings(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Unit,
) {
    constructor(settings: SettingsStore) : this(settings::secure, settings::putSecure)

    fun services(): String? = read(SERVICES)

    fun enabledFlag(): String? = read(ENABLED)

    fun reconcile() {
        val current = services()
        val retained = ListCodec.remove(current, Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS, ':')
        val updated = ListCodec.add(retained ?: current, Endpoints.ACCESSIBILITY_COMPONENT, ':') ?: retained
        if (updated != null) write(SERVICES, updated)
        if (enabledFlag() != "1") write(ENABLED, "1")
    }

    fun release() {
        val current = services()
        val tekitServices = Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS + Endpoints.ACCESSIBILITY_COMPONENT
        val released = ListCodec.remove(current, tekitServices, ':')
        if (released != null) write(SERVICES, released)
        if (ListCodec.values(released ?: current, ':').isEmpty() && enabledFlag() != "0") {
            write(ENABLED, "0")
        }
    }

    private companion object {
        const val SERVICES = "enabled_accessibility_services"
        const val ENABLED = "accessibility_enabled"
    }
}
