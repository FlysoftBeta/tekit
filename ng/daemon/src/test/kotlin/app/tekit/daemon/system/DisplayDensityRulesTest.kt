package app.tekit.daemon.system

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class DisplayDensityRulesTest {
    @Test
    fun acceptsPositiveDensities() {
        requirePositiveDensity(1)
        requirePositiveDensity(320)
    }

    @Test
    fun rejectsZeroAndNegativeDensities() {
        for (density in listOf(0, -1, -320)) {
            try {
                requirePositiveDensity(density)
                fail("density $density should be rejected")
            } catch (failure: RpcException) {
                assertEquals(ErrorCode.BAD_REQUEST, failure.code)
                assertEquals("density $density is not positive", failure.message)
            }
        }
    }
}
