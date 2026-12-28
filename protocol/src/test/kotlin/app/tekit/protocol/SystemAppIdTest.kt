package app.tekit.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemAppIdTest {
    @Test
    fun acceptsSystemUidsAcrossUsers() {
        assertTrue(hasSystemAppId(1_000))
        assertTrue(hasSystemAppId(101_000))
        assertTrue(hasSystemAppId(1_001_000))
    }

    @Test
    fun rejectsOtherAndInvalidUids() {
        assertFalse(hasSystemAppId(-1))
        assertFalse(hasSystemAppId(0))
        assertFalse(hasSystemAppId(102_000))
        assertFalse(hasSystemAppId(110_000))
    }
}
