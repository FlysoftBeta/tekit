package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileSetupArgsTest {
    @Test
    fun `parses the fixed packages then result arguments`() {
        assertEquals(
            ProfileSetupArgs("/data/local/tmp/packages", "/data/local/tmp/result"),
            ProfileSetupArgs.parse(
                arrayOf(
                    "--packages",
                    "/data/local/tmp/packages",
                    "--result",
                    "/data/local/tmp/result",
                ),
            ),
        )
    }

    @Test
    fun `parses the flags in either order`() {
        assertEquals(
            ProfileSetupArgs("/tmp/packages", "/tmp/result"),
            ProfileSetupArgs.parse(
                arrayOf("--result", "/tmp/result", "--packages", "/tmp/packages"),
            ),
        )
    }

    @Test
    fun `rejects missing, unknown, duplicate and blank arguments`() {
        assertNull(ProfileSetupArgs.parse(emptyArray()))
        assertNull(ProfileSetupArgs.parse(arrayOf("--packages", "/tmp/p")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--packages", "/tmp/p", "--result")))
        assertNull(
            ProfileSetupArgs.parse(
                arrayOf("--packages", "/tmp/p", "--result", "/tmp/r", "--extra"),
            ),
        )
        assertNull(
            ProfileSetupArgs.parse(
                arrayOf("--other", "/tmp/p", "--result", "/tmp/r"),
            ),
        )
        assertNull(
            ProfileSetupArgs.parse(
                arrayOf("--packages", "/tmp/p", "--packages", "/tmp/q"),
            ),
        )
        assertNull(
            ProfileSetupArgs.parse(
                arrayOf("--packages", " ", "--result", "/tmp/r"),
            ),
        )
        assertNull(
            ProfileSetupArgs.parse(
                arrayOf("--packages", "/tmp/p", "--result", "/tmp/r", "/tmp/extra"),
            ),
        )
    }

    @Test
    fun `finds the result path even when the full arguments are invalid`() {
        assertEquals(
            "/tmp/r",
            ProfileSetupArgs.resultPathOf(arrayOf("--bad", "--result", "/tmp/r")),
        )
        assertNull(ProfileSetupArgs.resultPathOf(arrayOf("--bad", "/tmp/r")))
        assertNull(ProfileSetupArgs.resultPathOf(arrayOf("--result")))
    }

    @Test
    fun `formats success and single-line failure results`() {
        assertEquals("userId=10", ProfileSetupResult.success(10))
        assertEquals(
            "error=managed profile setup conflict: multiple",
            ProfileSetupResult.failure("managed profile setup conflict:\nmultiple"),
        )
        assertEquals(
            "error=profile setup failed",
            ProfileSetupResult.failure("   "),
        )
    }
}
