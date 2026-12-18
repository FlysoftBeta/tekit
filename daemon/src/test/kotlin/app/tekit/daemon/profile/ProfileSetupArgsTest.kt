package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileSetupArgsTest {
    @Test
    fun `parses the result argument`() {
        assertEquals(
            ProfileSetupArgs("/data/local/tmp/result"),
            ProfileSetupArgs.parse(arrayOf("--result", "/data/local/tmp/result")),
        )
    }

    @Test
    fun `rejects the packages flag, missing, duplicate, unknown and blank arguments`() {
        assertNull(ProfileSetupArgs.parse(emptyArray()))
        assertNull(ProfileSetupArgs.parse(arrayOf("--result")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--result", "/tmp/r", "--packages", "/tmp/p")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--packages", "/tmp/p", "--result", "/tmp/r")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--other", "/tmp/r")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--result", " ")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--result", "/tmp/r", "/tmp/extra")))
        assertNull(ProfileSetupArgs.parse(arrayOf("--result", "/tmp/r", "--result", "/tmp/q")))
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
