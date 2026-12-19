package app.tekit.companion.activation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CompanionTargetTest {
    @Test
    fun `accepts a managed profile user id in range`() {
        assertEquals(1, CompanionTarget.parseManagedUserId("1"))
        assertEquals(10, CompanionTarget.parseManagedUserId("10"))
        assertEquals(99_999, CompanionTarget.parseManagedUserId("99999"))
    }

    @Test
    fun `rejects a missing marker`() {
        assertNull(CompanionTarget.parseManagedUserId(null))
    }

    @Test
    fun `rejects a blank or non-numeric marker`() {
        assertNull(CompanionTarget.parseManagedUserId(""))
        assertNull(CompanionTarget.parseManagedUserId("   "))
        assertNull(CompanionTarget.parseManagedUserId("managed"))
        assertNull(CompanionTarget.parseManagedUserId("10x"))
    }

    @Test
    fun `rejects the main user and negative ids`() {
        assertNull(CompanionTarget.parseManagedUserId("0"))
        assertNull(CompanionTarget.parseManagedUserId("-1"))
    }

    @Test
    fun `rejects an id beyond the user range`() {
        assertNull(CompanionTarget.parseManagedUserId("100000"))
        assertNull(CompanionTarget.parseManagedUserId("2147483648"))
    }
}
