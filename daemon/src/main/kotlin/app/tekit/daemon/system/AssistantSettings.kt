package app.tekit.daemon.system

import android.content.ComponentName
import app.tekit.protocol.Endpoints

/** Binds the system assistant gesture to Tekit's dock. */
internal class AssistantSettings(private val settings: SettingsStore) {
    fun reconcile() {
        if (settings.secure(ASSISTANT) != DOCK_COMPONENT) settings.putSecure(ASSISTANT, DOCK_COMPONENT)
    }

    fun release() {
        val current = settings.secure(ASSISTANT)?.let(ComponentName::unflattenFromString)
        if (current == DOCK_TARGET) settings.putSecure(ASSISTANT, null)
    }

    companion object {
        const val DOCK_COMPONENT = Endpoints.APP_PACKAGE + "/app.tekit.DockActivity"
        private const val ASSISTANT = "assistant"
        private val DOCK_TARGET = requireNotNull(ComponentName.unflattenFromString(DOCK_COMPONENT))
    }
}
