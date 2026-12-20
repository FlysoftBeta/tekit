package app.tekit.daemon.ensure

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.system.ListCodec
import app.tekit.daemon.system.SettingsStore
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
    const val ALWAYS_ON_VPN_APP = "always_on_vpn_app"
    const val ASSISTANT = "assistant"
    const val PERSISTENT_APPS = "persistent_app_white_list"
    const val DOCUMENTS_UI_PACKAGE = "com.android.documentsui"

    private const val DOCK_ACTIVITY = ".DockActivity"
    const val ASSISTANT_COMPONENT = Endpoints.APP_PACKAGE + "/" + Endpoints.APP_PACKAGE + DOCK_ACTIVITY
    private const val SHORT_ASSISTANT_COMPONENT = Endpoints.APP_PACKAGE + "/" + DOCK_ACTIVITY

    fun isDockAssistant(value: String?): Boolean =
        value == ASSISTANT_COMPONENT || value == SHORT_ASSISTANT_COMPONENT
}

/**
 * Keeps the App's accessibility service enabled. Android drops the component from the list on a
 * force-stop, so the pass re-adds it and forces the feature flag on, even if only the flag was
 * reset. Other components in the list are preserved.
 */
internal class AccessibilityEnsurer(private val settings: SettingsStore) : GuardedEnsurer() {
    override val id = "accessibility"

    override fun ensure(policy: DevicePolicy) {
        val services = settings.secure(EnsureTargets.ACCESSIBILITY_SERVICES)
        if (Endpoints.ACCESSIBILITY_COMPONENT !in ListCodec.values(services, ':')) {
            settings.addAccessibilityComponent(Endpoints.ACCESSIBILITY_COMPONENT)
        }
        if (settings.secure(EnsureTargets.ACCESSIBILITY_ENABLED) != "1") {
            settings.putSecure(EnsureTargets.ACCESSIBILITY_ENABLED, "1")
        }
    }
}

/** Assigns the Companion's Dock entry when requested and clears its assignment when disabled. */
internal class AssistantEnsurer(
    private val read: () -> String?,
    private val write: (String?) -> Unit,
) : GuardedEnsurer() {
    override val id = "assistant"

    override fun ensure(policy: DevicePolicy) {
        if (EnsureTargets.isDockAssistant(read()) != policy.dockAssistant) {
            write(if (policy.dockAssistant) EnsureTargets.ASSISTANT_COMPONENT else null)
        }
    }

    constructor(settings: SettingsStore) : this(
        read = { settings.secure(EnsureTargets.ASSISTANT) },
        write = { value -> settings.putSecure(EnsureTargets.ASSISTANT, value) },
    )
}

/**
 * Keeps USB debugging at [DevicePolicy.usbDebugging]. The helper-policy row makes the OEM MDM allow
 * USB and ADB; `adb_enabled` is written by the daemon because the OEM apply is asynchronous.
 */
internal class UsbDebuggingEnsurer(
    private val helperPolicy: HelperPolicyStore,
    private val settings: SettingsStore,
) : GuardedEnsurer() {
    override val id = "usb-debugging"

    override fun ensure(policy: DevicePolicy) {
        if (policy.usbDebugging) {
            helperPolicy.ensureUsbAdb()
            settings.setAdbEnabled(true)
        } else {
            helperPolicy.remove(HelperPolicyStore.USB_ADB_DEVICE)
            settings.setAdbEnabled(false)
        }
    }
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
internal class DocumentsUiEnsurer(private val scope: PolicyScope) : GuardedEnsurer() {
    override val id = "documents-ui"

    override fun ensure(policy: DevicePolicy) {
        val packages = scope.packages() ?: return
        val wanted = if (policy.allowDocumentsUi) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        try {
            if (packages.getApplicationEnabledSetting(EnsureTargets.DOCUMENTS_UI_PACKAGE) != wanted) {
                packages.setApplicationEnabledSetting(EnsureTargets.DOCUMENTS_UI_PACKAGE, wanted, 0)
            }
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
 * Keeps [DevicePolicy.alwaysRunApps] and the vendor engineering mode in the OEM persistent-app list
 * and tekit out of it. The engineering mode is the page the activation drives, so it stays resident.
 *
 * The system restarts a persistent process from the APK path it was first started with, so a listed
 * App crashes in a loop once a self update has replaced that APK. The daemon's bridge, the
 * accessibility service and the boot receiver start the App instead.
 *
 * Apart from tekit, only entries this instance added are removed when they leave the policy; an
 * entry the user or the OEM already had is never removed. The set of added entries is memory-only,
 * so a daemon restart simply starts from an empty set and the merge is idempotent. It is guarded by
 * the engine's pass lock.
 */
internal class PersistentAppsEnsurer(private val settings: SettingsStore) : GuardedEnsurer() {
    override val id = "persistent-apps"

    private var added: Set<String> = emptySet()

    override fun ensure(policy: DevicePolicy) {
        val desired = persistentApps(policy)
        val plan = PersistentAppsPlan.compute(
            current = settings.global(EnsureTargets.PERSISTENT_APPS),
            desired = desired,
            added = added,
        )
        if (plan.stale.isNotEmpty()) {
            settings.removePersistentApps(plan.stale)
            added = added - plan.stale.toSet()
        }
        if (plan.missing.isNotEmpty()) {
            if (settings.mergePersistentApps(desired) != null) {
                added = added + plan.missing
            }
        }
    }
}

/** The packages tekit keeps in the persistent-app list for [policy]; never tekit itself. */
internal fun persistentApps(policy: DevicePolicy): List<String> =
    (policy.alwaysRunApps + Endpoints.ENGINEER_MODE_PACKAGE).distinct() - Endpoints.APP_PACKAGE

/**
 * The pure diff between the persistent-app list, the desired packages and the entries this engine
 * added. [missing] are the desired packages the list does not have yet; [stale] are the entries this
 * engine added that the policy no longer wants, and tekit's own entry whoever added it.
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
        ): PersistentAppsPlan {
            val wanted = desired.map(String::trim).filter(String::isNotEmpty).distinct()
            val present = ListCodec.values(current, ',')
            return PersistentAppsPlan(
                missing = wanted.filter { it !in present },
                stale = (added.map(String::trim) + present.filter { it == Endpoints.APP_PACKAGE })
                    .filter(String::isNotEmpty)
                    .filter { it !in wanted }
                    .distinct(),
            )
        }
    }
}
