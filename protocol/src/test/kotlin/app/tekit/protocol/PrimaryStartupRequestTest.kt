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
    fun generatesMatchableTokensAtTheUserAndVersionBoundaries() {
        for ((userId, versionCode) in listOf(1 to 1, Endpoints.MAX_USER_ID to Int.MAX_VALUE)) {
            val token = PrimaryStartupRequest.newToken(userId, versionCode)
            val nonce = UUID.fromString(token.substringBefore(':'))
            assertEquals(4, nonce.version())
            assertEquals(2, nonce.variant())
            assertEquals("$nonce:$userId:$versionCode", token)
            assertTrue(PrimaryStartupRequest.matches(token, userId, versionCode))
        }
    }

    @Test
    fun generatesDistinctTokensForTheSameTarget() {
        assertNotEquals(PrimaryStartupRequest.newToken(10, 110), PrimaryStartupRequest.newToken(10, 110))
    }

    @Test
    fun rejectsOutOfRangeTargetsForGenerationAndMatching() {
        val invalidTargets = listOf(
            -1 to 1,
            Endpoints.USER_ID to 1,
            (Endpoints.MAX_USER_ID + 1) to 1,
            10 to 0,
            10 to -1,
        )
        for ((userId, versionCode) in invalidTargets) {
            assertThrows(IllegalArgumentException::class.java) {
                PrimaryStartupRequest.newToken(userId, versionCode)
            }
            assertFalse(PrimaryStartupRequest.matches("$uuid:$userId:$versionCode", userId, versionCode))
        }
    }

    @Test
    fun matchesOnlyTheEncodedUserAndVersion() {
        val token = "$uuid:10:110"
        assertTrue(PrimaryStartupRequest.matches(token, 10, 110))
        assertFalse(PrimaryStartupRequest.matches(token, 11, 110))
        assertFalse(PrimaryStartupRequest.matches(token, 10, 109))
    }

    @Test
    fun rejectsNonCanonicalTokens() {
        val invalid = listOf(
            "arbitrary:10:110",
            "${uuid.uppercase()}:10:110",
            "${uuid.replace("-46ba-", "-16ba-")}:10:110",
            "${uuid.replace("-abe6-", "-cbe6-")}:10:110",
            "$uuid:010:110",
            "$uuid:10:0110",
            "$uuid:10:110:extra",
            "$uuid:10:110\n",
        )
        for (token in invalid) {
            assertFalse(token, PrimaryStartupRequest.matches(token, 10, 110))
        }
    }
}
