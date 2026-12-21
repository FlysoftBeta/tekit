package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BootstrapOptionsTest {
    @Test
    fun defaultsToTwoMinutesAndAcceptsAnExplicitWait() {
        assertEquals(120_000, BootstrapMain.parseOptions(emptyArray()).daemonWaitMs)
        assertEquals(1, BootstrapMain.parseOptions(arrayOf("--daemon-wait-ms", "1")).daemonWaitMs)
        assertEquals(
            BootstrapMain.BootstrapOptions("base.apk", "config.json", Int.MAX_VALUE),
            BootstrapMain.parseOptions(
                arrayOf("base.apk", "--app-config", "config.json", "--daemon-wait-ms", "2147483647"),
            ),
        )
    }

    @Test
    fun rejectsMissingMalformedAndDuplicateWaitOptions() {
        for (value in listOf("", "0", "-1", "+1", " 1", "1.0", "1e3", "١", "2147483648")) {
            assertThrows(BootstrapFailure::class.java) {
                BootstrapMain.parseOptions(arrayOf("--daemon-wait-ms", value))
            }
        }
        assertThrows(BootstrapFailure::class.java) {
            BootstrapMain.parseOptions(arrayOf("--daemon-wait-ms"))
        }
        assertThrows(BootstrapFailure::class.java) {
            BootstrapMain.parseOptions(arrayOf("--daemon-wait-ms", "1", "--daemon-wait-ms", "2"))
        }
    }
}
