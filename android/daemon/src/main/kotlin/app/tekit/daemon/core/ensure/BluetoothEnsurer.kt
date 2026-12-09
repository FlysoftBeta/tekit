package app.tekit.daemon.core.ensure

import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/**
 * Keeps the Bluetooth device-policy override at [DevicePolicy.allowBluetooth] through the OEM
 * mdmservice, the same path as USB debugging. [HelperPolicyStore] owns one helper-policy row
 * (DEVICE [Endpoints.MDM_BLUETOOTH_DEVICE_POLICY], type [Endpoints.MDM_HELPER_POLICY_TYPE]) setting
 * component 2 to allowed, so the merged policy stops the MDM disallowing Bluetooth. Unlike USB there
 * is no setting to flip: tekit never turns Bluetooth on, the row only allows it.
 */
internal class BluetoothEnsurer : Ensurer {
    override val id = "bluetooth"
    override val requiresPolicy = true

    private val policy = HelperPolicyStore(Endpoints.MDM_BLUETOOTH_DEVICE_POLICY, Endpoints.MDM_HELPER_POLICY_TYPE)

    /** The value last brought to the device; guarded by the engine's write mutex. */
    private var settled: Boolean? = null

    override suspend fun apply(desired: DevicePolicy) {
        val allowed = desired.allowBluetooth
        // Re-asserting notifies the MDM observer, so a state that already holds is left alone.
        if (settled == allowed) return
        if (allowed) policy.assert() else policy.remove()
        settled = allowed
    }

    override suspend fun restore(desired: DevicePolicy) {
        settled = null
        policy.remove()
    }
}
