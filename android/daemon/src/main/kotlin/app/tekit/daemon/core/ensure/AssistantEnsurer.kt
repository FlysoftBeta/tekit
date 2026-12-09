package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/** Keeps the system assistant set to the App's component. */
internal class AssistantEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "assistant"

    override suspend fun apply(desired: DevicePolicy) {
        if (system.secureString(SETTING) != Endpoints.ASSISTANT_COMPONENT) {
            system.putSecureString(SETTING, Endpoints.ASSISTANT_COMPONENT)
        }
    }

    override suspend fun restore(desired: DevicePolicy) {
        if (system.secureString(SETTING) == Endpoints.ASSISTANT_COMPONENT) {
            system.clearSecureString(SETTING)
        }
    }

    private companion object {
        const val SETTING = "assistant"
    }
}
