package app.tekit.daemon.core

import android.os.SystemProperties
import app.tekit.protocol.DeviceInfo

/** Device identity read from system properties; the daemon has no package Context for this. */
internal object DeviceInfoReader {
    fun read(): DeviceInfo = DeviceInfo(
        serial = property("ro.serialno"),
        model = property("ro.product.model"),
        manufacturer = property("ro.product.manufacturer"),
        sdkInt = property("ro.build.version.sdk").toIntOrNull() ?: 0,
    )

    private fun property(name: String): String = try {
        SystemProperties.get(name, "")
    } catch (failure: RuntimeException) {
        // The hidden property access can be denied on some builds; identity fields degrade to empty.
        ""
    }
}
