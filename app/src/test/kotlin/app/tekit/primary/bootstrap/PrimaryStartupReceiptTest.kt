package app.tekit.primary.bootstrap

import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrimaryStartupReceiptTest {
    private val request = PrimaryStartupRequest.newToken(10, 110)
    private val otherRequest = PrimaryStartupRequest.newToken(10, 110)

    @Test
    fun returnsOnlyTheMatchingUnexpiredRequestInItsTargetUserAndVersion() {
        PrimaryStartupReceipt.publish(request, 100)
        assertEquals(request, PrimaryStartupReceipt.read(request, 10, 110, 101))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, 110, 101))
        assertNull(PrimaryStartupReceipt.read(request, 0, 110, 101))
        assertNull(PrimaryStartupReceipt.read(request, 11, 110, 101))
        assertNull(PrimaryStartupReceipt.read(request, 10, 109, 101))
        assertNull(PrimaryStartupReceipt.read(request, 10, 110, 100 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS))
    }

    @Test
    fun rejectsMalformedStartupRequests() {
        for (invalid in listOf("arbitrary:10:110", "$request:extra", request.replace(":10:", ":010:"))) {
            PrimaryStartupReceipt.publish(invalid, 100)
            assertNull(PrimaryStartupReceipt.read(invalid, 10, 110, 101))
        }
    }

    @Test
    fun repeatedPublicationKeepsTheOriginalExpiry() {
        PrimaryStartupReceipt.publish(otherRequest, 100)
        PrimaryStartupReceipt.publish(otherRequest, 200)
        assertEquals(otherRequest, PrimaryStartupReceipt.read(otherRequest, 10, 110, 201))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, 110, 100 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS))
    }
}
