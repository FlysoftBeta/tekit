package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrimaryStartupTest {
    private val component = "app.tekit/.SettingsActivity"
    private val userId = 10
    private val request = "fda8f352-7590-4033-8ea2-69de138aba32:10:3.0.0"

    @Test
    fun acceptsDispatchOrADeferredAppSwitch() {
        for (result in listOf(0, 2, 3, 100)) {
            requireActivityLaunchAccepted(result, component, userId)
        }
    }

    @Test
    fun rejectsOtherActivityManagerResults() {
        for (result in listOf(-96, -1, 1, 4, 99, 101)) {
            val failure = assertThrows(BootstrapFailure::class.java) {
                requireActivityLaunchAccepted(result, component, userId)
            }
            assertEquals(
                "could not start $component as user $userId: Activity Manager result $result",
                failure.message,
            )
        }
    }

    @Test
    fun rejectsInvalidProfileUserIds() {
        for (user in listOf(-1, Endpoints.USER_ID, Endpoints.MAX_USER_ID + 1)) {
            assertThrows(IllegalArgumentException::class.java) { PrimaryStartup(user).open() }
        }
    }

    @Test
    fun keepsTheInstallerExtraNamesStable() {
        assertEquals("app.tekit.installer.APP_CONFIG", Endpoints.EXTRA_INSTALLER_APP_CONFIG)
        assertEquals("app.tekit.installer.INSTALL_COMPANION", Endpoints.EXTRA_INSTALL_COMPANION)
    }

    @Test
    fun acceptsMatchingStartupReceipt() {
        val reply = mapOf(Endpoints.PRIMARY_STARTUP_RECEIPT to request)
        requirePrimaryStartupReady(reply.keys, request, userId, reply::get)
    }

    @Test
    fun reportsMatchingRecordPreparationFailure() {
        val reply = mapOf(Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED to request)
        val failure = assertThrows(BootstrapFailure::class.java) {
            requirePrimaryStartupReady(reply.keys, request, userId, reply::get)
        }
        assertEquals("Primary in user $userId could not prepare its product record", failure.message)
    }

    @Test
    fun rejectsUnknownOrAmbiguousStartupFields() {
        val receipt = Endpoints.PRIMARY_STARTUP_RECEIPT
        val failure = Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED
        for (fields in listOf(emptySet(), setOf("unknown"), setOf(receipt, "unknown"), setOf(receipt, failure))) {
            val exception = assertThrows(BootstrapFailure::class.java) {
                requirePrimaryStartupReady(fields, request, userId) { request }
            }
            assertEquals("Primary returned a malformed startup reply for user $userId", exception.message)
        }
    }

    @Test
    fun rejectsAbsentOrMismatchedStartupTokens() {
        val otherRequest = "ec03d11a-e117-4e06-9908-faba37e8463c:10:3.0.0"
        val otherVersion = "${request.substringBeforeLast(':')}:3.0.1"
        for (field in listOf(Endpoints.PRIMARY_STARTUP_RECEIPT, Endpoints.PRIMARY_STARTUP_PREPARATION_FAILED)) {
            for (token in listOf(null, otherRequest, otherVersion)) {
                val failure = assertThrows(BootstrapFailure::class.java) {
                    requirePrimaryStartupReady(setOf(field), request, userId) { token }
                }
                assertEquals("Primary returned a mismatched startup reply for user $userId", failure.message)
            }
        }
    }
}
