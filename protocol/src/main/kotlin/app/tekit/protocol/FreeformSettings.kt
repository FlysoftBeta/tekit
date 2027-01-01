package app.tekit.protocol

import kotlinx.serialization.Serializable

@Serializable
enum class FreeformAvailability {
    UNSUPPORTED,
    DISABLED,
    RESTART_REQUIRED,
    READY,
}

/** Android 9 reads the windowing flags when Activity Manager starts. */
object FreeformSettings {
    private const val BOOT_COUNT = "boot_count"
    private const val CONFIGURED_AT_BOOT = "tekit_freeform_configured_at_boot"
    private val flags = listOf("enable_freeform_support", "force_resizable_activities")

    fun enable(read: (String) -> String?, write: (String, String) -> Unit) {
        val missing = flags.filter { read(it) != "1" }
        if (missing.isEmpty()) return
        read(BOOT_COUNT)?.let { write(CONFIGURED_AT_BOOT, it) }
        for (key in missing) {
            write(key, "1")
            check(read(key) == "1") { "Android refused to enable $key" }
        }
    }

    fun availability(read: (String) -> String?): FreeformAvailability {
        if (flags.any { read(it) != "1" }) return FreeformAvailability.DISABLED
        val boot = read(BOOT_COUNT)
        if (boot != null && read(CONFIGURED_AT_BOOT) == boot) return FreeformAvailability.RESTART_REQUIRED
        return FreeformAvailability.READY
    }

    fun reset(read: (String) -> String?, write: (String, String?) -> Unit) {
        var failure: Exception? = null
        for (key in flags) {
            try {
                if (read(key) != "0") write(key, "0")
                check(read(key) == "0") { "Android refused to disable $key" }
            } catch (error: Exception) {
                val first = failure
                if (first == null) failure = error else first.addSuppressed(error)
            }
        }
        failure?.let { throw it }
        write(CONFIGURED_AT_BOOT, null)
    }
}
