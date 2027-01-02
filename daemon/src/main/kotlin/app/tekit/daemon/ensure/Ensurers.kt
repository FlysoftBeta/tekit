package app.tekit.daemon.ensure

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.bridge.SprdStartupSettings
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.system.ListCodec
import app.tekit.daemon.system.SettingsStore
import app.tekit.daemon.system.UsbDebugging
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * The device keys and fixed component names the ensurers own.
 *
 * The OEM packages are addressed by name because the daemon may only reach the package service the
 * App supplies, so the ensurers keep no resolver of their own.
 */
internal object EnsureTargets {
    const val ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
    const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
    const val ASSISTANT = "assistant"
    const val ICON_BLACKLIST = "icon_blacklist"
    const val DOCUMENTS_UI_PACKAGE = "com.android.documentsui"

    /**
     * The assistant is the dock: long-pressing Home opens `DockActivity` over the app in
     * front. The constant moves together with the App manifest.
     */
    const val ASSISTANT_COMPONENT = Endpoints.APP_PACKAGE + "/app.tekit.DockActivity"
}

/**
 * Keeps the App's accessibility service enabled. Android drops the component from the list on a
 * force-stop, so the pass re-adds it and forces the feature flag on, even if only the flag was
 * reset. Stale Tekit accessibility names leave the list here; other components are preserved.
 */
internal class AccessibilityEnsurer(private val settings: SettingsStore) : GuardedEnsurer() {
    override val id = "accessibility"

    override fun ensure(policy: DevicePolicy) {
        val services = settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES)
        if (Endpoints.ACCESSIBILITY_COMPONENT !in ListCodec.values(services, ':')) {
            settings.addAccessibilityComponent(Endpoints.ACCESSIBILITY_COMPONENT)
        }
        Endpoints.RETIRED_ACCESSIBILITY_COMPONENTS.forEach { component ->
            settings.removeAccessibilityComponent(component)
        }
        if (settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED) != "1") {
            settings.putSecure(EnsureTargets.ACCESSIBILITY_ENABLED, "1")
        }
    }
}

/** Keeps `Settings.Secure.assistant` on the App's component. */
internal class AssistantEnsurer(private val settings: SettingsStore) : GuardedEnsurer() {
    override val id = "assistant"

    override fun ensure(policy: DevicePolicy) {
        if (settings.secure(EnsureTargets.ASSISTANT) != EnsureTargets.ASSISTANT_COMPONENT) {
            settings.putSecure(EnsureTargets.ASSISTANT, EnsureTargets.ASSISTANT_COMPONENT)
        }
    }
}

internal class UsbDebuggingEnsurer(private val usbDebugging: UsbDebugging) : GuardedEnsurer() {
    override val id = "usb-debugging"

    override fun ensure(policy: DevicePolicy) = usbDebugging.reconcile(policy.usbDebugging)
}

/** Keeps the OEM MDM from disallowing Bluetooth through its helper-policy row. */
internal class BluetoothEnsurer(private val helperPolicy: HelperPolicyStore) : GuardedEnsurer() {
    override val id = "bluetooth"

    override fun ensure(policy: DevicePolicy) {
        if (policy.allowBluetooth) {
            helperPolicy.ensureBluetooth()
        } else {
            helperPolicy.remove(HelperPolicyStore.BLUETOOTH_DEVICE)
        }
    }
}

/** Keeps the system file manager enabled while [DevicePolicy.allowDocumentsUi] is on. */
internal class DocumentsUiEnsurer(private val runtime: DaemonRuntime) : GuardedEnsurer() {
    override val id = "documents-ui"

    override fun ensure(policy: DevicePolicy) {
        val packages = runtime.packages ?: return
        val wanted = if (policy.allowDocumentsUi) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        try {
            packages.setApplicationEnabledSettingIfNeeded(EnsureTargets.DOCUMENTS_UI_PACKAGE, wanted)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
            Log.i(TAG, "${EnsureTargets.DOCUMENTS_UI_PACKAGE} is not installed")
        } catch (failure: IllegalArgumentException) {
            Log.i(TAG, "${EnsureTargets.DOCUMENTS_UI_PACKAGE} is not installed: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-ensure"
    }
}

/**
 * Keeps Main, engineering mode, and [DevicePolicy.alwaysRunApps] in the OEM persistent-app list.
 * A package being replaced is excluded until its install session settles. Only entries this
 * instance added are removed when they leave the policy.
 */
internal class PersistentAppsEnsurer(private val settings: SettingsStore) : GuardedEnsurer() {
    override val id = "persistent-apps"

    private var added: Set<String> = emptySet()

    override fun ensure(policy: DevicePolicy) {
        settings.reconcilePersistentApps { current, updating ->
            val plan = PersistentAppsPlan.compute(current, persistentApps(policy), added, updating)
            if (plan.stale.isNotEmpty()) {
                settings.forgetPersistentApps(plan.stale)
                added = added - plan.stale.toSet()
            }
            if (plan.missing.isNotEmpty() && settings.mergePersistentApps(plan.missing) != null) {
                added = added + plan.missing
            }
        }
    }
}

/** Repairs Main's SPRD startup rules when the vendor power service is accessible. */
internal class SprdStartupEnsurer : GuardedEnsurer() {
    override val id = "sprd-startup"

    override fun ensure(policy: DevicePolicy) {
        if (!SprdStartupSettings.supported) return
        val settings = SprdStartupSettings.connect() ?: return
        val rejected = settings.allowlistMissing(Endpoints.APP_PACKAGE)
        check(rejected.isEmpty()) { "SPRD rejected allowlist requests: ${rejected.joinToString()}" }
    }
}

/** The packages tekit keeps in the persistent-app list for [policy]. */
internal fun persistentApps(policy: DevicePolicy): List<String> =
    (policy.alwaysRunApps.map(String::trim).filter(String::isNotEmpty) +
        Endpoints.APP_PACKAGE + Endpoints.ENGINEER_MODE_PACKAGE).distinct()

/**
 * The pure diff between the persistent-app list, the desired packages and the entries this engine
 * added. [missing] are the desired packages the list does not have yet; [stale] are the entries this
 * engine added that the policy no longer wants.
 */
internal data class PersistentAppsPlan(
    val missing: List<String>,
    val stale: List<String>,
) {
    companion object {
        fun compute(
            current: String?,
            desired: Collection<String>,
            added: Set<String>,
            updating: Set<String> = emptySet(),
        ): PersistentAppsPlan {
            val wanted = desired.map(String::trim).filter(String::isNotEmpty).distinct()
            val present = ListCodec.values(current, ',')
            return PersistentAppsPlan(
                missing = wanted.filter { it !in present && it !in updating },
                stale = added.map(String::trim)
                    .filter(String::isNotEmpty)
                    .filter { it !in wanted }
                    .distinct(),
            )
        }
    }
}
