package app.tekit.daemon.core.ensure

import app.tekit.protocol.DevicePolicy

/** One piece of device state teksystemd keeps at the value the App needs. */
internal interface Ensurer {
    /** Stable short id for logs. */
    val id: String

    /** True when the state follows the App's [DevicePolicy]; it is then left alone until the App has pushed one. */
    val requiresPolicy: Boolean get() = false

    /** Reads the device and writes whatever is missing to reach the desired state; idempotent. */
    suspend fun apply(desired: DevicePolicy)

    /** Undoes what this ensurer keeps on the device (teardown); default no-op. */
    suspend fun restore(desired: DevicePolicy) {}
}
