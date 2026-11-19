package app.tekit.daemon.eng

import android.os.Build
import android.os.SystemProperties
import app.tekit.protocol.DeviceInfo

internal object EngDeviceInfo {
    fun read(): DeviceInfo = DeviceInfo(
        serial = SystemProperties.get("ro.serialno").orEmpty(),
        model = Build.MODEL,
        manufacturer = Build.MANUFACTURER,
        sdkInt = Build.VERSION.SDK_INT,
    )
}
