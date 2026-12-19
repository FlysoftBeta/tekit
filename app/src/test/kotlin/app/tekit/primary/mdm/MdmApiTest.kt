package app.tekit.primary.mdm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class MdmApiTest {
    @Test
    fun applicationListSignsTheLowercasedSourceAndSetsTheOemHeaders() {
        val request = api().applicationList(
            IflyLoginState(userId = "42", schoolId = "school-1", classId = "class-1"),
        )

        assertEquals("/mdm/dev/queryApplicationByConditionV7", request.path)
        assertEquals(
            "param=%7B%22classId%22%3A%22class-1%22%2C%22devId%22%3A%22TESTMODEL%22" +
                "%2C%22platformId%22%3A%22563542604814225408%22%2C%22schoolId%22%3A%22school-1%22" +
                "%2C%22serviceDueFlag%22%3A%220%22%2C%22userId%22%3A%2242%22%7D" +
                "&sign=219d29f3914da5b36777298bb96e0af1592b23c148359264" +
                "&timeStamp=1700000000000",
            String(request.body, Charsets.UTF_8),
        )
        assertEquals(
            listOf(
                "S-Auth-Nonce" to "nonce-1",
                "S-Auth-Version" to "1",
                "S-Auth-Timestamp" to "1700000000000",
                "S-Auth-GroupId" to "test-group",
                "User-Agent" to "ShieldAndroidSDK",
                "S-SDK-Version" to "1.0.6",
                "S-Auth-Stage" to "RELEASE",
                "S-Auth-AppId" to "test-app-id",
                "S-Auth-Signature" to "ojE2Q25hbmQMYM8mavIwVhcCP2bL6RFUNYIE3mklZmY=",
                "Content-Type" to "application/x-www-form-urlencoded",
            ),
            request.headers,
        )
    }

    @Test
    fun theUserIdIsSentOnlyWhenItIsAPositiveNumber() {
        val negative = api().applicationList(IflyLoginState(userId = "-1", schoolId = "s", classId = "c"))
        val text = api().applicationList(IflyLoginState(userId = "not-a-number", schoolId = "s", classId = "c"))

        assertFalse(String(negative.body, Charsets.UTF_8).contains("userId"))
        assertFalse(String(text.body, Charsets.UTF_8).contains("userId"))
    }

    @Test
    fun aMissingLoginStateIsRejectedBeforeSigning() {
        val failure = assertThrows(RpcException::class.java) {
            api().applicationList(IflyLoginState())
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    private fun api(): MdmApi = MdmApi(
        appId = "test-app-id",
        appSecret = "test-secret",
        groupId = "test-group",
        clock = { 1_700_000_000_000L },
        salt = { "1234567890123456" },
        nonce = { "nonce-1" },
        deviceId = { "TESTMODEL" },
    )
}
