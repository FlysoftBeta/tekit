package app.tekit.daemon.ensure

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.tekit.daemon.core.AppOps
import app.tekit.daemon.core.SettingsStore
import app.tekit.daemon.mdm.MdmStore

/**
 * Keeps the device state the product depends on. MDM and the system can reset every item, so a
 * pass is idempotent and runs every ten seconds.
 */
internal class EnsureEngine(
    private val context: Context,
    private val packageManager: IPackageManager,
) {
    @Volatile
    private var running = true

    private var thread: Thread? = null

    private val vpnServicePresent: Boolean =
        runCatching { Class.forName("app.tekit.TekitVpnService") }.isSuccess

    fun start() {
        if (thread != null) return
        thread = Thread({
            try {
                Thread.sleep(INITIAL_DELAY_MS)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Thread
            }
            while (running) {
                pass()
                try {
                    Thread.sleep(INTERVAL_MS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }, "daemon-ensure").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    fun pass() {
        step("accessibility") { ensureAccessibility() }
        step("vpn app op") { ensureVpnAppOp() }
        step("always-on vpn") { ensureAlwaysOnVpn() }
        step("vpn icon") { ensureVpnIconHidden() }
        step("assistant") { ensureAssistant() }
        step("usb") { ensureUsb() }
        step("bluetooth") { ensureBluetooth() }
        step("documents ui") { ensureDocumentsUi() }
        step("persistent apps") { ensurePersistentApps() }
    }

    private fun ensureAccessibility() {
        SettingsStore.ensureSecureComponent(
            SettingsStore.ACCESSIBILITY_SERVICES,
            ACCESSIBILITY_COMPONENT,
        )
        if (SettingsStore.secure(SettingsStore.ACCESSIBILITY_ENABLED) != "1") {
            SettingsStore.putSecure(SettingsStore.ACCESSIBILITY_ENABLED, "1")
        }
    }

    private fun ensureVpnAppOp() {
        val appUid = context.packageManager.getPackageUid(APP_PACKAGE, 0)
        if (appUid > 0) {
            AppOps.setMode(context, APP_PACKAGE, appUid, AppOpsManager.MODE_ALLOWED)
        }
        val mdmUid = runCatching {
            context.packageManager.getPackageUid(MDM_PACKAGE, 0)
        }.getOrDefault(-1)
        if (mdmUid > 0) {
            AppOps.setMode(context, MDM_PACKAGE, mdmUid, AppOpsManager.MODE_IGNORED)
        }
    }

    private fun ensureAlwaysOnVpn() {
        // Setting always-on VPN without a VpnService would blackhole the device.
        if (!vpnServicePresent) {
            if (SettingsStore.secure(SettingsStore.ALWAYS_ON_VPN_APP) == APP_PACKAGE) {
                SettingsStore.putSecure(SettingsStore.ALWAYS_ON_VPN_APP, null)
                SettingsStore.putSecure(SettingsStore.ALWAYS_ON_VPN_LOCKDOWN, null)
            }
            return
        }
        if (SettingsStore.secure(SettingsStore.ALWAYS_ON_VPN_APP) != APP_PACKAGE) {
            SettingsStore.putSecure(SettingsStore.ALWAYS_ON_VPN_APP, APP_PACKAGE)
        }
        if (SettingsStore.secure(SettingsStore.ALWAYS_ON_VPN_LOCKDOWN) != "1") {
            SettingsStore.putSecure(SettingsStore.ALWAYS_ON_VPN_LOCKDOWN, "1")
        }
    }

    private fun ensureVpnIconHidden() {
        SettingsStore.ensureSecureCommaValue(SettingsStore.ICON_BLACKLIST, "vpn", DEFAULT_ICON_BLACKLIST)
    }

    private fun ensureAssistant() {
        if (SettingsStore.secure(SettingsStore.ASSISTANT) != ASSISTANT_COMPONENT) {
            SettingsStore.putSecure(SettingsStore.ASSISTANT, ASSISTANT_COMPONENT)
        }
    }

    private fun ensureUsb() {
        MdmStore.ensureHelperPolicy(MdmStore.USB_DEVICE_POLICY)
        val deadline = System.currentTimeMillis() + ADB_RETRY_MS
        while (true) {
            SettingsStore.putGlobal(SettingsStore.ADB_ENABLED, "1")
            if (SettingsStore.global(SettingsStore.ADB_ENABLED) == "1") return
            if (System.currentTimeMillis() >= deadline) return
            try {
                Thread.sleep(200L)
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun ensureBluetooth() {
        MdmStore.ensureHelperPolicy(MdmStore.BLUETOOTH_DEVICE_POLICY)
    }

    private fun ensureDocumentsUi() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                packageManager.setApplicationEnabledSetting(
                    DOCUMENTS_UI,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    0,
                    0,
                    "android",
                )
            } else {
                packageManager.setApplicationEnabledSetting(
                    DOCUMENTS_UI,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    0,
                    0,
                )
            }
        } catch (failure: Exception) {
            Log.i(TAG, "could not enable com.android.documentsui: ${failure.message}")
        }
    }

    private fun ensurePersistentApps() {
        SettingsStore.ensurePersistentApps(listOf(APP_PACKAGE))
    }

    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (failure: Throwable) {
            Log.w(TAG, "ensure $name failed", failure)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-ensure"
        const val APP_PACKAGE = "app.tekit"
        const val MDM_PACKAGE = "com.iflytek.mdmservice"
        const val DOCUMENTS_UI = "com.android.documentsui"
        const val ACCESSIBILITY_COMPONENT = "$APP_PACKAGE/$APP_PACKAGE.EngineerModeActivationService"
        const val ASSISTANT_COMPONENT = "$APP_PACKAGE/$APP_PACKAGE.MainActivity"
        const val DEFAULT_ICON_BLACKLIST = "rotate,headset"
        const val INITIAL_DELAY_MS = 1_000L
        const val INTERVAL_MS = 10_000L
        const val ADB_RETRY_MS = 2_000L
    }
}
