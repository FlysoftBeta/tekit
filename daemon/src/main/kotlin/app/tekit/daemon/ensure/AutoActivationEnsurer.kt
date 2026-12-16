package app.tekit.daemon.ensure

import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/**
 * Keeps the main user's `Settings.Global` mirror of [DevicePolicy.autoActivation] at the managed
 * App's intent. The value is `1` or `0`; an already matching value is not rewritten.
 */
internal class AutoActivationEnsurer(
    private val read: () -> String?,
    private val write: (String?) -> Unit,
) : GuardedEnsurer() {
    override val id = "auto-activation"

    override fun ensure(policy: DevicePolicy) {
        val wanted = autoActivationMirrorValue(policy.autoActivation)
        if (read() != wanted) {
            write(wanted)
        }
    }

    constructor(settings: SettingsStore) : this(
        read = { settings.global(Endpoints.AUTO_ACTIVATION_ENABLED_KEY) },
        write = { value -> settings.putGlobal(Endpoints.AUTO_ACTIVATION_ENABLED_KEY, value) },
    )
}

/** The `Settings.Global` value written for [DevicePolicy.autoActivation]. */
internal fun autoActivationMirrorValue(enabled: Boolean): String = if (enabled) "1" else "0"

/**
 * Clears the main-user auto-activation mirror when it has a value. A missing value needs no write;
 * read and write failures propagate so each caller records the failure with its own semantics.
 * Returns whether a write was made.
 */
internal fun clearAutoActivationMirror(
    read: () -> String?,
    write: (String?) -> Unit,
): Boolean {
    if (read() == null) return false
    write(null)
    return true
}
