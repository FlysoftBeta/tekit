package app.tekit

import android.content.Context
import android.util.Log
import java.io.IOException

/**
 * The VPN service reads the mihomo profile before the user unlocks the device, so it must live in
 * device-protected storage. A profile found in credential-encrypted storage is copied there once,
 * when the device-protected copy does not exist yet.
 */
internal object StorageMigration {
    private const val TAG = "StorageMigration"
    private val FILES = listOf("mihomo/profile.yaml")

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
