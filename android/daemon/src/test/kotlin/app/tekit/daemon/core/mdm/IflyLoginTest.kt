package app.tekit.daemon.core.mdm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
    fun `invalid json is a protocol failure`() {
        val failure = assertThrows(RpcException::class.java) { parseLoginState("not json") }
        assertEquals(ErrorCode.PROTOCOL, failure.code)
    }

    @Test
    fun `a wrongly shaped userInfo is a protocol failure`() {
        val failure = assertThrows(RpcException::class.java) { parseLoginState("""{"userInfo":"1001"}""") }
        assertEquals(ErrorCode.PROTOCOL, failure.code)
    }
}
