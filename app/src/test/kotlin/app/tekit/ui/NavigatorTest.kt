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
        navigator.open(Route.LogSettings)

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
        navigator.open(Route.Status)
        navigator.open(Route.Status)

        assertEquals(listOf<Route>(Route.Status), navigator.stack)
    }

    @Test
    fun everyRouteSurvivesSaveAndRestore() {
        val routes = listOf(
            Route.Guide,
            Route.Status,
            Route.LocalPolicy,
            Route.Logs,
            Route.LogSettings,
            Route.Proxy,
            Route.Config,
        )
        val restored = Navigator.restore(Navigator(Destination.Device, routes).save())

        assertEquals(Destination.Device, restored.destination)
        assertEquals(routes, restored.stack)
    }

    @Test
    fun aSavedPageThisBuildDoesNotHaveIsDropped() {
        val restored = Navigator.restore(listOf("Maintenance", "logs", "unknown:1"))

        assertEquals(listOf<Route>(Route.Logs), restored.stack)
    }
}
