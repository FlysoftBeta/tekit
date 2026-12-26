package app.tekit.client

import org.junit.Assert.assertEquals
import org.junit.Test

class DaemonVersionCheckTest {
    @Test
    fun olderDaemonNeedsRestart() {
        assertEquals(
            DaemonVersionRelation.DAEMON_OLDER,
            DaemonVersionCheck.relation(daemonVersionCode = 54, appVersionCode = 55),
        )
    }

    @Test
    fun equalVersionsMatch() {
        assertEquals(
            DaemonVersionRelation.MATCH,
            DaemonVersionCheck.relation(daemonVersionCode = 55, appVersionCode = 55),
        )
    }

    @Test
    fun newerDaemonIsRollback() {
        assertEquals(
            DaemonVersionRelation.DAEMON_NEWER,
            DaemonVersionCheck.relation(daemonVersionCode = 56, appVersionCode = 55),
        )
    }

    @Test
    fun zeroDaemonVersionIsOlder() {
        assertEquals(
            DaemonVersionRelation.DAEMON_OLDER,
            DaemonVersionCheck.relation(daemonVersionCode = 0, appVersionCode = 55),
        )
    }
}
