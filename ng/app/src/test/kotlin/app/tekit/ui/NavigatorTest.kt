package app.tekit.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigatorTest {
    @Test
    fun backClosesPagesThenReturnsToTheOverview() {
        val navigator = Navigator()
        navigator.select(Destination.Maintenance)
        navigator.open(Route.Logs)
        navigator.open(Route.LogEntry("1700000000000-1"))

        navigator.back()
        assertEquals(Route.Logs, navigator.route)
        navigator.back()
        assertNull(navigator.route)
        assertEquals(Destination.Maintenance, navigator.destination)
        navigator.back()
        assertEquals(Destination.Overview, navigator.destination)
        assertFalse(navigator.canGoBack)
    }

    @Test
    fun selectingADestinationClosesItsPages() {
        val navigator = Navigator()
        navigator.select(Destination.Network)
        navigator.open(Route.LocalPolicy)
        navigator.select(Destination.Network)

        assertTrue(navigator.stack.isEmpty())
        assertEquals(Destination.Network, navigator.destination)
    }

    @Test
    fun openingTheTopPageAgainDoesNotStackIt() {
        val navigator = Navigator()
        navigator.open(Route.Daemon)
        navigator.open(Route.Daemon)

        assertEquals(listOf<Route>(Route.Daemon), navigator.stack)
    }

    @Test
    fun everyRouteSurvivesSaveAndRestore() {
        val routes = listOf(
            Route.Daemon,
            Route.Permissions,
            Route.LocalPolicy,
            Route.Logs,
            Route.LogSettings,
            Route.LogEntry("1700000000000-1"),
            Route.Proxy,
            Route.Config,
        )
        val restored = Navigator.restore(Navigator(Destination.Device, routes).save())

        assertEquals(Destination.Device, restored.destination)
        assertEquals(routes, restored.stack)
    }
}
