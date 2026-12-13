package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BootPassthroughTest {
    @Test
    fun requestRoundTripsWithOptionalBody() {
        val request = BootPassthroughRequest(
            method = "POST",
            url = "https://api.changyan.com/mdm/dev/queryApplicationByConditionV7",
            headers = listOf(listOf("S-Auth-Nonce", "nonce"), listOf("Content-Type", "application/x-www-form-urlencoded")),
            bodyBase64 = "cGFyYW09e30=",
        )

        val text = WireJson.json.encodeToString(BootPassthroughRequest.serializer(), request)
        val decoded = WireJson.json.decodeFromString(BootPassthroughRequest.serializer(), text)

        assertEquals(request, decoded)
    }

    @Test
    fun responseRoundTripsTheOriginStatusAndBody() {
        val response = BootPassthroughResponse(
            status = 200,
            headers = listOf(listOf("content-type", "application/json;charset=utf-8")),
            bodyBase64 = "e30=",
        )

        val text = WireJson.json.encodeToString(BootPassthroughResponse.serializer(), response)
        val decoded = WireJson.json.decodeFromString(BootPassthroughResponse.serializer(), text)

        assertEquals(response, decoded)
    }

    @Test
    fun aRequestWithoutABodyKeepsTheOptionalFieldNull() {
        val request = BootPassthroughRequest(
            method = "GET",
            url = "https://api.changyan.com/status",
            headers = emptyList(),
            bodyBase64 = null,
        )

        val text = WireJson.json.encodeToString(BootPassthroughRequest.serializer(), request)
        val decoded = WireJson.json.decodeFromString(BootPassthroughRequest.serializer(), text)

        assertNull(decoded.bodyBase64)
    }

    @Test
    fun theEndpointsShareThePrivatePort() {
        assertEquals(
            "https://api.changyan.com:44752/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/passthrough",
            Endpoints.NETWORK_PASSTHROUGH_URL,
        )
    }
}
