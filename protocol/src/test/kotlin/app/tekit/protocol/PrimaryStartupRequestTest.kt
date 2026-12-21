package app.tekit.protocol

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryStartupRequestTest {
    private val uuid = "4e910e7a-b88e-46ba-abe6-ac40ac362567"

    @Test
    fun generatesMatchableTokensAtTheUserBoundaries() {
        for ((userId, productVersion) in listOf(1 to "0.0.0", Endpoints.MAX_USER_ID to "2147483648.0.12")) {
            val token = PrimaryStartupRequest.newToken(userId, productVersion)
            val nonce = UUID.fromString(token.substringBefore(':'))
            assertEquals(4, nonce.version())
            assertEquals(2, nonce.variant())
            assertEquals("$nonce:$userId:$productVersion", token)
            assertTrue(PrimaryStartupRequest.matches(token, userId, productVersion))
        }
    }

    @Test
    fun generatesDistinctTokensForTheSameTarget() {
        assertNotEquals(PrimaryStartupRequest.newToken(10, "3.0.0"), PrimaryStartupRequest.newToken(10, "3.0.0"))
    }

    @Test
    fun rejectsInvalidTargetsForGenerationAndMatching() {
        val invalidUsers = listOf(-1, Endpoints.USER_ID, Endpoints.MAX_USER_ID + 1)
        val invalidVersions = listOf("", "110", "3.0", "3.0.0.0", "03.0.0", "3.00.0", "3.0.01", "3.0.0-rc.1")
        val invalidTargets = invalidUsers.map { it to "3.0.0" } + invalidVersions.map { 10 to it }
        for ((userId, productVersion) in invalidTargets) {
            assertThrows(IllegalArgumentException::class.java) {
                PrimaryStartupRequest.newToken(userId, productVersion)
            }
            assertFalse(PrimaryStartupRequest.matches("$uuid:$userId:$productVersion", userId, productVersion))
        }
    }

    @Test
    fun matchesOnlyTheEncodedUserAndVersion() {
        val token = "$uuid:10:3.0.0"
        assertTrue(PrimaryStartupRequest.matches(token, 10, "3.0.0"))
        assertFalse(PrimaryStartupRequest.matches(token, 11, "3.0.0"))
        assertFalse(PrimaryStartupRequest.matches(token, 10, "3.0.1"))
    }

    @Test
    fun rejectsNonCanonicalTokens() {
        val invalid = listOf(
            "arbitrary:10:3.0.0",
            "${uuid.uppercase()}:10:3.0.0",
            "${uuid.replace("-46ba-", "-16ba-")}:10:3.0.0",
            "${uuid.replace("-abe6-", "-cbe6-")}:10:3.0.0",
            "$uuid:010:3.0.0",
            "$uuid:10:03.0.0",
            "$uuid:10:110",
            "$uuid:10:3.0.0:extra",
            "$uuid:10:3.0.0\n",
        )
        for (token in invalid) {
            assertFalse(token, PrimaryStartupRequest.matches(token, 10, "3.0.0"))
        }
    }
}
