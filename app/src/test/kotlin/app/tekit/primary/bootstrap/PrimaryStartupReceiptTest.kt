package app.tekit.primary.bootstrap

import app.tekit.primary.bootstrap.PrimaryStartupReceipt.Outcome.PREPARATION_FAILED
import app.tekit.primary.bootstrap.PrimaryStartupReceipt.Outcome.READY
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrimaryStartupReceiptTest {
    private val productVersion = "3.0.0"
    private val request = PrimaryStartupRequest.newToken(10, productVersion)
    private val otherRequest = PrimaryStartupRequest.newToken(10, productVersion)

    @Test
    fun returnsOnlyTheMatchingUnexpiredRequestInItsTargetUserAndVersion() {
        val owner = PrimaryStartupReceipt.begin(request, 50)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 99))

        PrimaryStartupReceipt.publish(owner, 100)
        PrimaryStartupReceipt.failPreparation(owner, 101)
        assertEquals(READY, PrimaryStartupReceipt.read(request, 10, productVersion, 101))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, productVersion, 101))
        assertNull(PrimaryStartupReceipt.read(request, 0, productVersion, 101))
        assertNull(PrimaryStartupReceipt.read(request, 11, productVersion, 101))
        assertNull(PrimaryStartupReceipt.read(request, 10, "3.0.1", 101))
        assertNull(PrimaryStartupReceipt.read("$request:extra", 10, productVersion, 101))
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 100 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS))
    }

    @Test
    fun aNewRequestSupersedesTheReadyWindowBeforePreparation() {
        val first = PrimaryStartupReceipt.begin(request, 100)
        PrimaryStartupReceipt.publish(first, 110)
        assertEquals(READY, PrimaryStartupReceipt.read(request, 10, productVersion, 111))

        val second = PrimaryStartupReceipt.begin(otherRequest, 120)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 120))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, productVersion, 120))
        PrimaryStartupReceipt.publish(first, 125)
        PrimaryStartupReceipt.failPreparation(first, 125)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 125))

        PrimaryStartupReceipt.publish(second, 130)
        val restored = PrimaryStartupReceipt.begin(request, 140, first.deadline)
        PrimaryStartupReceipt.publish(restored, 140)
        PrimaryStartupReceipt.failPreparation(restored, 140)
        PrimaryStartupReceipt.release(first)
        PrimaryStartupReceipt.release(restored)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 140))
        assertEquals(READY, PrimaryStartupReceipt.read(otherRequest, 10, productVersion, 140))
    }

    @Test
    fun releasingTheWindowRevokesItsReceiptAndPreventsLatePublication() {
        val owner = PrimaryStartupReceipt.begin(request, 100)
        PrimaryStartupReceipt.publish(owner, 110)
        assertEquals(READY, PrimaryStartupReceipt.read(request, 10, productVersion, 111))

        PrimaryStartupReceipt.release(owner)
        PrimaryStartupReceipt.publish(owner, 120)
        PrimaryStartupReceipt.failPreparation(owner, 120)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 121))
    }

    @Test
    fun recreatedWindowKeepsTheRequestDeadlineAndFirstReceiptExpiry() {
        val original = PrimaryStartupReceipt.begin(request, 100)
        PrimaryStartupReceipt.publish(original, 110)
        PrimaryStartupReceipt.release(original)

        val recreated = PrimaryStartupReceipt.begin(request, 200, original.deadline)
        assertEquals(100 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS, recreated.deadline)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 200))
        PrimaryStartupReceipt.publish(recreated, 210)
        PrimaryStartupReceipt.release(original)
        assertEquals(READY, PrimaryStartupReceipt.read(request, 10, productVersion, 211))
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 110 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS))
    }

    @Test
    fun lateRecreationCannotPublishAfterTheOriginalRequestDeadline() {
        val original = PrimaryStartupReceipt.begin(request, 100)
        PrimaryStartupReceipt.release(original)

        val recreated = PrimaryStartupReceipt.begin(request, original.deadline - 1, original.deadline)
        PrimaryStartupReceipt.publish(recreated, original.deadline)
        PrimaryStartupReceipt.failPreparation(recreated, original.deadline)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, original.deadline))
    }

    @Test
    fun preparationFailureIsOnlyReturnedForTheMatchingUnexpiredRequest() {
        val owner = PrimaryStartupReceipt.begin(request, 50)
        PrimaryStartupReceipt.failPreparation(owner, 100)
        PrimaryStartupReceipt.publish(owner, 101)
        PrimaryStartupReceipt.failPreparation(owner, 102)

        assertEquals(PREPARATION_FAILED, PrimaryStartupReceipt.read(request, 10, productVersion, 102))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, productVersion, 102))
        assertNull(PrimaryStartupReceipt.read(request, 11, productVersion, 102))
        assertNull(PrimaryStartupReceipt.read(request, 10, "3.0.1", 102))
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 100 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS))
    }

    @Test
    fun releasingFailureWithdrawsItAndRetryNeedsANewRequest() {
        val original = PrimaryStartupReceipt.begin(request, 100)
        PrimaryStartupReceipt.failPreparation(original, 110)
        PrimaryStartupReceipt.release(original)
        PrimaryStartupReceipt.failPreparation(original, 120)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 120))

        val recreated = PrimaryStartupReceipt.begin(request, 130, original.deadline)
        PrimaryStartupReceipt.publish(recreated, 140)
        assertEquals(PREPARATION_FAILED, PrimaryStartupReceipt.read(request, 10, productVersion, 140))

        val retry = PrimaryStartupReceipt.begin(otherRequest, 150)
        PrimaryStartupReceipt.failPreparation(recreated, 151)
        assertNull(PrimaryStartupReceipt.read(request, 10, productVersion, 151))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, productVersion, 151))
        PrimaryStartupReceipt.publish(retry, 160)
        assertEquals(READY, PrimaryStartupReceipt.read(otherRequest, 10, productVersion, 160))
    }
}
