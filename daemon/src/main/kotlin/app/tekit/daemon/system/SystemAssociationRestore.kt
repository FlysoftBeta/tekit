package app.tekit.daemon.system

import android.content.ComponentName
import android.content.pm.PackageManager
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.lifecyclePackages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * Restores the system associations tekit's ensure pass owns. Each operation only clears a value
 * that is still tekit's or restores a component the device no longer marks as default. Permission
 * and AppOps state is deliberately outside this class.
 */
internal class SystemAssociationRestore(
    private val settings: SettingsStore,
    private val packages: Packages?,
) {
    /** Restores the associations shared by dehydrate and teardown in lifecycle order. */
    fun restore(
        managedApps: Collection<String>,
        alwaysRunApps: () -> Collection<String>,
        providers: ProviderClient,
        restoreVpn: () -> Unit,
        attempt: (step: String, description: String, action: () -> Unit) -> Unit,
    ) {
        attempt("accessibility", "remove tekit's accessibility service", ::removeAccessibility)
        restoreVpn()
        attempt("vpn_icon", "remove the VPN icon from the blacklist") {
            settings.removeIconBlacklist(EnsureTargets.VPN_ICON)
        }
        attempt("assistant", "clear tekit's assistant", ::clearAssistant)
        attempt("documents_ui", "restore ${EnsureTargets.DOCUMENTS_UI_PACKAGE}", ::restoreDocumentsUi)
        val persistentApps = lifecyclePackages(
            listOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE) + managedApps + alwaysRunApps(),
        )
        attempt("persistent_apps", "remove tekit's persistent-app entries") {
            settings.forgetPersistentApps(persistentApps)
            // Hiding or uninstalling Main must be able to stop its current process.
            if (packages != null && providers.isPersistent(Endpoints.APP_PACKAGE)) {
                settings.confirmPersistentAppUnlisted(Endpoints.APP_PACKAGE, allowReload = true)
                providers.ensureOrdinaryProcess(Endpoints.APP_PACKAGE, packages)
            }
        }
    }

    private fun removeAccessibility() {
        (listOf(Endpoints.ACCESSIBILITY_COMPONENT) + Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS).forEach { component ->
            settings.removeAccessibilityComponent(component)
        }
        val services = settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES)
        if (ListCodec.values(services, ':').isEmpty() &&
            settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED) != "0"
        ) {
            settings.putSecure(EnsureTargets.ACCESSIBILITY_ENABLED, "0")
        }
    }

    /** Clears always-on VPN only while tekit is still the always-on package. */
    fun clearAlwaysOnVpn() {
        if (settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) != Endpoints.APP_PACKAGE) {
            return
        }
        // Lockdown first: if the package write fails, a retry still sees tekit as the VPN app.
        settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN, null)
        settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_APP, null)
    }

    /** Restores the system VPN consent dialog; an absent dialog package is already restored. */
    fun restoreVpnConfirmDialog() {
        val manager = packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        try {
            manager.setComponentEnabledSettingIfNeeded(
                EnsureTargets.VPN_CONFIRM_DIALOG,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            )
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                throw failure
            }
        } catch (failure: IllegalArgumentException) {
            // The dialog package is not installed; there is no component state to restore.
        }
    }

    private fun clearAssistant() {
        if (isTekitAssistant(settings.secure(EnsureTargets.ASSISTANT))) {
            settings.putSecure(EnsureTargets.ASSISTANT, null)
        }
    }

    private fun restoreDocumentsUi() {
        val manager = packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        try {
            manager.setApplicationEnabledSettingIfNeeded(
                EnsureTargets.DOCUMENTS_UI_PACKAGE,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            )
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                throw failure
            }
        } catch (failure: IllegalArgumentException) {
            // The package is not installed; there is no enabled state to restore.
        }
    }

    private fun isTekitAssistant(value: String?): Boolean {
        val component = value?.let(ComponentName::unflattenFromString) ?: return false
        return component == ASSISTANT_TARGET
    }

    private companion object {
        val ASSISTANT_TARGET: ComponentName =
            ComponentName.unflattenFromString(EnsureTargets.ASSISTANT_COMPONENT)
                ?: throw IllegalStateException("the ensure assistant component is malformed")
    }
}
