package app.tekit.daemon.core

import app.tekit.protocol.IflyLoginState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [parseLoginState] is the pure normalisation boundary between the OEM login provider's lenient
 * file and the strict state the App consumes.
 */
class IflyLoginTest {
    @Test
    fun `a logged-in payload yields the identity`() {
        val json = """
            {"userInfo":{"id":"1001","name":"Student","classInfo":[{"schoolId":"2002","id":"3003","name":"Class"}]}}
        """.trimIndent()
        assertEquals(
            IflyLoginState(userId = "1001", schoolId = "2002", classId = "3003"),
            parseLoginState(json),
        )
    }

    @Test
    fun `a logged-out payload is an all-empty state`() {
        val json = """{"userInfo":{"id":"0","classInfo":[{"schoolId":"2002","id":"3003"}]}}"""
        assertEquals(IflyLoginState(), parseLoginState(json))
    }

    @Test
    fun `a payload without class info is an all-empty state`() {
        assertEquals(IflyLoginState(), parseLoginState("""{"userInfo":{"id":"1001"}}"""))
    }

    @Test
    fun `invalid json is an all-empty state`() {
        assertEquals(IflyLoginState(), parseLoginState("not json"))
    }
}
