package app.tekit.companion.activation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSuppressionTest {
    @Test
    fun `suppresses the boot recorded by a deliberate stop`() {
        assertTrue(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = "7"))
    }

    @Test
    fun `does not suppress another boot`() {
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = "6"))
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = "8"))
    }

    @Test
    fun `does not suppress a missing marker`() {
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = null))
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = ""))
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = "   "))
    }

    @Test
    fun `does not suppress a malformed marker`() {
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = "boot"))
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = 7, suppressedBoot = "7x"))
    }

    @Test
    fun `does not suppress when the boot count is unavailable`() {
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = null, suppressedBoot = "0"))
        assertFalse(CompanionSuppression.isSuppressedForBoot(bootCount = null, suppressedBoot = "7"))
    }
}
