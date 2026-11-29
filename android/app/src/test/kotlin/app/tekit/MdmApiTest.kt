package app.tekit

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MdmApiTest {
    /** A logged-in login provider answer; all values are fictional. */
    private val loggedIn = IflyLoginState(userId = "1001", schoolId = "2002", classId = "3003")

    @Test
    fun `v7 request carries the reference form body`() {
        val request = api().applicationList(loggedIn)

        assertEquals(Endpoints.MDM_APP_LIST_PATH, request.path)
        assertEquals(EXPECTED_V7_BODY, String(request.body, Charsets.UTF_8))
    }

    @Test
    fun `v7 request signature is the reference hmac`() {
        val request = api().applicationList(loggedIn)

        assertEquals(EXPECTED_V7_SIGNATURE, request.header("S-Auth-Signature"))
    }

    @Test
    fun `headers identify the oem sdk`() {
        val request = api().applicationList(loggedIn)

        assertEquals(TEST_NONCE, request.header("S-Auth-Nonce"))
        assertEquals("1", request.header("S-Auth-Version"))
        assertEquals("1700000000000", request.header("S-Auth-Timestamp"))
        assertEquals(TEST_GROUP_ID, request.header("S-Auth-GroupId"))
        assertEquals("ShieldAndroidSDK", request.header("User-Agent"))
        assertEquals("1.0.6", request.header("S-SDK-Version"))
        assertEquals("RELEASE", request.header("S-Auth-Stage"))
        assertEquals(TEST_APP_ID, request.header("S-Auth-AppId"))
        assertEquals("application/x-www-form-urlencoded", request.header("Content-Type"))
    }

    @Test
    fun `user id is sent only for the logged in state`() {
        val body = String(api().applicationList(loggedIn).body, Charsets.UTF_8)
        assertTrue(body.contains("%22userId%22%3A%221001%22"))

        // `userId` "0" is the provider's "not logged in" marker, so no request is built at all.
        val failure = assertThrows(RpcException::class.java) {
            api().applicationList(IflyLoginState(userId = "0", schoolId = "2002", classId = "3003"))
        }
        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun `a non numeric user id is not sent as the scoped user`() {
        val body = String(
            api().applicationList(IflyLoginState(userId = "not-a-number", schoolId = "2002", classId = "3003"))
                .body,
            Charsets.UTF_8,
        )
        assertTrue(body.contains("%22classId%22%3A%223003%22"))
        assertTrue(!body.contains("%22userId%22"))
    }

    @Test
    fun `missing credentials are an internal error`() {
        val failure = assertThrows(RpcException::class.java) {
            api(appId = "", appSecret = "", groupId = "").applicationList(loggedIn)
        }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertEquals("the OEM MDM SDK credentials are missing", failure.message)
    }

    @Test
    fun `missing login state is a bad request`() {
        val failure = assertThrows(RpcException::class.java) {
            api().applicationList(IflyLoginState())
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertEquals("the OEM login state is not available", failure.message)
    }

    private fun api(
        appId: String = TEST_APP_ID,
        appSecret: String = TEST_APP_SECRET,
        groupId: String = TEST_GROUP_ID,
    ): MdmApi = MdmApi(
        appId = appId,
        appSecret = appSecret,
        groupId = groupId,
        clock = { FIXED_TIMESTAMP },
        salt = { TEST_SALT },
        nonce = { TEST_NONCE },
        deviceId = { "P30" },
    )

    private fun MdmRequest.header(name: String): String = headers.single { it.first == name }.second

    private companion object {
        const val TEST_APP_ID = "test-app-id"
        const val TEST_APP_SECRET = "test-app-secret"
        const val TEST_GROUP_ID = "test-group-id"
        const val TEST_NONCE = "00000000-0000-0000-0000-000000000000"
        const val TEST_SALT = "0123456789abcdef"
        const val FIXED_TIMESTAMP = 1_700_000_000_000L

        // Literal expected values for the reference request construction, computed once outside the
        // production code: timestamp 1700000000000, salt 0123456789abcdef, TreeMap key order,
        // compact JSON, lowercased signing source, MD5/salt interleaving, URL-encoded form body.
        const val EXPECTED_V7_BODY =
            "param=%7B%22classId%22%3A%223003%22%2C%22devId%22%3A%22P30%22%2C%22packageNames%22%3A" +
                "%22com.iflytek.mdmservice%2Ccom.iflytek.mdmstore%22%2C%22platformId%22%3A" +
                "%22563542604814225408%22%2C%22schoolId%22%3A%222002%22%2C%22serviceDueFlag%22%3A" +
                "%220%22%2C%22userId%22%3A%221001%22%7D&" +
                "sign=901a1262e43534435f764575b8a7961a07bf1cd2ddee83fe&timeStamp=1700000000000"

        // Base64(HMAC-SHA256("test-app-secret",
        //   "/mdm/dev/queryApplicationByConditionV7|00000000-0000-0000-0000-000000000000|1700000000000|test-app-id"))
        const val EXPECTED_V7_SIGNATURE = "XNhZ1e7Z4q3J8KBMKwDgyVmOt8u/zgqCS8UoMm9Y7ec="
    }
}
