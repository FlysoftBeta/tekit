package app.tekit.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/** The main destinations, in navigation order. */
internal enum class Destination {
    Overview,
    Apps,
    Network,
    Device,
    Maintenance,
}

/** A page opened on top of a destination; [key] is its saveable form. */
internal sealed class Route(val key: String, val fullScreen: Boolean = false) {
    data object Daemon : Route("daemon")
    data object Permissions : Route("permissions")
    data object LocalPolicy : Route("local-policy")
    data object Logs : Route("logs")
    data object LogSettings : Route("log-settings")
    data class LogEntry(val id: String) : Route(LOG_ENTRY_PREFIX + id)

    // The panel and the editor need the whole window, so the navigation is hidden under them.
    data object Proxy : Route("proxy", fullScreen = true)
    data object Config : Route("config", fullScreen = true)

    companion object {
        fun fromKey(key: String): Route =
            when (key) {
                "daemon" -> Daemon
                "permissions" -> Permissions
                "local-policy" -> LocalPolicy
                "logs" -> Logs
                "log-settings" -> LogSettings
                "proxy" -> Proxy
                "config" -> Config
                else -> {
                    require(key.startsWith(LOG_ENTRY_PREFIX)) { "unknown route: $key" }
                    LogEntry(key.removePrefix(LOG_ENTRY_PREFIX))
                }
            }
    }
}

private const val LOG_ENTRY_PREFIX = "log-entry:"

/** The only owner of the navigation state: one destination and the pages opened on top of it. */
@Stable
internal class Navigator(
    destination: Destination = Destination.Overview,
    stack: List<Route> = emptyList(),
) {
    var destination by mutableStateOf(destination)
        private set

    var stack by mutableStateOf(stack)
        private set

    val route: Route? get() = stack.lastOrNull()

    val canGoBack: Boolean get() = stack.isNotEmpty() || destination != Destination.Overview

    /** Shows the root of [target]; selecting the current destination closes its pages. */
    fun select(target: Destination) {
        destination = target
        stack = emptyList()
    }

    fun open(target: Route) {
        if (route != target) stack = stack + target
    }

    /** Closes the top page; at the root of a destination it returns to the overview. */
    fun back() {
        if (stack.isNotEmpty()) {
            stack = stack.dropLast(1)
        } else {
            destination = Destination.Overview
        }
    }

    fun save(): List<String> = listOf(destination.name) + stack.map { it.key }

    companion object {
        val Saver: Saver<Navigator, Any> = listSaver(save = { it.save() }, restore = ::restore)

        fun restore(saved: List<String>): Navigator =
            Navigator(Destination.valueOf(saved.first()), saved.drop(1).map(Route::fromKey))
    }
}
