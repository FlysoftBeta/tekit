package app.tekit.daemon.core.ensure

import android.util.Log
import app.tekit.daemon.core.device.SettingsSecure
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.delay

/**
 * Keeps USB debugging (adb) at [DevicePolicy.usbDebugging] through the OEM mdmservice.
 *
 * The policy part makes the MDM allow USB and adb: [HelperPolicyStore] keeps tekit's helper-policy
 * row (DEVICE [Endpoints.MDM_USB_DEBUG_DEVICE_POLICY], type [Endpoints.MDM_HELPER_POLICY_TYPE]) in
 * mdmservice's database. Writing it re-merges the merged policy the USB receiver checks, so the
 * debugging restriction is lifted and it reports no violation. teksystemd then sets `adb_enabled`
 * itself, because the OEM apply is asynchronous and whether its `turnOnAdb` reaches the setting
 * depends on the model.
 */
internal class UsbDebuggingEnsurer : Ensurer {
    override val id = "usb-debugging"
    override val requiresPolicy = true

    private val policy = HelperPolicyStore(Endpoints.MDM_USB_DEBUG_DEVICE_POLICY, Endpoints.MDM_HELPER_POLICY_TYPE)

    /** The value last brought to the device; guarded by the engine's write mutex. */
    private var settled: Boolean? = null

    override suspend fun apply(desired: DevicePolicy) {
        val enabled = desired.usbDebugging
        // Re-asserting the helper policy notifies the MDM observer, so a state that already holds is left alone.
        if (settled == enabled && adbEnabled() == enabled) return
        if (enabled) policy.assert() else policy.remove()
        setAdb(enabled)
        settled = enabled
    }

    override suspend fun restore(desired: DevicePolicy) {
        // The helper-policy row is removed by the teardown MDM_POLICY step (removeUsbPolicy); restore
        // here only undoes the setting this ensurer keeps live.
        settled = null
        setAdb(false)
    }

    /** Deletes tekit's helper policy and leaves `adb_enabled` alone; part of uninstalling tekit. */
    suspend fun removePolicy() = policy.remove()

    private fun adbEnabled(): Boolean = SettingsSecure.getGlobal(Endpoints.SETTING_ADB_ENABLED) == "1"

    private suspend fun setAdb(enabled: Boolean) {
        // The MDM applies the policy asynchronously after the provider write, and while its
        // debugging restriction is still in place SettingsProvider refuses `adb_enabled=1`.
        // Re-assert until the value sticks; a later ensure retries if it does not.
        val value = if (enabled) "1" else "0"
        val deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS
        while (true) {
            SettingsSecure.putGlobal(Endpoints.SETTING_ADB_ENABLED, value)
            if (SettingsSecure.getGlobal(Endpoints.SETTING_ADB_ENABLED) == value) return
            if (System.currentTimeMillis() >= deadline) {
                Log.w(TAG, "adb_enabled did not become $value")
                return
            }
            delay(SETTLE_RETRY_MS)
        }
    }

    private companion object {
        private const val SETTLE_TIMEOUT_MS = 2_000L
        private const val SETTLE_RETRY_MS = 200L
        private const val TAG = "teksystemd-usbdebug"
    }
}
