package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/** Keeps the Bluetooth user restrictions lifted while [DevicePolicy.allowBluetooth] is on, applied otherwise. */
internal class BluetoothEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "bluetooth"
    override val requiresPolicy = true

    override suspend fun apply(desired: DevicePolicy) {
        restrict(!desired.allowBluetooth)
    }

    override suspend fun restore(desired: DevicePolicy) {
        restrict(true)
    }

    private fun restrict(restricted: Boolean) {
        for (key in KEYS) {
            if (system.userRestriction(key) != restricted) system.setUserRestriction(key, restricted)
        }
    }

    private companion object {
        val KEYS = listOf(Endpoints.USER_RESTRICTION_BLUETOOTH, Endpoints.USER_RESTRICTION_CONFIG_BLUETOOTH)
    }
}
