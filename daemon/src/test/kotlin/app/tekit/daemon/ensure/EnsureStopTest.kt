package app.tekit.daemon.ensure

import org.junit.Assert.assertEquals
import org.junit.Test

class EnsureStopTest {
    @Test
    fun stopsEveryPresentEngine() {
        val stopped = mutableListOf<String>()

        stopEnsureEngines(
            EnsureStopper { stopped += "first" },
            null,
            EnsureStopper { stopped += "second" },
        )

        assertEquals(listOf("first", "second"), stopped)
    }

    @Test
    fun missingEnginesAreSkipped() {
        stopEnsureEngines(null, null)
        stopEnsureEngines()
    }
}
