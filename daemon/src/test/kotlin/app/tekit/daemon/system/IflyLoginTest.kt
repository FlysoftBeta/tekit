package app.tekit.daemon.system

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** All identities are fictional. */
class IflyLoginTest {
    @Test
    fun theSchoolAndTheClassAreReadFromTheUserInfo() {
        val payload = """
            {"userInfo":{"id":"1001","name":"Student","grantType":"p_test",
              "classInfo":[{"schoolId":"2002","id":3003,"name":"Class"},{"schoolId":"9","id":"9"}]}}
        """.trimIndent()

        assertEquals(
            IflyLoginState(userId = "1001", schoolId = "2002", classId = "3003", grantType = "p_test"),
            parseLoginState(payload),
        )
    }

    @Test
    fun anIncompleteIdentityIsNotLoggedIn() {
        val payloads = listOf(
            """{}""",
            """{"userInfo":null}""",
            """{"userInfo":{"id":"0","classInfo":[{"schoolId":"2002","id":"3003"}]}}""",
            """{"userInfo":{"id":"1001"}}""",
            """{"userInfo":{"id":"1001","classInfo":[]}}""",
            """{"userInfo":{"id":"1001","classInfo":[{"schoolId":"2002"}]}}""",
            """{"userInfo":{"id":"1001"},"classInfo":[{"schoolId":"2002","id":"3003"}]}""",
        )

        payloads.forEach { assertEquals(it, IflyLoginState(), parseLoginState(it)) }
    }

    @Test
    fun aMalformedPayloadIsAProtocolFailure() {
        val payloads = listOf(
            "{",
            "[]",
            """{"userInfo":"1001"}""",
            """{"userInfo":{"id":"1001","classInfo":{}}}""",
            """{"userInfo":{"id":{}}}""",
        )

        payloads.forEach {
            val failure = assertThrows(it, RpcException::class.java) { parseLoginState(it) }
            assertEquals(it, ErrorCode.PROTOCOL, failure.code)
        }
    }
}
