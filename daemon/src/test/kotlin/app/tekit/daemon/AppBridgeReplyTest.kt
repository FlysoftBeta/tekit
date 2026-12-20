package app.tekit.daemon

import android.os.Process
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Test

class AppBridgeReplyTest {
    @Test
    fun `a reply for the target user is accepted`() {
        assertEquals(10, bridgeSessionUserId(10, 10))
        assertEquals(Endpoints.USER_ID, bridgeSessionUserId(Endpoints.USER_ID, Endpoints.USER_ID))
    }

    @Test
    fun `a reply without a user is rejected`() {
        assertProtocol { bridgeSessionUserId(null, Endpoints.USER_ID) }
        assertProtocol { bridgeSessionUserId(null, 10) }
    }

    @Test
    fun `a reply from another user is rejected`() {
        assertProtocol { bridgeSessionUserId(0, 10) }
        assertProtocol { bridgeSessionUserId(10, Endpoints.USER_ID) }
        assertProtocol { bridgeSessionUserId(11, 10) }
    }

    @Test
    fun `a regular application UID is accepted in either expected user`() {
        validateIdentity()
        validateIdentity(
            appUid = 10 * Endpoints.USER_ID_RANGE + Process.LAST_APPLICATION_UID,
            userId = 10,
        )
    }

    @Test
    fun `an application UID from another user is rejected`() {
        val managedAppUid = 10 * Endpoints.USER_ID_RANGE + Process.FIRST_APPLICATION_UID
        assertProtocol { validateIdentity(appUid = managedAppUid) }
        assertProtocol { validateIdentity(userId = 10) }
    }

    @Test
    fun `UIDs outside the regular application ID range are rejected`() {
        val invalidAppIds = listOf(
            0,
            Endpoints.SYSTEM_UID,
            Endpoints.SHELL_UID,
            Process.FIRST_APPLICATION_UID - 1,
            Process.LAST_APPLICATION_UID + 1,
        )
        for (appId in invalidAppIds) {
            assertProtocol { validateIdentity(appUid = appId) }
            val managedUid = 10 * Endpoints.USER_ID_RANGE + appId
            assertProtocol { validateIdentity(appUid = managedUid, userId = 10) }
        }
        assertProtocol { validateIdentity(appUid = -1) }
        assertProtocol { validateIdentity(appUid = Int.MIN_VALUE) }
        assertProtocol {
            validateIdentity(appUid = Int.MAX_VALUE, userId = Int.MAX_VALUE / Endpoints.USER_ID_RANGE)
        }
    }

    @Test
    fun `the reply requires the exact package and Android version name`() {
        assertProtocol { validateIdentity(packageName = "${Endpoints.APP_PACKAGE}.other") }
        assertProtocol { validateIdentity(versionName = "${DaemonVersion.name} ") }
    }

    @Test
    fun `a reply from the same build is accepted`() {
        val code = DaemonVersion.code
        assertEquals(code, bridgeSessionVersionCode(DaemonVersion.productVersion, code))
    }

    @Test
    fun `a matching Android package code requires an exact product version`() {
        val code = DaemonVersion.code
        val productVersion = DaemonVersion.productVersion
        assertProtocol { bridgeSessionVersionCode(null, code) }
        assertProtocol { bridgeSessionVersionCode(" ", code) }
        assertProtocol { bridgeSessionVersionCode("$productVersion-preview", code) }
        assertProtocol { bridgeSessionVersionCode("$productVersion ", code) }
    }

    @Test
    fun `a matching product version requires a valid Android package code`() {
        val productVersion = DaemonVersion.productVersion
        assertProtocol { bridgeSessionVersionCode(productVersion, null) }
        assertProtocol { bridgeSessionVersionCode(productVersion, 0) }
        assertProtocol { bridgeSessionVersionCode(productVersion, DaemonVersion.code - 1) }
        assertProtocol { bridgeSessionVersionCode(productVersion, DaemonVersion.code + 1) }
    }

    private fun validateIdentity(
        appUid: Int = Process.FIRST_APPLICATION_UID,
        userId: Int = Endpoints.USER_ID,
        packageName: String = Endpoints.APP_PACKAGE,
        versionName: String = DaemonVersion.name,
    ) = requireBridgeSessionIdentity(appUid, userId, packageName, versionName)

    private fun assertProtocol(block: () -> Unit) {
        try {
            block()
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.PROTOCOL, failure.code)
            return
        }
        throw AssertionError("expected a PROTOCOL RpcException")
    }
}
