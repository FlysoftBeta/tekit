package app.tekit.daemon.ensure

import org.junit.Assert.assertEquals
import org.junit.Test

class EnsureStopTest {
    @Test
    fun stopsEveryPresentEngine() {
        val stopped = mutableListOf<String>()

        stopEnsureEngines(
            EnsureStopper { stopped += "target" },
            null,
            EnsureStopper { stopped += "main" },
        )

        assertEquals(listOf("target", "main"), stopped)
    }

    @Test
    fun missingEnginesAreSkipped() {
        stopEnsureEngines(null, null)
        stopEnsureEngines()
    }
}
