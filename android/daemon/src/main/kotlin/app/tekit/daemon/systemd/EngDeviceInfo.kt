package app.tekit.daemon.systemd

import android.os.SystemClock
import android.os.SystemProperties
import app.tekit.protocol.DeviceInfo
import app.tekit.protocol.Endpoints

/** Device identity read from system properties; the daemon has no Context for this. */
internal object EngDeviceInfo {
    fun read(): DeviceInfo = DeviceInfo(
        serial = property("ro.serialno"),
        model = property("ro.product.model"),
        manufacturer = property("ro.product.manufacturer"),
        sdkInt = property("ro.build.version.sdk").toIntOrNull() ?: 0,
    )

    private fun property(name: String): String = try {
        SystemProperties.get(name, "")
    } catch (failure: RuntimeException) {
        ""
    }

    val elapsedRealtime: Long
        get() = SystemClock.elapsedRealtime()
}
