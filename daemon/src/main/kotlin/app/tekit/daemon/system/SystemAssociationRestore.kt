package app.tekit.daemon.system

/** Sequences resource releases shared by dehydrate and teardown. */
internal class SystemAssociationRestore(
    private val accessibility: AccessibilitySettings,
    private val assistant: AssistantSettings,
    private val persistentApps: PersistentApps,
    private val vpnSettings: VpnSettings,
) {
    fun restore(
        persistentScope: Collection<String>,
        packages: Packages?,
        restoreVpn: () -> Unit,
        attempt: (step: String, description: String, action: () -> Unit) -> Unit,
    ) {
        attempt("accessibility", "remove tekit's accessibility service", accessibility::release)
        restoreVpn()
        attempt("vpn_icon", "remove the VPN icon from the blacklist") {
            vpnSettings.restoreIcon()
        }
        attempt("assistant", "clear tekit's assistant", assistant::release)
        attempt("documents_ui", "restore ${DocumentsUiSettings.PACKAGE}") {
            DocumentsUiSettings.release(packages)
        }
        attempt("persistent_apps", "remove tekit's persistent-app entries") {
            persistentApps.release(persistentScope, packages)
        }
    }
}
