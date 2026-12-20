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
    data object Status : Route("status")
    data object LocalPolicy : Route("local-policy")
    data object NetworkAdvanced : Route("network-advanced")
    data object Logs : Route("logs")
    data object LogSettings : Route("log-settings")

    // The panel and the editor need the whole window, so the navigation is hidden under them.
    data object Proxy : Route("proxy", fullScreen = true)
    data object Config : Route("config", fullScreen = true)

    companion object {
        /** The page of [key], or null for one this build does not have. */
        fun fromKey(key: String): Route? =
            when (key) {
                "status" -> Status
                "local-policy" -> LocalPolicy
                "network-advanced" -> NetworkAdvanced
                "logs" -> Logs
                "log-settings" -> LogSettings
                "proxy" -> Proxy
                "config" -> Config
                else -> null
            }
    }
}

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
            Navigator(Destination.valueOf(saved.first()), saved.drop(1).mapNotNull(Route::fromKey))
    }
}
