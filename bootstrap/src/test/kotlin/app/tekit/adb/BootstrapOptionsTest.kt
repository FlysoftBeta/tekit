package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapOptionsTest {
    @Test
    fun defaultsToTwoMinutesAndAcceptsAnExplicitWait() {
        assertEquals(120_000, BootstrapMain.parseOptions(emptyArray()).daemonWaitMs)
        assertEquals(1, BootstrapMain.parseOptions(arrayOf("--daemon-wait-ms", "1")).daemonWaitMs)
        assertEquals(
            BootstrapMain.BootstrapOptions("base.apk", "config.json", Int.MAX_VALUE, installCompanion = true),
            BootstrapMain.parseOptions(
                arrayOf("base.apk", "--app-config", "config.json", "--daemon-wait-ms", "2147483647"),
            ),
        )
    }

    @Test
    fun defaultsToCompanionSetupAndAcceptsAnOptOutWithOrWithoutAppConfig() {
        assertTrue(BootstrapMain.parseOptions(emptyArray()).installCompanion)
        assertFalse(BootstrapMain.parseOptions(arrayOf("--no-companion")).installCompanion)
        assertEquals(
            BootstrapMain.BootstrapOptions("base.apk", "config.json", 1, installCompanion = false),
            BootstrapMain.parseOptions(
                arrayOf("base.apk", "--app-config", "config.json", "--no-companion", "--daemon-wait-ms", "1"),
            ),
        )
    }

    @Test
    fun rejectsRepeatedCompanionOptOut() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            BootstrapMain.parseOptions(arrayOf("--no-companion", "--no-companion"))
        }
        assertEquals("--no-companion is given more than once", failure.message)
    }

    @Test
    fun rejectsCompanionOptOutInPlaceOfAppConfigPath() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            BootstrapMain.parseOptions(arrayOf("--app-config", "--no-companion"))
        }
        assertEquals("--app-config needs a file path", failure.message)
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
