package app.tekit.primary.bootstrap

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PrimaryStartupReceiptTest {
    private val request = "4e910e7a-b88e-46ba-abe6-ac40ac362567:10:110"
    private val otherRequest = "0d301e81-3bc0-4ac9-9a0b-ae829e457293:10:110"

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
        assertFalse(PrimaryStartupReceipt.matches("arbitrary:10:110", 10, 110))
        assertFalse(PrimaryStartupReceipt.matches("$request:extra", 10, 110))
        assertFalse(PrimaryStartupReceipt.matches(request.replace(":10:", ":010:"), 10, 110))
    }

    @Test
    fun repeatedPublicationKeepsTheOriginalExpiry() {
        PrimaryStartupReceipt.publish(otherRequest, 100)
        PrimaryStartupReceipt.publish(otherRequest, 200)
        assertEquals(otherRequest, PrimaryStartupReceipt.read(otherRequest, 10, 110, 201))
        assertNull(PrimaryStartupReceipt.read(otherRequest, 10, 110, 100 + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS))
    }
}
