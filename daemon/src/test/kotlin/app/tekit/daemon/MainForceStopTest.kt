package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainForceStopTest {
    @Test
    fun acceptsForceStopsForAnyCallerOrReason() {
        val expected = MainForceStop(1_014, 10370)
        assertEquals(expected, MainForceStop.parse(stop("from pid 3573"), 1_000))
        assertEquals(expected, MainForceStop.parse(stop("from pid 12345"), 1_000))
        assertEquals(expected, MainForceStop.parse(stop("clear data"), 1_000))
    }

    @Test
    fun acceptsNamedUidsInTheC8LogcatFormat() {
        val line = stop().replace(" 1000 3573", "  system  3573")
        assertEquals(MainForceStop(1_014, 10370), MainForceStop.parse(line, 1_000))
    }

    @Test
    fun rejectsOtherUsersAndPackages() {
        assertNull(MainForceStop.parse(stop().replace("user=0", "user=10"), 1_000))
        assertNull(MainForceStop.parse(stop().replace("app.tekit", "app.tekit.other"), 1_000))
    }

    @Test
    fun rejectsOldRecordsAndNonSystemWriters() {
        assertNull(MainForceStop.parse(stop(), 1_015))
        assertNull(MainForceStop.parse(stop().replace(" 1000 3573", " 10381 3573"), 1_000))
    }

    @Test
    fun rejectsProcessKills() {
        val line = "1.011000 1000 3573 8 I ActivityManager: Killing 9274:app.tekit/u0a370 (adj 200): stop app.tekit"
        assertNull(MainForceStop.parse(line, 1_000))
    }

    private fun stop(reason: String = "from pid 3573") =
        "1.014000 1000 3573 3973 I ActivityManager: Force stopping app.tekit appid=10370 user=0: $reason"
}
