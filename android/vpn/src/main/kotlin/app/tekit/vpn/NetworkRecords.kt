package app.tekit.vpn

import android.content.Context
import java.io.File

/**
 * Form bodies of intercepted app-list queries (`queryApplicationByConditionV7`). The MDM client
 * only sends them while the VPN is up, so the VPN route records them here and the App replays the
 * latest one directly from its own network to refresh the list. The directory is device-protected
 * because the VPN service starts before the user unlocks the device.
 */
class NetworkRecords(context: Context) {
    private val directory = context.createDeviceProtectedStorageContext().filesDir.resolve(DIRECTORY)

    /** Records one V7 form body and prunes everything beyond the newest [KEEP] records. */
    @Synchronized
    fun recordV7(body: ByteArray) {
        if (!directory.isDirectory && !directory.mkdirs()) return
        val target = File(directory, "$PREFIX${System.currentTimeMillis()}.$SUFFIX")
        try {
            target.writeBytes(body)
        } catch (error: java.io.IOException) {
            target.delete()
            return
        }
        prune()
    }

    private fun prune() {
        val records = listRecords() ?: return
        for (file in records.drop(KEEP)) file.delete()
    }

    private fun listRecords(): List<File>? {
        val files = directory.listFiles { file -> file.isFile && file.name.startsWith(PREFIX) } ?: return null
        return files.sortedByDescending { it.name }
    }
}

internal const val DIRECTORY = "network"
internal const val PREFIX = "v7-"
internal const val SUFFIX = "form"
internal const val KEEP = 10

/** The newest recorded V7 form body, or null when the MDM client has not queried yet. */
fun latestV7Record(context: Context): File? {
    val directory = context.createDeviceProtectedStorageContext().filesDir.resolve(DIRECTORY)
    return directory.listFiles { file -> file.isFile && file.name.startsWith(PREFIX) }
        ?.maxByOrNull { it.name }
}
