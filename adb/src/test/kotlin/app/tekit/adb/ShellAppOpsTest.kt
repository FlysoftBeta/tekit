package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ShellAppOpsTest {
    @Test
    fun keepsTheMainUserUid() {
        assertEquals(10_123, appUidForUser(10_123, Endpoints.USER_ID))
    }

    @Test
    fun mapsTheAppIdIntoTheTargetUser() {
        assertEquals(1_010_123, appUidForUser(10_123, 10))
    }

    @Test
    fun usesTheAppIdFromAUserPrefixedMainUid() {
        assertEquals(1_010_123, appUidForUser(1_010_123, 10))
    }

    @Test
    fun rejectsAnInvalidUser() {
        assertThrows(IllegalArgumentException::class.java) {
            appUidForUser(10_123, -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            appUidForUser(10_123, Endpoints.MAX_USER_ID + 1)
        }
    }

    @Test
    fun rejectsAUserIdWhoseUidDoesNotFitAnInt() {
        assertThrows(IllegalArgumentException::class.java) {
            appUidForUser(10_123, 99_999)
        }
    }
}
