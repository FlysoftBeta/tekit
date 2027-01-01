package app.tekit.protocol

import kotlinx.serialization.Serializable

@Serializable
enum class FloatingAvailability {
    UNSUPPORTED,
    DISABLED,
    RESTART_REQUIRED,
    READY,
}

/** Android 9 reads the forced-resize setting when Activity Manager starts. */
object ResizableActivitiesSettings {
    private const val BOOT_COUNT = "boot_count"
    private const val CONFIGURED_AT_BOOT = "tekit_resizable_activities_configured_at_boot"
    private const val FORCE_RESIZABLE = "force_resizable_activities"

    fun enable(read: (String) -> String?, write: (String, String) -> Unit) {
        if (read(FORCE_RESIZABLE) == "1") return
        read(BOOT_COUNT)?.let { write(CONFIGURED_AT_BOOT, it) }
        write(FORCE_RESIZABLE, "1")
        check(read(FORCE_RESIZABLE) == "1") { "Android refused to enable $FORCE_RESIZABLE" }
    }

    fun availability(read: (String) -> String?): FloatingAvailability {
        if (read(FORCE_RESIZABLE) != "1") return FloatingAvailability.DISABLED
        val boot = read(BOOT_COUNT)
        if (boot != null && read(CONFIGURED_AT_BOOT) == boot) return FloatingAvailability.RESTART_REQUIRED
        return FloatingAvailability.READY
    }

    fun reset(read: (String) -> String?, write: (String, String?) -> Unit) {
        if (read(FORCE_RESIZABLE) != "0") write(FORCE_RESIZABLE, "0")
        check(read(FORCE_RESIZABLE) == "0") { "Android refused to disable $FORCE_RESIZABLE" }
        write(CONFIGURED_AT_BOOT, null)
    }
}
