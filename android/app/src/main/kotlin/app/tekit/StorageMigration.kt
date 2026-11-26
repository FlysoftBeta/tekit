package app.tekit

import android.content.Context
import android.util.Log
import java.io.IOException

/**
 * The App used to keep its settings in credential-encrypted storage, which the VPN service cannot
 * read before the user unlocks the device. Copy the files that survived an upgrade into the
 * device-protected directory once, when the device-protected copy does not exist yet.
 */
internal object StorageMigration {
    private const val TAG = "StorageMigration"
    private val FILES = listOf("device.json", "mihomo/profile.yaml")

    fun run(context: Context) {
        val deviceProtected = context.createDeviceProtectedStorageContext()
        for (relative in FILES) {
            val source = context.filesDir.resolve(relative)
            val target = deviceProtected.filesDir.resolve(relative)
            if (!source.isFile || target.exists()) continue
            target.parentFile?.mkdirs()
            try {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                Log.i(TAG, "Migrated ${source.name} to device-protected storage")
            } catch (error: IOException) {
                Log.w(TAG, "Could not migrate $relative", error)
                target.delete()
            }
        }
    }
}
