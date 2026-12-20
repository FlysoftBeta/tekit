package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EndpointsTest {
    @Test
    fun parsesCanonicalWorkProfileUserIds() {
        for (userId in listOf(1, 10, Endpoints.MAX_USER_ID)) {
            assertEquals(userId, Endpoints.parseManagedProfileUserId(userId.toString()))
        }
    }

    @Test
    fun rejectsMissingAndNonCanonicalWorkProfileUserIds() {
        val invalid = listOf(
            null, "", "null", "0", "-1", "+10", "010", " 10", "10\t", "10\n",
            "\u0661\u0660", "\uFF11\uFF10", "1.0", "1e1", "0xA",
            (Endpoints.MAX_USER_ID + 1).toString(), "2147483648",
        )
        for (raw in invalid) {
            assertNull("marker ${raw?.toList()}", Endpoints.parseManagedProfileUserId(raw))
        }
    }
}
