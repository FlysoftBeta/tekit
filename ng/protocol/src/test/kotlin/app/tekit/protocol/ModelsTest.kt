package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test
    fun dtoRejectsUnknownField() {
        val result = runCatching {
            decodeDevicePolicy(
                """{"usbDebugging":false,"allowDocumentsUi":false,"allowBluetooth":false,""" +
                    """"blockVpnConsent":true,"alwaysRunApps":[],"extra":true}""",
            )
        }

        assertTrue("unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun dtoRequiresEveryField() {
        val result = runCatching { decodePermissionSnapshot("""{"accessibility":true}""") }

        assertTrue("missing fields were accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun mdmRowKeepsAppIdLongAndRatingFloat() {
        val row = WireJson.json.decodeFromString(
            MdmRow.serializer(),
            """{"appId":1922656,"name":"tekit","packageName":"app.tekit",""" +
                """"downloadUrl":"https://example.test/tekit.apk","type":0,"size":1024,""" +
                """"versionCode":55,"versionName":"2.0.0-ng","signature":"00ff","md5":"00ee","rating":5.0}""",
        )

        assertEquals(1922656L, row.appId)
        assertEquals(5.0f, row.rating, 0.0f)
        assertNull(row.iconUrl)
    }

    private fun decodeDevicePolicy(text: String): DevicePolicy =
        WireJson.json.decodeFromString(DevicePolicy.serializer(), text)

    private fun decodePermissionSnapshot(text: String): PermissionSnapshot =
        WireJson.json.decodeFromString(PermissionSnapshot.serializer(), text)
}
