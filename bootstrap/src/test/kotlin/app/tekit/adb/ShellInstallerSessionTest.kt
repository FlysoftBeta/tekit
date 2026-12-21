package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ShellInstallerSessionTest {
    private val sessionId = 42
    private val abandonedSessions = mutableListOf<Int>()

    @Test
    fun abandonsTheCreatedSessionWhenOpeningThrows() {
        val failure = BootstrapFailure("could not open the install session")

        val thrown = assertThrows(BootstrapFailure::class.java) {
            openCreatedInstallSession(
                sessionId,
                open = { id ->
                    assertEquals(sessionId, id)
                    throw failure
                },
                wrap = { _: Any -> error("wrap should not run after open fails") },
                close = { error("no open session") },
                abandon = { abandonedSessions += it },
            )
        }

        assertSame(failure, thrown)
        assertEquals(listOf(sessionId), abandonedSessions)
    }

    @Test
    fun abandonsTheCreatedSessionWhenOpeningReturnsNull() {
        val thrown = assertThrows(BootstrapFailure::class.java) {
            openCreatedInstallSession(
                sessionId,
                open = { null },
                wrap = { _: Any -> error("wrap should not run without a raw session") },
                close = { error("no open session") },
                abandon = { abandonedSessions += it },
            )
        }

        assertEquals("install session $sessionId is unavailable", thrown.message)
        assertEquals(listOf(sessionId), abandonedSessions)
    }

    @Test
    fun abandonsTheCreatedSessionWhenWrappingThrowsAndSuppressesCleanupFailure() {
        val failure = BootstrapFailure("could not wrap the install session")
        val closeFailure = IllegalStateException("could not close the raw handle")
        val cleanupFailure = IllegalStateException("could not abandon the install session")

        val thrown = assertThrows(BootstrapFailure::class.java) {
            openCreatedInstallSession(
                sessionId,
                open = { Any() },
                wrap = { throw failure },
                close = { throw closeFailure },
                abandon = { id ->
                    abandonedSessions += id
                    throw cleanupFailure
                },
            )
        }

        assertSame(failure, thrown)
        assertEquals(listOf(closeFailure, cleanupFailure), thrown.suppressed.toList())
        assertEquals(listOf(sessionId), abandonedSessions)
    }

    @Test
    fun keepsTheOriginalFailureWhenCleanupThrowsTheSameInstance() {
        val failure = BootstrapFailure("could not open the install session")

        val thrown = assertThrows(BootstrapFailure::class.java) {
            openCreatedInstallSession(
                sessionId,
                open = { throw failure },
                wrap = { _: Any -> error("wrap should not run after open fails") },
                close = { error("no open session") },
                abandon = { id ->
                    abandonedSessions += id
                    throw failure
                },
            )
        }

        assertSame(failure, thrown)
        assertEquals(0, thrown.suppressed.size)
        assertEquals(listOf(sessionId), abandonedSessions)
    }

    @Test
    fun handsTheWrappedSessionToTheCallerWithoutAbandoningIt() {
        val raw = Any()
        val wrapped = Any()

        val opened = openCreatedInstallSession(
            sessionId,
            open = { raw },
            wrap = { session ->
                assertSame(raw, session)
                wrapped
            },
            close = { error("the wrapper owns the raw session") },
            abandon = { abandonedSessions += it },
        )

        assertSame(wrapped, opened)
        assertEquals(emptyList<Int>(), abandonedSessions)
    }
}
